package io.inputlink.app

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket

/** All public calls and listener events run on the main thread. */
class Lan(context: Context, private val listener: Listener) {
    interface Listener {
        fun onDevices(devices: List<Peer>)
        fun onPair(peer: Peer, code: String)
        fun onConnected(peer: Peer)
        fun onDisconnected(reason: String)
        fun onData(message: JSONObject, receivedAt: Long)
        fun onError(reason: String)
    }

    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newCachedThreadPool()
    private var identity: LanIdentity? = null
    private var loading = false
    private var prefs: SharedPreferences? = null
    private var trusted = emptySet<String>()
    private val forgetBeforeLoad = mutableSetOf<String>()
    private var generation = 0L
    private var server: ServerSocket? = null
    private var nsd: LanDiscovery? = null
    private var receiver: Boolean? = null
    private var name = ""
    private var current: Session? = null
    private var pending: Peer? = null
    val selfId: String get() = identity?.id.orEmpty()
    val port: Int get() = server?.localPort?.takeIf { it > 0 } ?: 0

    init { prepare() }

    private fun prepare() {
        if (loading) return
        loading = true
        io.execute {
            try {
                val keys = LanIdentity.load()
                val storage = app.getSharedPreferences("lan-trust", Context.MODE_PRIVATE)
                val pins = storage.getStringSet(keys.id, null)?.toSet().orEmpty()
                main.post {
                    loading = false
                    identity = keys
                    prefs = storage
                    trusted = pins - forgetBeforeLoad
                    if (forgetBeforeLoad.isNotEmpty()) {
                        persist()
                        forgetBeforeLoad.clear()
                    }
                    // Initial launch can ask about pins before the keystore is
                    // ready. Allow reconnect via a saved address even if mDNS
                    // never returns a result on this network.
                    activate()
                    if (receiver == false && current == null) listener.onDevices(emptyList())
                }
            } catch (_: Exception) {
                main.post {
                    loading = false
                    val requested = pending != null
                    pending = null
                    val reason = "无法初始化安全连接，请检查设备密钥库"
                    if (requested) listener.onDisconnected(reason) else listener.onError(reason)
                }
            }
        }
    }

    fun isTrusted(id: String) = id in trusted

    fun forget(id: String) {
        if (identity == null) forgetBeforeLoad.add(id)
        if (id in trusted) {
            trusted = trusted - id
            persist()
        }
        if (pending?.id == id) pending = null
        current?.let { if (it.peerId == null || it.peerId == id) finish(it, "已解除绑定") }
    }

    private fun persist() {
        prefs?.edit()?.putStringSet(selfId, trusted)?.apply()
    }

    fun start(receiver: Boolean, name: String) {
        if (this.receiver != null) stop()
        this.receiver = receiver
        this.name = LanWire.name(name)
        if (identity == null) prepare() else activate()
    }

    private fun activate() {
        val receiving = receiver ?: return
        val token = generation
        val discovery = LanDiscovery(app, selfId,
            { peers -> main.post { if (generation == token) listener.onDevices(peers) } },
            { reason -> main.post { if (generation == token) listener.onError(reason) } })
        nsd = discovery
        if (receiving) {
            io.execute {
                try {
                    // Reuse the port where possible. NSD peers may hold the earlier
                    // service record until its multicast TTL expires after a restart.
                    val portStore = app.getSharedPreferences("lan-port", Context.MODE_PRIVATE)
                    val prior = portStore.getInt("listen", 0)
                    val socket = try {
                        ServerSocket(prior, 4)
                    } catch (_: java.net.BindException) {
                        ServerSocket(0, 4)
                    }
                    main.post {
                        if (generation != token) {
                            io.execute { runCatching { socket.close() } }
                        } else {
                            server = socket
                            portStore.edit().putInt("listen", socket.localPort).apply()
                            discovery.publish(name, socket.localPort)
                            io.execute { accept(socket, token) }
                        }
                    }
                } catch (_: Exception) {
                    main.post { if (generation == token) listener.onError("无法监听局域网，请检查网络权限") }
                }
            }
        } else {
            discovery.browse()
            pending?.let { pending = null; connect(it) }
        }
    }

