package io.github.auseam.lectureradar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.URL
import java.security.cert.Certificate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLHandshakeException

class StartupConnectionTest {
    private val address = "https://workstation.example.ts.net"

    @Test fun busyDnsWorkersAreARecoverableOfflineProbe() {
        val pool = ThreadPoolExecutor(0, 2, 1, TimeUnit.SECONDS, SynchronousQueue())
        val started = CountDownLatch(2)
        val release = CountDownLatch(1)
        try {
            repeat(2) {
                pool.execute {
                    started.countDown()
                    release.await()
                }
            }
            assertTrue(started.await(2, TimeUnit.SECONDS))
            assertEquals(StartupProbe.Offline, startupProbeWithin(pool, 100) { error("No worker is free") })
        } finally {
            release.countDown()
            pool.shutdown()
        }
    }

    @Test fun onlyTailnetHttpsOriginsAndSafePathsAreProbed() {
        assertTrue(StartupConnection.supports("https://Workstation.Example.TS.NET:443/lecture/"))
        for (invalid in listOf("", "http://workstation.example.ts.net", "https://ts.net", "https://evilts.net",
            "https://workstation.example.ts.net.invalid", "https://user@workstation.example.ts.net",
            "$address/?credential=fixture", "$address/#anchor", "$address/%2e%2e/private", "$address/a/../b")) {
            assertFalse(invalid, StartupConnection.supports(invalid))
        }
        val network = FakeNetwork().apply { probes += StartupProbe.Reachable }
        assertEquals(StartupResult.Reachable, connect(network, "$address:443/lecture/"))
        assertEquals("$address/lecture/api/v1/health", network.endpoints.single())
        assertEquals(0, network.vpnChecks)
        assertEquals(0, network.sends)
    }

    @Test fun probeHasNoAuthorizationOrRedirectsAndAcceptsOnlyHealthCodes() {
        val endpoint = URL("$address/api/v1/health")
        for (status in listOf(200, 401, 403, 201, 302, 404, 500)) {
            val connection = ProbeConnection(endpoint, status)
            assertEquals(if (status in listOf(200, 401, 403)) StartupProbe.Reachable else StartupProbe.EndpointRejected,
                startupProbe(endpoint, 1400) { connection })
            assertEquals("GET", connection.requestMethod)
            assertNull(connection.getRequestProperty("Authorization"))
            assertFalse(connection.instanceFollowRedirects)
            assertFalse(connection.useCaches)
            assertEquals(1400, connection.connectTimeout + connection.readTimeout)
            assertTrue(connection.finished)
        }
        assertEquals(StartupProbe.TlsFailure, startupProbe(endpoint, 1400) {
            ProbeConnection(endpoint, 200, SSLHandshakeException("fixture"))
        })
    }

    @Test fun reachableOrInvalidCertificateNeverWakesTheReceiver() {
        for ((probe, expected) in listOf(StartupProbe.Reachable to StartupResult.Reachable,
            StartupProbe.TlsFailure to StartupResult.TlsFailure,
            StartupProbe.EndpointRejected to StartupResult.EndpointRejected)) {
            val network = FakeNetwork().apply { probes += probe }
            assertEquals(expected, connect(network))
            assertEquals(0, network.vpnChecks)
            assertEquals(0, network.sends)
        }
    }

    @Test fun visibleVpnIsNeverSwitchedAndStillGetsABoundedHealthRetry() {
        val offline = FakeNetwork().apply { vpnStates += VisibleVpn.Present }
        assertEquals(StartupResult.ExistingVpn, connect(offline))
        assertEquals(0, offline.sends)
        assertTrue(offline.time in 1..2_400)

        val recovering = FakeNetwork().apply {
            vpnStates += VisibleVpn.Present
            probes += listOf(StartupProbe.Offline, StartupProbe.Reachable)
        }
        assertEquals(StartupResult.Reachable, connect(recovering))
        assertEquals(0, recovering.sends)
        assertEquals(2, recovering.endpoints.size)
    }

