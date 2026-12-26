package io.inputlink.app

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import java.net.Inet4Address
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * DNS-SD only supplies candidate addresses. A matching TLS fingerprint is
 * required even for devices previously observed at that exact address.
 * NSD is serialized because pre-34 Android allows a single outstanding resolve.
 */
@Suppress("DEPRECATION")
internal class LanDiscovery(
    context: Context,
    private val localId: String,
    private val devices: (List<Peer>) -> Unit,
    private val issue: (String) -> Unit
) {
    companion object {
        private const val TYPE = "_inputlink._tcp."
        private val work: ExecutorService = Executors.newSingleThreadExecutor()
    }

    private val app = context.applicationContext
    private val manager by lazy { app.getSystemService(NsdManager::class.java)!! }
    private val known = LinkedHashMap<String, Peer>()
    private val found = LinkedHashMap<String, NsdServiceInfo>()
    private val waiting = LinkedHashSet<String>()
    private var resolving = false
    private var registration: NsdManager.RegistrationListener? = null
    private var browsing: NsdManager.DiscoveryListener? = null
    private var multicast: WifiManager.MulticastLock? = null
    @Volatile private var stopped = false

    private fun run(block: () -> Unit) {
        work.execute {
            if (!stopped) try {
                block()
            } catch (_: RuntimeException) {
                issue("局域网发现不可用，请检查权限或使用扫码配对")
            }
        }
    }

    fun publish(name: String, port: Int) = run {
        val service = NsdServiceInfo().apply {
            serviceName = "InputLink-${localId.take(12)}-$port"
            serviceType = TYPE
            this.port = port
            setAttribute("id", localId)
            setAttribute("name", name)
            setAttribute("v", "1")
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) = Unit
            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(info: NsdServiceInfo, error: Int) = Unit
            override fun onRegistrationFailed(info: NsdServiceInfo, error: Int) = run {
                registration = null
                issue("无法发布设备，请在输入端扫描二维码")
            }
        }
        manager.registerService(service, NsdManager.PROTOCOL_DNS_SD, listener)
        registration = listener
    }

    fun browse() = run {
        // Some devices filter multicast responses while on Wi-Fi. The system
        // discovery implementation can still work when this lock isn't available.
        multicast = runCatching {
            app.getSystemService(WifiManager::class.java)?.createMulticastLock("InputLink:NSD")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }.getOrNull()
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type: String) = Unit
            override fun onDiscoveryStopped(type: String) = Unit
            override fun onStartDiscoveryFailed(type: String, code: Int) = run {
                browsing = null
                issue("无法搜索设备，请检查本地网络权限或扫码配对")
            }
            override fun onStopDiscoveryFailed(type: String, code: Int) = Unit

            override fun onServiceFound(service: NsdServiceInfo) = run {
                val key = service.serviceName
                if (key !in found && found.size >= 64) return@run
                found[key] = service
                waiting.add(key)
                resolveNext()
            }

            override fun onServiceLost(service: NsdServiceInfo) = run {
                val key = service.serviceName
                waiting.remove(key)
                found.remove(key)
                if (known.remove(key) != null) devices(known.values.distinctBy(Peer::id))
            }
        }
        manager.discoverServices(TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        browsing = listener
    }

    private fun resolveNext() {
        if (resolving || stopped) return
        val key = waiting.firstOrNull() ?: return
        waiting.remove(key)
        val service = found[key] ?: return resolveNext()
        val callback = object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, error: Int) = run {
                resolving = false
                resolveNext()
            }

            override fun onServiceResolved(info: NsdServiceInfo) = run {
                resolving = false
                if (found[key] === service) {
                    toPeer(info)?.let {
                        known.entries.removeAll { entry -> entry.value.id == it.id }
                        known[key] = it
                        devices(known.values.distinctBy(Peer::id))
                    }
                }
                resolveNext()
            }
        }
        resolving = true
        try {
            manager.resolveService(service, callback)
        } catch (_: RuntimeException) {
            resolving = false
            resolveNext()
        }
    }

    private fun toPeer(service: NsdServiceInfo): Peer? {
        val attrs = service.attributes
        if (attrs["v"]?.toString(Charsets.UTF_8) != "1") return null
        val id = attrs["id"]?.toString(Charsets.UTF_8) ?: return null
        if (localId == id || !LanWire.idPattern.matches(id) || service.port !in 1..65535) return null
        val hosts = if (Build.VERSION.SDK_INT >= 34) service.hostAddresses else listOfNotNull(service.host)
        val address = hosts.filter(LanWire::isLocal).minByOrNull { if (it is Inet4Address) 0 else 1 }
        val ip = address?.hostAddress ?: return null
        val name = attrs["name"]?.toString(Charsets.UTF_8) ?: service.serviceName
        return Peer(id, LanWire.name(name), ip, service.port)
    }

    fun stop() {
        stopped = true
        work.execute {
            browsing?.let { runCatching { manager.stopServiceDiscovery(it) } }
            registration?.let { runCatching { manager.unregisterService(it) } }
            multicast?.let { runCatching { it.release() } }
        }
    }
}