    private fun accept(source: ServerSocket, token: Long) {
        try {
            while (!source.isClosed) {
                val raw = source.accept()
                if (!LanWire.isLocal(raw.inetAddress)) {
                    raw.close()
                    continue
                }
                // Keep at most one connection waiting for a main-thread decision.
                val handled = CountDownLatch(1)
                main.post {
                    try {
                        val link = current
                        when {
                            generation != token -> discard(raw)
                            link == null -> launch(raw, null)
                            !link.acceptDesktop(raw) -> discard(raw)
                        }
                    } finally { handled.countDown() }
                }
                handled.await()
            }
        } catch (_: Exception) {
            main.post {
                if (generation == token) {
                    server = null
                    listener.onError("接收服务已暂停，请重新开启接收")
                }
            }
        } finally { runCatching { source.close() } }
    }

    fun stop() {
        generation++
        receiver = null
        pending = null
        current?.close()
        current = null
        nsd?.stop()
        nsd = null
        server?.let { io.execute { runCatching { it.close() } } }
        server = null
    }

    fun connect(peer: Peer) {
        if (receiver != false || peer.port !in 1..65535 || !LanWire.idPattern.matches(peer.id) || peer.id == selfId) {
            listener.onDisconnected("设备信息无效")
            return
        }
        if (identity == null) {
            pending = peer
            prepare()
            return
        }
        if (current?.peerId == peer.id) return
        current?.close()
        launch(Socket(), peer)
    }

    private fun launch(socket: Socket, target: Peer?) {
        val link = Session(socket, target, checkNotNull(identity), name, trusted)
        current = link
        io.execute { link.readLoop() }
    }

    fun confirm(yes: Boolean) {
        val link = current ?: return
        if (!link.awaitingConfirmation) return
        link.awaitingConfirmation = false
        if (yes) link.approve() else finish(link, "已取消配对")
    }

    /** The caller transfers ownership of the message. Never replay an offline frame. */
    fun send(message: JSONObject): Boolean {
        val link = current ?: return false
        if (!link.ready) return false
        if (link.offer(message)) return true
        finish(link, "连接已中断，请重连")
        return false
    }

    // Only the paired control connection chooses the address, port and pinned identity.
    // A remote message cannot redirect the video socket to a different host.
    internal fun desktopChannel(): ((Socket) -> SSLSocket)? =
        current?.takeIf { it.ready }?.desktopChannel()

    // Arm on the main thread before sending "ready". Only the authenticated stream
    // body runs on an I/O worker. Its socket is borrowed until the callback returns.
    internal fun expectDesktop(token: String, onConnected: (SSLSocket) -> Unit): Boolean =
        receiver == true && current?.expectDesktop(token, onConnected) == true

    internal fun cancelDesktop() { current?.desktop?.cancel() }

    private fun discard(socket: Socket) {
        io.execute { runCatching { socket.close() } }
    }

    fun disconnect() {
        val requested = pending != null
        pending = null
        val link = current
        if (link != null) finish(link, "已断开连接", graceful = link.ready)
        else if (requested) listener.onDisconnected("已断开连接")
    }

    private fun finish(link: Session, reason: String, graceful: Boolean = false) {
        if (current !== link) return
        current = null
        if (graceful) link.drain() else link.close()
        listener.onDisconnected(reason)
    }

