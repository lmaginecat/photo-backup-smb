package com.dsh.photobak

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.Looper
import com.dsh.photobak.util.LanScan
import com.dsh.photobak.util.SmbReachability
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections
import kotlin.coroutines.resume

/**
 * 局域网 SMB 服务器发现：mDNS（`_smb._tcp`）+ 同网段 445 端口并发探测。
 *
 * 为什么要两条腿：很多 NAS/路由器不广播 mDNS，但 445 一定开着；反过来某些
 * 设备屏蔽了端口扫描的突发连接，mDNS 却能直接给出主机名。两者合并去重后
 * 交给用户点选，比手输 IP 少出错。
 */
object LanScanner {

    data class Result(
        val localIp: String?,
        val mdnsHosts: List<String>,
        val portHosts: List<String>,
        val hosts: List<String>,
    )

    suspend fun scan(
        context: Context,
        onProgress: (String) -> Unit = {},
    ): Result = withContext(Dispatchers.IO) {
        val localIp = localIpv4()
        val candidates = LanScan.candidateHosts(localIp.orEmpty())

        onProgress("正在通过 mDNS 搜索局域网 SMB 服务…")
        val mdns = discoverMdns(context)

        onProgress("正在探测 ${candidates.size} 个地址的 445 端口…")
        val scanned = probeHosts(candidates)

        Result(
            localIp = localIp,
            mdnsHosts = mdns,
            portHosts = scanned,
            hosts = LanScan.mergeHosts(mdns, scanned),
        )
    }

    /** 本机在局域网里的 IPv4 地址（site-local、非回环）。 */
    fun localIpv4(): String? = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .firstOrNull { !it.isLoopbackAddress && it.isSiteLocalAddress }
            ?.hostAddress
    }.getOrNull()

    private suspend fun probeHosts(hosts: List<String>): List<String> {
        if (hosts.isEmpty()) return emptyList()
        return coroutineScope {
            val semaphore = Semaphore(PROBE_CONCURRENCY)
            hosts.map { host ->
                async(Dispatchers.IO) {
                    semaphore.withPermit {
                        if (SmbReachability.probe(host, SmbReachability.DEFAULT_PORT, PROBE_TIMEOUT_MS)) host else null
                    }
                }
            }.awaitAll().filterNotNull().sortedBy { it.substringAfterLast('.').toIntOrNull() ?: Int.MAX_VALUE }
        }
    }

    /**
     * mDNS 搜索最多等 [MDNS_WAIT_MS]，到点即停止并返回已发现的主机。
     * NsdManager 的调用统一 post 到主线程，避免在 IO 线程直接调用部分 ROM 不接受的 API。
     */
    private suspend fun discoverMdns(context: Context): List<String> {
        val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return emptyList()
        val found: MutableSet<String> = Collections.synchronizedSet(LinkedHashSet())
        withTimeoutOrNull(MDNS_WAIT_MS) {
            collectMdns(nsd, found)
        }
        return synchronized(found) { found.toList() }
    }

    private suspend fun collectMdns(nsd: NsdManager, found: MutableSet<String>) =
        suspendCancellableCoroutine<Unit> { cont ->
            val main = Handler(Looper.getMainLooper())
            val queue = ArrayDeque<NsdServiceInfo>()
            var resolving = false

            fun resolveNext() {
                if (!cont.isActive || resolving) return
                val next = queue.removeFirstOrNull() ?: return
                resolving = true
                main.post {
                    if (!cont.isActive) return@post
                    runCatching {
                        nsd.resolveService(next, object : NsdManager.ResolveListener {
                            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                                resolving = false
                                main.post { resolveNext() }
                            }

                            override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                                val host = serviceInfo.host?.hostAddress?.takeIf { it.isNotBlank() }
                                    ?: serviceInfo.host?.hostName
                                if (!host.isNullOrBlank()) {
                                    found += host.trim().removePrefix("[").removeSuffix("]")
                                }
                                resolving = false
                                main.post { resolveNext() }
                            }
                        })
                    }.onFailure {
                        resolving = false
                        main.post { resolveNext() }
                    }
                }
            }

            val listener = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(regType: String) = Unit

                override fun onServiceFound(service: NsdServiceInfo) {
                    main.post {
                        if (!cont.isActive) return@post
                        queue.addLast(service)
                        resolveNext()
                    }
                }

                override fun onServiceLost(service: NsdServiceInfo) = Unit

                override fun onDiscoveryStopped(serviceType: String) = Unit

                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                    if (cont.isActive) cont.resume(Unit)
                }

                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                    if (cont.isActive) cont.resume(Unit)
                }
            }

            cont.invokeOnCancellation {
                main.post { runCatching { nsd.stopServiceDiscovery(listener) } }
            }
            main.post {
                runCatching {
                    nsd.discoverServices("_smb._tcp", NsdManager.PROTOCOL_DNS_SD, listener)
                }.onFailure {
                    if (cont.isActive) cont.resume(Unit)
                }
            }
        }

    private const val MDNS_WAIT_MS = 2_500L
    private const val PROBE_TIMEOUT_MS = 400
    private const val PROBE_CONCURRENCY = 48
}