    @Test fun uncertainNetworkAndHiddenOrDeniedReceiverFailClosed() {
        val uncertain = FakeNetwork().apply { vpnStates += VisibleVpn.Unknown }
        assertEquals(StartupResult.VpnStateUnknown, connect(uncertain))
        assertEquals(0, uncertain.sends)
        val restricted = FakeNetwork().apply { receiverVisibleAndEnabled = false }
        assertEquals(StartupResult.ReceiverUnavailable, connect(restricted))
        assertEquals(0, restricted.sends)
        val switchesWhileChecking = FakeNetwork().apply {
            vpnStates += listOf(VisibleVpn.Absent, VisibleVpn.Present)
        }
        assertEquals(StartupResult.ExistingVpn, connect(switchesWhileChecking))
        assertEquals(0, switchesWhileChecking.sends)
    }

    @Test fun oneRequestThenBoundedPollingAndCancellation() {
        val running = FakeNetwork().apply {
            probes += listOf(StartupProbe.Offline, StartupProbe.Offline, StartupProbe.Reachable)
        }
        assertEquals(StartupResult.Reachable, connect(running))
        assertEquals(1, running.sends)
        assertEquals(3, running.endpoints.size)

        val unreachable = FakeNetwork()
        assertEquals(StartupResult.ConnectRequestedButUnreachable, connect(unreachable))
        assertEquals(1, unreachable.sends)
        assertTrue(unreachable.time in 1..12_000)
        assertTrue(unreachable.endpoints.size <= 25)

        var active = true
        val cancelled = FakeNetwork().apply { onReceiverCheck = { active = false } }
        assertEquals(StartupResult.Cancelled, StartupConnection(cancelled, StartupDispatch()).connect(address) { active })
        assertEquals(0, cancelled.sends)
    }

    @Test fun recreatedControllerReprobesButCannotDuplicateBroadcastInSameOrigin() {
        val gate = StartupDispatch()
        val network = FakeNetwork()
        var firstVisible = true
        network.onPause = { firstVisible = false }
        val first = StartupConnection(network, gate).connect("$address/radar") { firstVisible }
        assertEquals(StartupResult.Cancelled, first)
        assertEquals(1, network.sends)

        network.onPause = null
        network.probes += listOf(StartupProbe.Offline, StartupProbe.Reachable)
        val second = StartupConnection(network, gate).connect("$address:443/radar")
        assertEquals(StartupResult.Reachable, second)
        assertEquals(1, network.sends)
        assertEquals(3, network.endpoints.size)
    }

    private fun connect(network: FakeNetwork, url: String = address): StartupResult =
        StartupConnection(network, StartupDispatch()).connect(url)

    private class FakeNetwork : StartupNetwork {
        val probes = mutableListOf<StartupProbe>()
        val vpnStates = mutableListOf<VisibleVpn>()
        val endpoints = mutableListOf<String>()
        var sends = 0
        var vpnChecks = 0
        var time = 0L
        var receiverVisibleAndEnabled = true
        var onReceiverCheck: (() -> Unit)? = null
        var onPause: (() -> Unit)? = null

        override fun probe(endpoint: URL, timeoutMillis: Int): StartupProbe {
            check(timeoutMillis in 1..2200)
            endpoints += endpoint.toString()
            return if (probes.isEmpty()) StartupProbe.Offline else probes.removeAt(0)
        }

        override fun vpn(): VisibleVpn {
            vpnChecks += 1
            return if (vpnStates.isEmpty()) VisibleVpn.Absent else vpnStates.removeAt(0)
        }

        override fun canRequestConnect(): Boolean {
            onReceiverCheck?.invoke()
            return receiverVisibleAndEnabled
        }

        override fun requestConnect(): Boolean {
            sends += 1
            return true
        }

        override fun elapsedMillis(): Long = time
        override fun pause(millis: Long) {
            time += millis
            onPause?.invoke()
        }
    }

    private class ProbeConnection(
        endpoint: URL, private val status: Int, private val failure: IOException? = null,
    ) : HttpsURLConnection(endpoint) {
        var finished = false

        override fun connect() = Unit
        override fun disconnect() {
            finished = true
        }
        override fun usingProxy() = false
        override fun getCipherSuite() = "fixture"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = emptyArray()
        override fun getResponseCode(): Int {
            failure?.let { throw it }
            return status
        }
    }
}
