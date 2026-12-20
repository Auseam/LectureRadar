package io.github.auseam.lectureradar

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import java.io.IOException
import java.net.Proxy
import java.net.URI
import java.net.URL
import java.util.Locale
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException

enum class StartupResult {
    Reachable,
    NotApplicable,
    ExistingVpn,
    VpnStateUnknown,
    ReceiverUnavailable,
    ConnectRequestedButUnreachable,
    TlsFailure,
    EndpointRejected,
    Cancelled,
}

internal enum class StartupProbe { Reachable, Offline, TlsFailure, EndpointRejected }
internal enum class VisibleVpn { Present, Absent, Unknown }
internal enum class VpnRequest { Sent, AlreadyRequested, ExistingVpn, Unknown, Unavailable, Cancelled }

internal fun startupProbe(
    endpoint: URL,
    timeoutMillis: Int,
    open: (URL) -> HttpsURLConnection = { it.openConnection(Proxy.NO_PROXY) as HttpsURLConnection },
): StartupProbe {
    val http = try {
        open(endpoint)
    } catch (_: IOException) {
        return StartupProbe.Offline
    }
    return try {
        http.requestMethod = "GET"
        http.instanceFollowRedirects = false
        http.useCaches = false
        http.connectTimeout = (timeoutMillis / 2).coerceAtLeast(1)
        http.readTimeout = (timeoutMillis - http.connectTimeout).coerceAtLeast(1)
        when (http.responseCode) {
            200, 401, 403 -> StartupProbe.Reachable
            else -> StartupProbe.EndpointRejected
        }
    } catch (_: SSLException) {
        StartupProbe.TlsFailure
    } catch (_: IOException) {
        StartupProbe.Offline
    } catch (_: SecurityException) {
        StartupProbe.EndpointRejected
    } finally {
        http.disconnect()
    }
}

internal interface StartupNetwork {
    fun probe(endpoint: URL, timeoutMillis: Int): StartupProbe
    fun vpn(): VisibleVpn
    fun canRequestConnect(): Boolean
    fun requestConnect(): Boolean
    fun elapsedMillis(): Long
    fun pause(millis: Long)
}

internal class StartupDispatch {
    private val attempts = LinkedHashMap<String, Long>()

    @Synchronized
    fun request(origin: String, network: StartupNetwork, active: () -> Boolean): VpnRequest {
        if (!active()) return VpnRequest.Cancelled
        val now = network.elapsedMillis()
        val prior = attempts[origin]
        if (prior != null && now - prior in 0 until 12_000L) return VpnRequest.AlreadyRequested
        if (!network.canRequestConnect()) return VpnRequest.Unavailable
        when (network.vpn()) {
            VisibleVpn.Present -> return VpnRequest.ExistingVpn
            VisibleVpn.Unknown -> return VpnRequest.Unknown
            VisibleVpn.Absent -> Unit
        }
        if (!active()) return VpnRequest.Cancelled
        if (!network.requestConnect()) return VpnRequest.Unavailable
        attempts.entries.removeAll { now - it.value !in 0 until 12_000L }
        attempts[origin] = now
        return VpnRequest.Sent
    }
}

