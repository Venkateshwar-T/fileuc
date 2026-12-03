package com.fileuc.mobile.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import uniffi.fileuc_mobile_core.MobileCoreException
import uniffi.fileuc_mobile_core.pingPairedPc
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

enum class LanStatus {
    CHECKING,
    WIFI_READY,
    CELLULAR_ONLY,
    OFFLINE
}

data class LanNetworkState(
    val status: LanStatus = LanStatus.CHECKING,
    val hasVpn: Boolean = false,
    val networkEpoch: Long = 0L
)

enum class FailureReason {
    NO_WIFI,
    APP_CLOSED_ON_PC,
    PC_OFFLINE_OR_DIFF_NET,
    AUTH_REVOKED,
    UNKNOWN
}

data class DiagnosedIssue(
    val reason: FailureReason,
    val shortHint: String,
    val detailMessage: String
)

sealed class ProbeResult {
    data object Reachable : ProbeResult()
    data class AuthRevoked(val message: String) : ProbeResult()
    data class Unreachable(val issue: DiagnosedIssue) : ProbeResult()
}

/**
 * Tracks active Wi-Fi / LAN / Hotspot / Cellular / VPN transport state without blocking
 * UI threads, emitting main-thread callbacks only when the effective state changes.
 */
class LanNetworkMonitor(
    context: Context,
    private val onStateChanged: (LanNetworkState) -> Unit
) {
    private val appContext = context.applicationContext
    private val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val trackedNetworks = ConcurrentHashMap<Network, NetworkCapabilities>()
    private val registered = AtomicBoolean(false)
    private val epochCounter = AtomicLong(0L)
    private var scope: CoroutineScope? = null

    @Volatile
    private var lastEmitted: LanNetworkState? = null

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            cm.getNetworkCapabilities(network)?.let { caps ->
                trackedNetworks[network] = caps
                if (hasLanTransport(caps)) {
                    epochCounter.incrementAndGet()
                }
            }
            refreshAsync()
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            val prev = trackedNetworks.put(network, networkCapabilities)
            if (hasLanTransport(networkCapabilities) && (prev == null || !hasLanTransport(prev))) {
                epochCounter.incrementAndGet()
            }
            refreshAsync()
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            val caps = trackedNetworks[network] ?: cm.getNetworkCapabilities(network)
            if (caps != null && hasLanTransport(caps)) {
                epochCounter.incrementAndGet()
            }
            refreshAsync()
        }

        override fun onLost(network: Network) {
            val removed = trackedNetworks.remove(network)
            if (removed != null && hasLanTransport(removed)) {
                epochCounter.incrementAndGet()
            }
            refreshAsync()
        }
    }

    fun start() {
        if (!registered.compareAndSet(false, true)) return
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        cm.activeNetwork?.let { active ->
            cm.getNetworkCapabilities(active)?.let { caps ->
                trackedNetworks[active] = caps
            }
        }

        val request = NetworkRequest.Builder()
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        runCatching {
            cm.registerNetworkCallback(request, callback)
        }.onFailure {
            registered.set(false)
        }
        refreshAsync()
    }

    fun refreshAsync() {
        scope?.launch {
            val next = computeState()
            if (next != lastEmitted) {
                lastEmitted = next
                mainHandler.post {
                    if (registered.get()) {
                        onStateChanged(next)
                    }
                }
            }
        }
    }

    private fun computeState(): LanNetworkState {
        var hasWifi = false
        var hasCellular = false
        var hasVpn = false

        for (caps in trackedNetworks.values) {
            if (hasLanTransport(caps)) hasWifi = true
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) hasCellular = true
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) hasVpn = true
        }

        if (!hasWifi && !hasCellular) {
            cm.activeNetwork?.let { active ->
                cm.getNetworkCapabilities(active)?.let { caps ->
                    if (hasLanTransport(caps)) hasWifi = true
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) hasCellular = true
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) hasVpn = true
                }
            }
        }

        // Also treat active Wi-Fi hotspot / USB tethering interfaces as LAN-capable so hotspot users are never blocked.
        val hasLocalAp = !hasWifi && hasActiveLanOrHotspotInterface()
        val status = when {
            hasWifi || hasLocalAp -> LanStatus.WIFI_READY
            hasCellular -> LanStatus.CELLULAR_ONLY
            else -> LanStatus.OFFLINE
        }
        return LanNetworkState(
            status = status,
            hasVpn = hasVpn,
            networkEpoch = epochCounter.get()
        )
    }

    fun stop() {
        if (!registered.compareAndSet(true, false)) return
        runCatching { cm.unregisterNetworkCallback(callback) }
        trackedNetworks.clear()
        scope?.cancel()
        scope = null
    }

    companion object {
        private fun hasLanTransport(caps: NetworkCapabilities): Boolean {
            return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        }

        /** One-shot synchronous check intended for background IO workers like TransferWorker. */
        fun snapshot(context: Context): LanNetworkState {
            val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val active = cm.activeNetwork
            val caps = active?.let { cm.getNetworkCapabilities(it) }
            val hasWifi = caps != null && hasLanTransport(caps)
            val hasCellular = caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
            val hasVpn = caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            val hasLocalAp = !hasWifi && hasActiveLanOrHotspotInterface()
            val status = when {
                hasWifi || hasLocalAp -> LanStatus.WIFI_READY
                hasCellular -> LanStatus.CELLULAR_ONLY
                else -> LanStatus.OFFLINE
            }
            return LanNetworkState(status = status, hasVpn = hasVpn)
        }

        private fun hasActiveLanOrHotspotInterface(): Boolean {
            return runCatching {
                val ifaces = NetworkInterface.getNetworkInterfaces() ?: return false
                for (iface in ifaces) {
                    if (!iface.isUp || iface.isLoopback) continue
                    val name = iface.name.lowercase()
                    val isLanLike = name.startsWith("wlan") ||
                        name.startsWith("ap") ||
                        name.startsWith("swlan") ||
                        name.startsWith("eth") ||
                        name.startsWith("rndis")
                    if (!isLanLike) continue
                    for (addr in iface.inetAddresses) {
                        if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                            return@runCatching true
                        }
                    }
                }
                false
            }.getOrDefault(false)
        }
    }
}