    private inner class Session(
        private val raw: Socket,
        private val target: Peer?,
        private val keys: LanIdentity,
        private val deviceName: String,
        private val pins: Set<String>
    ) {
        private val closed = AtomicBoolean()
        private val accepted = CountDownLatch(1)
        private val outbound = ArrayBlockingQueue<JSONObject>(96)
        private val end = JSONObject()
        private val inboundSlots = Semaphore(96)
        private lateinit var input: DataInputStream
        private lateinit var output: DataOutputStream
        @Volatile var peerId: String? = target?.id
        var awaitingConfirmation = false
        var ready = false
        private val deadline = Runnable { fail("连接或配对超时") }

        val desktop = LanDesktop(SystemClock::elapsedRealtime, ::discard)
        private val handshake = Any()

        fun desktopChannel(): ((Socket) -> SSLSocket)? {
            val destination = raw.remoteSocketAddress ?: return null
            val expected = target?.id ?: return null
            if (peerId != expected || closed.get()) return null
            return { socket ->
                check(!closed.get() && desktop.trackClient(socket))
                socket.tcpNoDelay = true
                socket.soTimeout = 4000
                socket.connect(destination, 3000)
                keys.secure(socket, expected)
            }
        }

        fun expectDesktop(token: String, onConnected: (SSLSocket) -> Unit): Boolean {
            val id = peerId ?: return false
            return target == null && ready && id in trusted && !closed.get() &&
                desktop.expect(id, token, onConnected)
        }

        fun acceptDesktop(candidate: Socket): Boolean {
            if (target != null || !ready || closed.get() || !desktop.begin(raw, candidate)) return false
            // SO_TIMEOUT alone limits each read, not the whole handshake and proof.
            val timeout = Runnable { desktop.expire(candidate) }
            main.postDelayed(timeout, LanDesktop.HANDSHAKE_MS)
            io.execute {
                var channel: SSLSocket? = null
                try {
                    // A cancelled TLS provider may still be unwinding on the previous
                    // worker. Serialize just authentication, never the sending loop.
                    val connected = synchronized(handshake) {
                        if (closed.get() || !desktop.opening(candidate)) return@execute
                        candidate.tcpNoDelay = true
                        candidate.sendBufferSize = 64 * 1024
                        candidate.soTimeout = LanDesktop.HANDSHAKE_MS.toInt()
                        val tls = keys.secure(candidate, null)
                        channel = tls
                        val cert = tls.session.peerCertificates.single() as X509Certificate
                        val peer = LanWire.fingerprint(cert.encoded)
                        if (peer != peerId || !desktop.opening(candidate)) return@execute
                        val proof = ByteArray(36)
                        DataInputStream(tls.inputStream).readFully(proof)
                        desktop.claim(candidate, peer, proof) ?: return@execute
                    }
                    main.removeCallbacks(timeout)
                    if (!closed.get() && desktop.attached(candidate)) connected(checkNotNull(channel))
                } catch (_: Exception) {
                    // Authentication, cancellation and media failures are local to this channel.
                } finally {
                    main.removeCallbacks(timeout)
                    desktop.finished(candidate)
                    runCatching { candidate.close() }
                    runCatching { channel?.close() }
                }
            }
            return true
        }

        fun readLoop() {
            try {
                if (closed.get()) return
                main.postDelayed(deadline, 12_000)
                if (target != null) {
                    raw.connect(InetSocketAddress(LanWire.endpoint(target.host), target.port), 5_000)
                }
                raw.tcpNoDelay = true
                raw.soTimeout = 8_000
                keys.secure(raw, target?.id).use { tls ->
                    input = DataInputStream(BufferedInputStream(tls.inputStream))
                    output = DataOutputStream(BufferedOutputStream(tls.outputStream))
                    val cert = tls.session.peerCertificates.first() as X509Certificate
                    val id = LanWire.fingerprint(cert.encoded)
                    peerId = id
                    require(id != keys.id && (target == null || target.id == id))
                    val peer = hello(id, tls)
                    if (closed.get()) return
                    main.removeCallbacks(deadline)
                    tls.soTimeout = 9_000
                    main.post {
                        if (current === this && !closed.get()) {
                            if (id !in trusted) {
                                trusted = trusted + id
                                persist()
                            }
                            ready = true
                            listener.onConnected(peer)
                        }
                    }
                    io.execute { writeLoop() }
                    while (!closed.get()) {
                        val frame = JSONObject(LanWire.read(input))
                        when (frame.getString("type")) {
                            "ping" -> continue
                            "data" -> deliver(frame.getJSONObject("body"))
                            else -> throw IOException("Unknown frame")
                        }
                    }
                }
            } catch (_: SocketTimeoutException) {
                fail("连接或配对超时")
            } catch (_: SSLException) {
                fail("安全连接已中断，请核对设备")
            } catch (_: Exception) {
                fail("设备未连接或网络已中断")
            } finally { close() }
        }

        private fun frame(type: String) = JSONObject().put("type", type)
        private fun write(json: JSONObject) = LanWire.write(output, json.toString())
        private fun read(type: String): JSONObject {
            val msg = JSONObject(LanWire.read(input, 4096))
            require(msg.getString("type") == type)
            return msg
        }

        private fun hello(id: String, tls: javax.net.ssl.SSLSocket): Peer {
            val known = id in pins
            val nonce = LanWire.nonce()
            write(frame("hello").put("v", 1).put("name", deviceName).put("known", known)
                .put("commit", LanWire.commitment(keys.id, nonce)))
            val greeting = read("hello")
            require(greeting.getInt("v") == 1)
            val peer = Peer(id, LanWire.name(greeting.getString("name")),
                target?.host ?: raw.inetAddress.hostAddress.orEmpty(), target?.port ?: raw.port)
            if (known && greeting.getBoolean("known")) return peer

            write(frame("reveal").put("nonce", nonce))
            val other = read("reveal").getString("nonce")
            require(LanWire.idPattern.matches(other) && LanWire.commitment(id, other) == greeting.getString("commit"))
            val code = if (target == null) LanWire.pairingCode(id, keys.id, other, nonce)
                else LanWire.pairingCode(keys.id, id, nonce, other)
            main.removeCallbacks(deadline)
            main.postDelayed(deadline, 90_000)
            tls.soTimeout = 90_000
            main.post {
                if (current === this && !closed.get()) {
                    awaitingConfirmation = true
                    listener.onPair(peer, code)
                }
            }
            read("accept")
            if (!accepted.await(90, TimeUnit.SECONDS) || closed.get()) throw SocketTimeoutException()
            return peer
        }

        fun approve() {
            io.execute {
                try {
                    write(frame("accept"))
                    accepted.countDown()
                } catch (_: Exception) { fail("配对连接已中断") }
            }
        }

        fun offer(msg: JSONObject) = !closed.get() && outbound.offer(msg)

        private fun writeLoop() {
            try {
                while (!closed.get()) {
                    val msg = outbound.poll(2500, TimeUnit.MILLISECONDS)
                    if (msg === end) break
                    write(if (msg == null) frame("ping") else frame("data").put("body", msg))
                }
            } catch (_: Exception) {
                fail("发送失败，连接已中断")
            } finally { close() }
        }

        private fun deliver(msg: JSONObject) {
            val receivedAt = SystemClock.elapsedRealtime()
            inboundSlots.acquire()
            main.post {
                try {
                    if (current === this && ready) listener.onData(msg, receivedAt)
                } finally { inboundSlots.release() }
            }
        }

        fun drain() {
            desktop.cancel(permanent = true)
            if (!outbound.offer(end)) close()
            else main.postDelayed({ close() }, 350)
        }

        private fun fail(reason: String) {
            main.post { finish(this, reason) }
            close()
        }

        fun close() {
            if (closed.compareAndSet(false, true)) {
                desktop.cancel(permanent = true)
                main.removeCallbacks(deadline)
                accepted.countDown()
                outbound.clear()
                outbound.offer(end)
                discard(raw)
            }
        }
    }
}