/** Blocking. Run in the Activity's startup executor, with its lifetime check as [stillActive]. */
class StartupConnection internal constructor(
    private val network: StartupNetwork,
    private val dispatch: StartupDispatch,
) {
    constructor(context: Context) : this(AndroidStartupNetwork(context.applicationContext), processDispatch)

    companion object {
        private val processDispatch = StartupDispatch()
        private val validHost = Regex("[a-z0-9](?:[a-z0-9-]*[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]*[a-z0-9])?)*\\.ts\\.net")
        private const val PROBE_MS = 2_200
        private const val POLL_MS = 500L
        private const val CONNECT_WAIT_MS = 12_000L
        private const val EXISTING_VPN_WAIT_MS = 2_400L

        fun supports(address: String): Boolean = target(address) != null

        private fun target(address: String): URL? {
            return try {
                val origin = URI(address.trim())
                val host = origin.host?.lowercase(Locale.ROOT) ?: return null
                if (!origin.scheme.equals("https", ignoreCase = true) || !validHost.matches(host) ||
                    origin.userInfo != null || origin.rawQuery != null || origin.rawFragment != null ||
                    (origin.port != -1 && origin.port !in 1..65535) ||
                    origin.rawPath.orEmpty().contains('%') || origin.path != origin.normalize().path) return null
                require(host.length <= 253 && host.split('.').all { it.length <= 63 })
                val port = if (origin.port == 443) -1 else origin.port
                val path = origin.path.orEmpty().trimEnd('/') + "/api/v1/health"
                URI("https", null, host, port, path, null, null).toURL()
            } catch (_: IllegalArgumentException) {
                null
            } catch (_: java.net.URISyntaxException) {
                null
            } catch (_: java.net.MalformedURLException) {
                null
            }
        }
    }

    fun connect(address: String, stillActive: () -> Boolean = { true }): StartupResult {
        fun active() = !Thread.currentThread().isInterrupted && stillActive()
        if (!active()) return StartupResult.Cancelled
        val endpoint = target(address) ?: return StartupResult.NotApplicable
        try {
            val response = network.probe(endpoint, PROBE_MS)
            if (!active()) return StartupResult.Cancelled
            response.finalResult()?.let { return it }

            val existing = when (network.vpn()) {
                VisibleVpn.Present -> true
                VisibleVpn.Unknown -> return StartupResult.VpnStateUnknown
                VisibleVpn.Absent -> false
            }
            val request = if (existing) VpnRequest.ExistingVpn else
                dispatch.request(endpoint.protocol + "://" + endpoint.authority, network, ::active)
            return when (request) {
                VpnRequest.ExistingVpn ->
                    poll(endpoint, EXISTING_VPN_WAIT_MS, StartupResult.ExistingVpn, ::active)
                VpnRequest.Sent, VpnRequest.AlreadyRequested ->
                    poll(endpoint, CONNECT_WAIT_MS, StartupResult.ConnectRequestedButUnreachable, ::active)
                VpnRequest.Unknown -> StartupResult.VpnStateUnknown
                VpnRequest.Unavailable -> StartupResult.ReceiverUnavailable
                VpnRequest.Cancelled -> StartupResult.Cancelled
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return StartupResult.Cancelled
        }
    }

    private fun poll(endpoint: URL, waitBudget: Long, timeoutResult: StartupResult, active: () -> Boolean): StartupResult {
        val start = network.elapsedMillis()
        repeat((waitBudget / POLL_MS).toInt()) {
            if (!active()) return StartupResult.Cancelled
            var remaining = waitBudget - (network.elapsedMillis() - start)
            if (remaining <= 0) return timeoutResult
            network.pause(minOf(POLL_MS, remaining))
            if (!active()) return StartupResult.Cancelled
            remaining = waitBudget - (network.elapsedMillis() - start)
            if (remaining <= 0) return timeoutResult
            val response = network.probe(endpoint, minOf(PROBE_MS.toLong(), remaining).toInt())
            if (!active()) return StartupResult.Cancelled
            response.finalResult()?.let { return it }
        }
        return timeoutResult
    }

    private fun StartupProbe.finalResult(): StartupResult? = when (this) {
        StartupProbe.Reachable -> StartupResult.Reachable
        StartupProbe.TlsFailure -> StartupResult.TlsFailure
        StartupProbe.EndpointRejected -> StartupResult.EndpointRejected
        StartupProbe.Offline -> null
    }
}

private class AndroidStartupNetwork(private val context: Context) : StartupNetwork {
    companion object {
        // A platform DNS lookup can outlive socket timeouts. Cap the caller's wait and discard its result.
        private val probes = ThreadPoolExecutor(0, 2, 15, TimeUnit.SECONDS, SynchronousQueue()) { work ->
            Thread(work, "LectureRadar-startup-probe").apply { isDaemon = true }
        }
    }

    private fun connectIntent() = Intent("com.tailscale.ipn.CONNECT_VPN")
        .setClassName("com.tailscale.ipn", "com.tailscale.ipn.IPNReceiver")
        .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES or Intent.FLAG_RECEIVER_FOREGROUND)

    override fun canRequestConnect(): Boolean {
        val intent = connectIntent()
        val component = requireNotNull(intent.component)
        return try {
            @Suppress("DEPRECATION")
            val info = context.packageManager.getReceiverInfo(component, 0)
            val permission = info.permission
            info.packageName == component.packageName && info.name == component.className &&
                info.enabled && info.applicationInfo.enabled && info.exported &&
                (permission.isNullOrEmpty() || context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED)
        } catch (_: PackageManager.NameNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    override fun requestConnect(): Boolean = try {
        context.sendBroadcast(connectIntent())
        true
    } catch (_: SecurityException) {
        false
    }

    @Suppress("DEPRECATION")
    override fun vpn(): VisibleVpn {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return VisibleVpn.Unknown
        return try {
            val default = manager.activeNetwork
            val visible = manager.allNetworks.toSet()
            val relevant = if (default == null) visible else visible + default
            var uncertain = default == null || default !in visible
            for (item in relevant) {
                val caps = manager.getNetworkCapabilities(item)
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) return VisibleVpn.Present
                if (caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) != true) uncertain = true
            }
            if (uncertain) VisibleVpn.Unknown else VisibleVpn.Absent
        } catch (_: SecurityException) {
            VisibleVpn.Unknown
        }
    }

    override fun probe(endpoint: URL, timeoutMillis: Int): StartupProbe =
        startupProbeWithin(probes, timeoutMillis) { startupProbe(endpoint, timeoutMillis) }

    override fun elapsedMillis(): Long = SystemClock.elapsedRealtime()
    override fun pause(millis: Long) = Thread.sleep(millis)
}

internal fun startupProbeWithin(executor: ExecutorService, timeoutMillis: Int, runProbe: () -> StartupProbe): StartupProbe {
    val future = try {
        executor.submit<StartupProbe>(runProbe)
    } catch (_: RejectedExecutionException) {
        // A previous DNS lookup can still occupy a worker. Keep polling within the original budget.
        return StartupProbe.Offline
    }
    return try {
        future.get(timeoutMillis.toLong(), TimeUnit.MILLISECONDS)
    } catch (_: TimeoutException) {
        StartupProbe.Offline
    } catch (_: ExecutionException) {
        StartupProbe.EndpointRejected
    } finally {
        if (!future.isDone) future.cancel(true)
    }
}
