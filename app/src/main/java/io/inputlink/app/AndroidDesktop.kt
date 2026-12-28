package io.inputlink.app

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import org.json.JSONObject
import javax.net.ssl.SSLSocket

/** A system consent result belongs only to the connection on which it was requested. */
internal class ProjectionGrant {
    private var serial = 0L
    var session = 0L
        private set
    var allowed = false
        private set
    val pending get() = session != 0L && !allowed

    fun begin(): Long {
        if (session != 0L) return 0L
        session = ++serial
        return session
    }

    fun matches(value: Long) = value != 0L && session == value
    fun confirm(value: Long): Boolean {
        if (!matches(value) || !pending) return false
        allowed = true
        return true
    }

    fun clear() {
        allowed = false
        session = 0L
    }
}

internal data class DesktopRequest(
    val lease: String, val ticket: String, val token: String, val start: Boolean, val low: Boolean
) {
    fun matches(other: DesktopRequest) =
        lease == other.lease && ticket == other.ticket && token == other.token

    companion object {
        fun parse(size: Int, lease: Any?, id: Any?, token: Any?, start: Any?, low: Any?): DesktopRequest? {
            if (size != 6 || lease !is String || lease.length !in 1..64 || id !is String ||
                id.length !in 1..64 || token !is String || token.length != 32 ||
                !token.all { it in 'a'..'f' || it in '0'..'9' } || start !is Boolean || low !is Boolean) return null
            return DesktopRequest(lease, id, token, start, low)
        }
    }
}

/** Main thread owns permission and control. The video worker only observes its own revocable job. */
internal object AndroidDesktop {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var app: Application
    private val lan get() = Link.desktopNetwork
    private lateinit var changed: () -> Unit
    private val grant = ProjectionGrant()
    private var subscription = ""
    private var resilient = false
    var supported = false
        private set
    val allowed get() = grant.allowed
    val pending get() = grant.pending
    private val media = Any()

    private class Job(val session: Long, val request: DesktopRequest, val width: Int, val height: Int,
                      val resilient: Boolean) {
        val created = SystemClock.elapsedRealtime()
        @Volatile var checked = created
        @Volatile var connected = false
    }
    @Volatile private var job: Job? = null

    fun init(context: Application, refresh: () -> Unit) {
        app = context
        changed = refresh
    }

    fun subscribe(lease: String, capable: Boolean, resync: Boolean) {
        cancelStream()
        subscription = if (capable) lease else ""
        resilient = capable && resync
        // The input phone can leave and return without breaking its paired connection.
        if (lease.isNotEmpty()) supported = capable
        access()
        changed()
    }

    private fun access() {
        if (subscription.isNotEmpty()) lan.send(JSONObject().put("type", "desktopAccess")
            .put("lease", subscription).put("allowed", allowed))
    }

    fun begin(): Long {
        if (!supported || !Link.isReceiver || Link.connectedName == null || Link.paused ||
            Link.peerPaused || !Link.mouseServiceEnabled) return 0
        return grant.begin().also { changed() }
    }

    fun accepts(session: Long) = grant.matches(session) && Link.isReceiver && Link.connectedName != null &&
        !Link.paused && !Link.peerPaused

    fun streaming(session: Long) = job?.let { it.session == session && it.connected } == true

    fun result(session: Long, code: Int, data: Intent?) {
        if (!accepts(session) || !pending) return
        if (code != Activity.RESULT_OK || data == null) return stopped(session, "")
        DesktopProjectionService.start(app, code, data, session)
    }

    fun granted(session: Long) {
        if (!accepts(session) || !grant.confirm(session)) return
        access()
        changed()
    }

    fun stopped(session: Long, reason: String) {
        if (!grant.matches(session)) return
        grant.clear()
        cancelStream()
        access()
        changed()
        if (reason.isNotBlank()) Toast.makeText(app, reason, Toast.LENGTH_SHORT).show()
    }

    fun revoke() {
        if (grant.session == 0L) return
        stopped(grant.session, "")
        DesktopProjectionService.stop(app)
    }

    fun disconnect() {
        subscription = ""
        supported = false
        revoke()
    }

    private fun status(request: DesktopRequest, state: String) {
        if (subscription == request.lease) lan.send(JSONObject().put("type", "desktopStatus")
            .put("lease", request.lease).put("id", request.ticket).put("token", request.token)
            .put("state", state))
    }

    fun cancelStream(state: String = "gone") {
        val old = job ?: return
        job = null
        main.removeCallbacks(check)
        lan.cancelDesktop()
        DesktopProjectionService.surface(old.session, null, 0, 0)
        status(old.request, state)
    }

    private val check = object : Runnable {
        override fun run() {
            val current = job ?: return
            val now = SystemClock.elapsedRealtime()
            val request = current.request
            val point = Link.desktopPosition(request.lease, request.ticket)
            if (job !== current) return
            if (!allowed || !accepts(current.session) || point == null ||
                point.width != current.width || point.height != current.height ||
                !current.connected && now - current.created >= 6000L) return cancelStream()
            current.checked = now
            main.postDelayed(this, 200)
        }
    }

    fun receive(message: JSONObject, receivedAt: Long) {
        val request = DesktopRequest.parse(message.length(), message.opt("lease"), message.opt("id"),
            message.opt("token"), message.opt("start"), message.opt("low")) ?: return
        if (subscription != request.lease) return
        if (!request.start) {
            if (job?.request?.matches(request) == true) cancelStream()
            return
        }
        if (!allowed || !accepts(grant.session) || job?.request?.matches(request) == true) return
        val point = Link.desktopPosition(request.lease, request.ticket)
        if (point == null || SystemClock.elapsedRealtime() - receivedAt !in 0L..2500L)
            return status(request, "gone")
        cancelStream()
        if (!allowed || subscription != request.lease) return
        val next = Job(grant.session, request, point.width, point.height, resilient)
        job = next
        if (!lan.expectDesktop(request.token) { socket -> serve(next, socket) })
            return cancelStream("ended")
        main.postDelayed(check, 200)
        status(request, if (next.resilient) "readySync" else "ready")
    }

    private fun serve(current: Job, socket: SSLSocket) {
        fun active() = job === current && !socket.isClosed &&
            SystemClock.elapsedRealtime() - current.checked <= 1000
        try {
            // Serialize detach/release with the next attach, even across a rapid ticket change.
            synchronized(media) {
                if (!active()) return
                current.connected = true
                AndroidDesktopSender(current.width, current.height, current.request.low, current.resilient)
                    .run(socket, ::active) { output, w, h ->
                        (output == null || active()) &&
                            DesktopProjectionService.surface(current.session, output, w, h)
                    }
            }
        } finally {
            main.post { if (job === current) cancelStream("ended") }
        }
    }
}