/** One control connection owns at most one video socket. Never run user code or
 * socket I/O under this lock. Late workers can only release their own candidate. */
internal class LanDesktop(private val now: () -> Long, private val discard: (Socket) -> Unit) {
    companion object {
        const val HANDSHAKE_MS = 4_000L
        private val tokenPattern = Regex("[0-9a-fA-F]{32}")
    }

    private class Request(val peer: String, token: String, val created: Long, val connected: (SSLSocket) -> Unit) {
        val proof = ("ILV1" + token).toByteArray(Charsets.US_ASCII)
    }

    private var closed = false
    private var request: Request? = null
    private var socket: Socket? = null
    private var started = 0L

    @Synchronized fun trackClient(client: Socket): Boolean {
        if (closed || request != null || socket?.isClosed == false || client.isClosed) return false
        socket = client
        return true
    }

    @Synchronized fun expect(peer: String, token: String, connected: (SSLSocket) -> Unit): Boolean {
        if (closed || request != null || socket != null || !LanWire.idPattern.matches(peer) ||
            !tokenPattern.matches(token)) return false
        request = Request(peer, token, now(), connected)
        return true
    }

    @Synchronized fun begin(control: Socket, candidate: Socket): Boolean {
        val pending = request ?: return false
        val time = now()
        if (socket != null || time - pending.created !in 0L..6_000L ||
            control.isClosed || candidate.isClosed || control.inetAddress == null ||
            candidate.inetAddress != control.inetAddress || control.localSocketAddress == null ||
            candidate.localSocketAddress != control.localSocketAddress) return false
        started = time
        socket = candidate
        return true
    }

    @Synchronized fun attached(candidate: Socket) = socket === candidate

    @Synchronized fun opening(candidate: Socket) = socket === candidate && request != null &&
        now() - started in 0L until HANDSHAKE_MS

    @Synchronized fun claim(candidate: Socket, peer: String, proof: ByteArray): ((SSLSocket) -> Unit)? {
        val pending = request ?: return null
        if (!opening(candidate) || peer != pending.peer || !MessageDigest.isEqual(proof, pending.proof)) return null
        request = null
        return pending.connected
    }

    @Synchronized fun expire(candidate: Socket) {
        if (socket === candidate && request != null) {
            socket = null
            discard(candidate)
        }
    }

    @Synchronized fun finished(candidate: Socket) {
        if (socket === candidate) socket = null
    }

    @Synchronized fun cancel(permanent: Boolean = false) {
        if (permanent) closed = true
        request = null
        socket?.let(discard)
        socket = null
    }
}