object LanReachability {
    private const val DEFAULT_FAST_TCP_TIMEOUT_MS = 1350

    /**
     * Performs a bounded TCP check (~1.35s) followed by authenticated pingPairedPc()
     * so offline PCs fail fast with specific OS-level diagnosis instead of blocking 6s.
     */
    fun probePairedPc(
        pcName: String,
        endpoint: String,
        certFp: String,
        deviceToken: String,
        lanState: LanNetworkState,
        tcpTimeoutMs: Int = DEFAULT_FAST_TCP_TIMEOUT_MS
    ): ProbeResult {
        val parsed = parseHostPort(endpoint)
        if (parsed == null) {
            return ProbeResult.Unreachable(
                DiagnosedIssue(
                    reason = FailureReason.UNKNOWN,
                    shortHint = "Invalid saved address",
                    detailMessage = "$pcName has an invalid saved address. Try re-pairing."
                )
            )
        }

        try {
            Socket().use { sock ->
                sock.soTimeout = tcpTimeoutMs
                sock.connect(InetSocketAddress(parsed.first, parsed.second), tcpTimeoutMs)
            }
        } catch (e: Exception) {
            val issue = diagnoseNetworkError(
                pcName = pcName,
                rawError = "${e.javaClass.simpleName}: ${e.message.orEmpty()}",
                lanState = lanState
            )
            return ProbeResult.Unreachable(issue)
        }

        return try {
            pingPairedPc(endpoint, certFp, deviceToken)
            ProbeResult.Reachable
        } catch (e: MobileCoreException.Auth) {
            ProbeResult.AuthRevoked(e.msg)
        } catch (e: Exception) {
            ProbeResult.Unreachable(diagnoseThrowable(pcName, e, lanState))
        }
    }

    /** Probes all paired PCs concurrently so multi-PC setups never multiply wait times. */
    suspend fun probeBatch(
        pcs: List<Triple<String, String, Triple<String, String, String>>>,
        lanState: LanNetworkState
    ): Map<String, ProbeResult> = coroutineScope {
        // Triple(pcId, pcName, Triple(endpoint, certFp, deviceToken))
        pcs.map { (pcId, pcName, creds) ->
            async(Dispatchers.IO) {
                pcId to probePairedPc(
                    pcName = pcName,
                    endpoint = creds.first,
                    certFp = creds.second,
                    deviceToken = creds.third,
                    lanState = lanState
                )
            }
        }.awaitAll().toMap()
    }

