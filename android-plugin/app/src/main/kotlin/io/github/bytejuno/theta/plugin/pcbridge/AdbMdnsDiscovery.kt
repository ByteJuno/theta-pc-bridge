package io.github.bytejuno.theta.plugin.pcbridge

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

internal data class AdbMdnsService(val serviceName: String, val host: String, val port: Int, val isLocal: Boolean)

/** Bounded discovery. A remote phone's port must never replace this phone's loopback ADB port. */
internal class AdbMdnsDiscovery(private val context: Context) {
    private val nsd = context.getSystemService(Context.NSD_SERVICE) as NsdManager

    @Suppress("DEPRECATION")
    suspend fun discover(timeoutMs: Long = 5000): List<AdbMdnsService> {
        val found = ConcurrentHashMap<String, AdbMdnsService>()
        val finished = CompletableDeferred<Unit>()
        val gate = Any()
        val queue = ArrayDeque<NsdServiceInfo>()
        var resolving = false
        var closed = false
        var discoveryStarted = false
        var discoveryError: String? = null
        val localAddresses = runCatching {
            Collections.list(NetworkInterface.getNetworkInterfaces()).flatMap { Collections.list(it.inetAddresses) }.map { addressKey(it) }.toSet()
        }.getOrDefault(emptySet())

        // Android's legacy resolver accepts only one outstanding request per listener.
        fun resolveNext() {
            synchronized(gate) {
                if (closed || resolving || queue.isEmpty()) return
                val service = queue.removeFirst()
                resolving = true
                try {
                    nsd.resolveService(service, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(info: NsdServiceInfo, code: Int) {
                            synchronized(gate) { resolving = false; resolveNext() }
                        }
                        override fun onServiceResolved(info: NsdServiceInfo) {
                            synchronized(gate) {
                                if (!closed && info.port in 1..65535) {
                                    info.host?.let { host ->
                                        found[info.serviceName] = AdbMdnsService(info.serviceName, host.hostAddress.orEmpty(), info.port,
                                            host.isLoopbackAddress || addressKey(host) in localAddresses)
                                    }
                                }
                                resolving = false; resolveNext()
                            }
                        }
                    })
                } catch (_: RuntimeException) { resolving = false; resolveNext() }
            }
        }
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type: String) {
                synchronized(gate) {
                    discoveryStarted = true
                    if (closed) runCatching { nsd.stopServiceDiscovery(this) }
                }
            }
            override fun onDiscoveryStopped(type: String) { finished.complete(Unit) }
            override fun onStartDiscoveryFailed(type: String, code: Int) {
                synchronized(gate) {
                    discoveryError = BridgeL10n.tr(
                        "mDNS 扫描启动失败 ($code)",
                        "Failed to start mDNS scan ($code)",
                        context,
                    )
                }
                finished.complete(Unit)
            }
            override fun onStopDiscoveryFailed(type: String, code: Int) { finished.complete(Unit) }
            override fun onServiceFound(info: NsdServiceInfo) {
                synchronized(gate) { if (!closed) { queue.add(info); resolveNext() } }
            }
            override fun onServiceLost(info: NsdServiceInfo) { found.remove(info.serviceName) }
        }
        try {
            nsd.discoverServices("_adb-tls-connect._tcp.", NsdManager.PROTOCOL_DNS_SD, listener)
            withTimeoutOrNull(timeoutMs.coerceIn(100, 15000)) { finished.await() }
        } finally {
            synchronized(gate) {
                closed = true; queue.clear()
                if (discoveryStarted) runCatching { nsd.stopServiceDiscovery(listener) }
            }
        }
        synchronized(gate) { discoveryError?.let { error(it) } }
        return found.values.sortedWith(compareByDescending<AdbMdnsService> { it.isLocal }.thenBy { it.serviceName })
    }

    private fun addressKey(address: InetAddress): String = address.address.joinToString(",")
}
