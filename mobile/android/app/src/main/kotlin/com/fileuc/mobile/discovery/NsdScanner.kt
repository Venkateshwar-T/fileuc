package com.fileuc.mobile.discovery

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.net.Inet4Address
import java.util.concurrent.ConcurrentHashMap

/**
 * Lifecycle-bound LAN mDNS scanner for `_fileuc._tcp.` services.
 * Strictly filters valid IPv4 addresses and marshals callbacks to the main thread.
 */
class NsdScanner(
    context: Context,
    private val onDiscovered: (Map<String, String>) -> Unit
) {
    private val nsdManager = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val discoveredEndpoints = ConcurrentHashMap<String, String>()
    private val serviceNameToPcId = ConcurrentHashMap<String, String>()
    private val pendingResolveQueue = ArrayDeque<NsdServiceInfo>()
    private val stateLock = Any()
    private var resolving = false
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var stopping = false
    private var restartPending = false

    @Volatile
    private var running = false

    fun start() {
        synchronized(stateLock) {
            if (running) return
            if (stopping) {
                restartPending = true
                return
            }
            startDiscoveryLocked()
        }
    }

    private fun startDiscoveryLocked() {
        running = true
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {}

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (!running || !serviceInfo.serviceType.contains("_fileuc")) return
                enqueueResolve(serviceInfo)
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                val pcId = serviceNameToPcId.remove(serviceInfo.serviceName) ?: return
                if (discoveredEndpoints.remove(pcId) != null) {
                    emitUpdate()
                }
            }

            override fun onDiscoveryStopped(serviceType: String) {
                synchronized(stateLock) {
                    stopping = false
                    if (restartPending) {
                        restartPending = false
                        startDiscoveryLocked()
                    }
                }
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                synchronized(stateLock) {
                    running = false
                    discoveryListener = null
                }
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                synchronized(stateLock) {
                    running = false
                    stopping = false
                    restartPending = false
                    discoveryListener = null
                }
            }
        }

        discoveryListener = listener
        try {
            nsdManager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (_: Exception) {
            running = false
            discoveryListener = null
        }
    }

    private fun enqueueResolve(info: NsdServiceInfo) {
        synchronized(pendingResolveQueue) {
            if (pendingResolveQueue.none { it.serviceName == info.serviceName }) {
                pendingResolveQueue.addLast(info)
            }
            if (!resolving) {
                resolving = true
                resolveNextLocked()
            }
        }
    }

    private fun resolveNextLocked() {
        if (!running || pendingResolveQueue.isEmpty()) {
            resolving = false
            return
        }
        val next = pendingResolveQueue.removeFirst()
        try {
            @Suppress("DEPRECATION")
            nsdManager.resolveService(
                next,
                object : NsdManager.ResolveListener {
                    override fun onResolveFailed(si: NsdServiceInfo, errorCode: Int) {
                        synchronized(pendingResolveQueue) { resolveNextLocked() }
                    }

                    override fun onServiceResolved(resolved: NsdServiceInfo) {
                        handleResolved(resolved)
                        synchronized(pendingResolveQueue) { resolveNextLocked() }
                    }
                }
            )
        } catch (_: Exception) {
            synchronized(pendingResolveQueue) { resolveNextLocked() }
        }
    }

    private fun handleResolved(resolved: NsdServiceInfo) {
        val port = resolved.port
        if (port <= 0) return

        val ipv4 = pickValidIpv4(resolved) ?: return
        val idBytes = resolved.attributes["id"] ?: return
        val pcId = String(idBytes, Charsets.UTF_8).trim()
        if (pcId.isEmpty()) return

        serviceNameToPcId[resolved.serviceName] = pcId
        discoveredEndpoints[pcId] = "$ipv4:$port"
        emitUpdate()
    }

    @Suppress("DEPRECATION")
    private fun pickValidIpv4(resolved: NsdServiceInfo): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val v4 = resolved.hostAddresses.firstOrNull {
                it is Inet4Address && !it.isLoopbackAddress && !it.isLinkLocalAddress
            }
            if (v4 != null) return v4.hostAddress
        }
        val single = resolved.host
        return if (single is Inet4Address && !single.isLoopbackAddress && !single.isLinkLocalAddress) {
            single.hostAddress
        } else {
            null
        }
    }

    private fun emitUpdate() {
        val snapshot = HashMap(discoveredEndpoints)
        mainHandler.post {
            if (running) {
                onDiscovered(snapshot)
            }
        }
    }

    fun restart() {
        synchronized(stateLock) {
            if (!running && !stopping) {
                startDiscoveryLocked()
                return
            }
            stopLocked(clearCache = false)
            if (stopping) {
                restartPending = true
            } else {
                startDiscoveryLocked()
            }
        }
    }

    fun stop() {
        synchronized(stateLock) {
            restartPending = false
            stopLocked(clearCache = true)
        }
    }

    private fun stopLocked(clearCache: Boolean) {
        if (!running && discoveryListener == null) return
        running = false
        synchronized(pendingResolveQueue) {
            pendingResolveQueue.clear()
            resolving = false
        }
        if (clearCache) {
            discoveredEndpoints.clear()
            serviceNameToPcId.clear()
        }
        val listener = discoveryListener
        discoveryListener = null
        if (listener != null) {
            stopping = true
            val failedStop = runCatching { nsdManager.stopServiceDiscovery(listener) }.isFailure
            if (failedStop) {
                stopping = false
            }
        }
    }

    companion object {
        private const val SERVICE_TYPE = "_fileuc._tcp."
    }
}