    fun diagnoseThrowable(
        pcName: String?,
        t: Throwable,
        lanState: LanNetworkState,
        isInternetTarget: Boolean = false,
        isLocalQrTarget: Boolean = false
    ): DiagnosedIssue {
        val label = pcName?.takeIf { it.isNotBlank() } ?: "PC"
        val isLocalQr = isLocalQrTarget || pcName == "QR Receiver"
        return when (t) {
            is MobileCoreException.Auth -> DiagnosedIssue(
                reason = FailureReason.AUTH_REVOKED,
                shortHint = "Pairing revoked",
                detailMessage = if (isLocalQr) {
                    "This Local QR session has expired. Keep the popup open on PC and scan again."
                } else {
                    "$label unpaired this phone or the session expired."
                }
            )
            is MobileCoreException.Security -> DiagnosedIssue(
                reason = FailureReason.PC_OFFLINE_OR_DIFF_NET,
                shortHint = "Device identity mismatch",
                detailMessage = "Another device may be using $label's old Wi-Fi address, or the PC was reset."
            )
            is MobileCoreException.Network -> diagnoseNetworkError(label, t.msg, lanState, isInternetTarget, isLocalQr)
            is MobileCoreException.InvalidQr -> DiagnosedIssue(
                reason = FailureReason.UNKNOWN,
                shortHint = "Invalid QR",
                detailMessage = t.msg
            )
            is MobileCoreException.Http -> {
                if (t.code.toInt() == 409 || t.msg.contains("Maximum 2", ignoreCase = true)) {
                    DiagnosedIssue(
                        reason = FailureReason.UNKNOWN,
                        shortHint = "Pairing limit reached (2 max)",
                        detailMessage = "This PC already has 2 paired phones. Unpair one in PC Preferences first."
                    )
                } else {
                    DiagnosedIssue(
                        reason = FailureReason.UNKNOWN,
                        shortHint = "Server returned error ${t.code}",
                        detailMessage = t.msg.takeIf { it.isNotBlank() } ?: "$label returned error ${t.code}"
                    )
                }
            }
            is MobileCoreException.Io -> DiagnosedIssue(
                reason = FailureReason.UNKNOWN,
                shortHint = t.msg,
                detailMessage = t.msg
            )
            is MobileCoreException.Cancelled -> DiagnosedIssue(
                reason = FailureReason.UNKNOWN,
                shortHint = "Transfer cancelled",
                detailMessage = "Transfer cancelled"
            )
            else -> {
                val raw = t.message?.trim().orEmpty().removePrefix("msg=")
                val lower = raw.lowercase()
                val looksLikeNetwork = lanState.status != LanStatus.WIFI_READY ||
                    lower.contains("timeout") ||
                    lower.contains("timed out") ||
                    lower.contains("refused") ||
                    lower.contains("unreachable") ||
                    lower.contains("route") ||
                    lower.contains("reset") ||
                    lower.contains("socket") ||
                    lower.contains("connect")
                if (looksLikeNetwork) {
                    diagnoseNetworkError(label, raw, lanState, isInternetTarget, isLocalQr)
                } else {
                    val msg = raw.ifEmpty { "Something went wrong" }
                    DiagnosedIssue(FailureReason.UNKNOWN, msg, msg)
                }
            }
        }
    }

    fun diagnoseNetworkError(
        pcName: String,
        rawError: String,
        lanState: LanNetworkState,
        isInternetTarget: Boolean = false,
        isLocalQrTarget: Boolean = false
    ): DiagnosedIssue {
        val lower = rawError.lowercase()
        val isLocalQr = isLocalQrTarget || pcName == "QR Receiver"

        if (isInternetTarget) {
            if (lanState.status == LanStatus.OFFLINE) {
                return DiagnosedIssue(
                    reason = FailureReason.NO_WIFI,
                    shortHint = "No internet connection",
                    detailMessage = "No internet connection — connect to Wi-Fi or mobile data and try again."
                )
            }
            if (lower.contains("unknownhost") ||
                lower.contains("dns") ||
                lower.contains("nodename") ||
                lower.contains("unable to resolve") ||
                lower.contains("no address associated")
            ) {
                return DiagnosedIssue(
                    reason = FailureReason.PC_OFFLINE_OR_DIFF_NET,
                    shortHint = "Internet link not ready",
                    detailMessage = "Internet link could not be reached. Wait a moment or scan the QR again."
                )
            }
            return DiagnosedIssue(
                reason = FailureReason.PC_OFFLINE_OR_DIFF_NET,
                shortHint = "Internet transfer interrupted",
                detailMessage = "Could not reach the PC over the Internet link. Keep the popup open on the PC and try again."
            )
        }

        if (lower.contains("econnrefused") ||
            lower.contains("connection refused") ||
            lower.contains("actively refused")
        ) {
            return DiagnosedIssue(
                reason = FailureReason.APP_CLOSED_ON_PC,
                shortHint = if (isLocalQr) "Local QR closed" else "Open FileUC on PC",
                detailMessage = if (isLocalQr) {
                    "This Local QR session has closed on PC. Keep the popup open and scan again."
                } else {
                    "$pcName is on Wi-Fi, but FileUC isn't running there. Open FileUC on $pcName."
                }
            )
        }

        if (lanState.status == LanStatus.OFFLINE) {
            return DiagnosedIssue(
                reason = FailureReason.NO_WIFI,
                shortHint = "No Wi-Fi connection",
                detailMessage = if (isLocalQr) {
                    "No Wi-Fi connection — connect to your PC's Wi-Fi for Local QR, or scan the Internet tab QR."
                } else {
                    "No network connection — turn on Wi-Fi to reach $pcName, or scan Receive QR."
                }
            )
        }

        if (lanState.status == LanStatus.CELLULAR_ONLY) {
            return DiagnosedIssue(
                reason = FailureReason.NO_WIFI,
                shortHint = "On mobile data — needs Wi-Fi",
                detailMessage = if (isLocalQr) {
                    "You're on mobile data — connect to the same Wi-Fi as your PC for Local QR, or scan the Internet tab QR."
                } else {
                    "You're on mobile data — connect to the same Wi-Fi as $pcName, or scan an Internet QR."
                }
            )
        }

        if (lower.contains("enetunreach") || lower.contains("network is unreachable")) {
            return DiagnosedIssue(
                reason = FailureReason.NO_WIFI,
                shortHint = "Network unreachable",
                detailMessage = if (isLocalQr) {
                    "Wi-Fi isn't reachable right now — connect to your PC's Wi-Fi for Local QR, or scan the Internet tab QR."
                } else {
                    "Wi-Fi isn't reachable right now — connect to your PC's Wi-Fi, or scan Receive QR."
                }
            )
        }

        if (lanState.hasVpn) {
            return DiagnosedIssue(
                reason = FailureReason.PC_OFFLINE_OR_DIFF_NET,
                shortHint = "VPN may block local Wi-Fi",
                detailMessage = if (isLocalQr) {
                    "Local QR unreachable — your VPN may be blocking local Wi-Fi transfers."
                } else {
                    "$pcName unreachable — your VPN may be blocking local Wi-Fi transfers."
                }
            )
        }

        return DiagnosedIssue(
            reason = FailureReason.PC_OFFLINE_OR_DIFF_NET,
            shortHint = "Offline or different Wi-Fi",
            detailMessage = if (isLocalQr) {
                "Cannot reach Local QR — connect to the same Wi-Fi as your PC, or scan the Internet tab QR."
            } else {
                "$pcName is off, asleep, or on a different Wi-Fi."
            }
        )
    }

    private fun parseHostPort(endpoint: String): Pair<String, Int>? {
        val trimmed = endpoint.trim()
        val idx = trimmed.lastIndexOf(':')
        if (idx <= 0 || idx >= trimmed.length - 1) return null
        val host = trimmed.substring(0, idx).removePrefix("[").removeSuffix("]")
        val port = trimmed.substring(idx + 1).toIntOrNull() ?: return null
        if (host.isBlank() || port !in 1..65535) return null
        return host to port
    }
}
