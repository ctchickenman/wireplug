package org.metalmind.wireplug.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UnraidPlanTest {
    private val allowed = listOf("192.168.1.0/24")
    private val server = "192.168.1.50"

    private fun container(
        name: String,
        mode: String,
        ports: List<ContainerPort>,
        ips: List<String> = emptyList(),
        state: String = "RUNNING",
    ) = UnraidContainer(
        name = name,
        state = state,
        image = "test/$name",
        ports = ports,
        lanIpPorts = ports.mapNotNull { it.publicPort?.let { p -> "$server:$p" } },
        networkMode = mode,
        containerIps = ips,
    )

    // --- target selection ---

    @Test
    fun bridgeUsesThePublishedPort() {
        val c = container("plex", "bridge", listOf(ContainerPort(32400, 32410, "TCP")), ips = listOf("172.17.0.5"))
        val r = UnraidPlan.targetFor(c, 32400, server)
        assertNotNull(r.target)
        assertEquals("192.168.1.50", r.target!!.ip)
        assertEquals(32410, r.target!!.port)
        assertEquals("published port", r.target!!.how)
    }

    @Test
    fun macvlanUsesItsOwnLanAddress() {
        val c = container("jellyfin", "br0", listOf(ContainerPort(8096, null, "TCP")), ips = listOf("192.168.1.77"))
        val r = UnraidPlan.targetFor(c, 8096, server)
        assertEquals("192.168.1.77", r.target!!.ip)
        assertEquals(8096, r.target!!.port)
        assertEquals("container address", r.target!!.how)
    }

    @Test
    fun hostModeTargetsTheServer() {
        val c = container("portainer", "host", listOf(ContainerPort(9443, null, "TCP")))
        val r = UnraidPlan.targetFor(c, 9443, server)
        assertEquals(server, r.target!!.ip)
        assertEquals(9443, r.target!!.port)
    }

    @Test
    fun bridgeWithoutPublishedPortIsBlocked() {
        val c = container("internal", "bridge", listOf(ContainerPort(9000, null, "TCP")), ips = listOf("172.17.0.9"))
        val r = UnraidPlan.targetFor(c, 9000, server)
        assertFalse(r.ok)
        assertTrue(r.reason, r.reason.contains("reachable on the server"))
    }

    @Test
    fun stoppedContainerIsBlocked() {
        val c = container("stopped", "bridge", listOf(ContainerPort(80, 8080, "TCP")), state = "EXITED")
        val r = UnraidPlan.targetFor(c, 80, server)
        assertFalse(r.ok)
        assertTrue(r.reason, r.reason.contains("exited"))
    }

    @Test
    fun udpPortsAreNotOffered() {
        val c = container("dns", "bridge", listOf(ContainerPort(53, 5353, "UDP")))
        assertTrue(UnraidPlan.optionsFor(c, server).isEmpty())
    }

    @Test
    fun publishedPortWinsEvenWhenTheBridgeAddressLooksInScope() {
        // Guards the shipped bug: allowedIPs of 0.0.0.0/0 made the Docker bridge
        // address look reachable, so forwards went to an unrouted 172.17.x
        // address instead of the port the host published on its own address.
        val c = container("odd", "bridge", listOf(ContainerPort(8080, 18080, "TCP")), ips = listOf("172.17.0.4"))
        val r = UnraidPlan.targetFor(c, 8080, server)
        assertEquals("192.168.1.50", r.target!!.ip)
        assertEquals(18080, r.target!!.port)
        assertEquals("published port", r.target!!.how)
    }

    @Test
    fun bridgeAddressOffTheServerSubnetIsNotForwardable() {
        val c = container("odd", "bridge", listOf(ContainerPort(8080, null, "TCP")), ips = listOf("172.17.0.4"))
        val r = UnraidPlan.targetFor(c, 8080, "10.20.30.40")
        assertFalse(r.ok)
        assertTrue(r.reason, r.reason.contains("172.17.0.4"))
    }

    // --- local port allocation ---

    @Test
    fun allocationPrefersThenScans() {
        assertEquals(8080, UnraidPlan.allocateLocalPort(8080, emptySet()))
        assertEquals(1024, UnraidPlan.allocateLocalPort(8080, setOf(8080)))
        assertEquals(1024, UnraidPlan.allocateLocalPort(80, setOf()))   // below 1024 is not usable
        assertEquals(1025, UnraidPlan.allocateLocalPort(80, setOf(1024)))
    }

    // --- planning ---

    private fun plan(
        containers: List<UnraidContainer>,
        selections: List<ContainerSelection>,
        existing: List<Forward> = emptyList(),
        proxyEnabled: Boolean = false,
    ) = UnraidPlan.planForwards(containers, selections, existing, server, 8888, proxyEnabled)

    @Test
    fun selectionCreatesAForward() {
        val c = container("plex", "bridge", listOf(ContainerPort(32400, 32400, "TCP")), ips = listOf("172.17.0.5"))
        val r = plan(listOf(c), listOf(ContainerSelection("plex", 32400)))
        assertEquals(1, r.forwards.size)
        val f = r.forwards[0]
        assertEquals("plex", f.name)
        assertEquals(32400, f.localPort)
        assertEquals("192.168.1.50:32400", f.remoteAddr)
        assertEquals(ForwardSource("plex", 32400), f.source)
        assertTrue(f.enabled)
    }

    @Test
    fun handMadeForwardsAreNeverTouched() {
        val hand = Forward(id = "h1", name = "Printer", localPort = 9100, remoteIp = "192.168.1.9", remotePort = 9100)
        val c = container("plex", "bridge", listOf(ContainerPort(9100, 9100, "TCP")), ips = listOf("172.17.0.5"))
        val r = plan(listOf(c), listOf(ContainerSelection("plex", 9100)), existing = listOf(hand))
        assertEquals(hand, r.forwards.first { it.id == "h1" })
        // The new row must not take the printer's port.
        assertEquals(1024, r.forwards.first { it.source != null }.localPort)
    }

    @Test
    fun reSyncReusesIdAndLocalPort() {
        val c = container("plex", "bridge", listOf(ContainerPort(32400, 32400, "TCP")), ips = listOf("172.17.0.5"))
        val first = plan(listOf(c), listOf(ContainerSelection("plex", 32400)))
        val moved = first.forwards[0].copy(localPort = 5555)
        val again = plan(listOf(c), listOf(ContainerSelection("plex", 32400)), existing = listOf(moved))
        assertEquals(1, again.forwards.size)
        assertEquals(moved.id, again.forwards[0].id)
        assertEquals(5555, again.forwards[0].localPort)
    }

    @Test
    fun vanishedContainerIsDisabledNotDeleted() {
        val existing = Forward(
            id = "u1", name = "gone", localPort = 7000, remoteIp = server, remotePort = 7000,
            source = ForwardSource("gone", 7000),
        )
        val r = plan(emptyList(), emptyList(), existing = listOf(existing))
        assertEquals(1, r.forwards.size)
        assertFalse(r.forwards[0].enabled)
        assertTrue(r.forwards[0].note, r.forwards[0].note.isNotBlank())
        assertEquals("u1", r.forwards[0].id)
    }

    @Test
    fun stoppedContainerDisablesItsRow() {
        val existing = Forward(
            id = "u1", name = "app", localPort = 8000, remoteIp = server, remotePort = 8000,
            source = ForwardSource("app", 80),
        )
        val c = container("app", "bridge", listOf(ContainerPort(80, 8000, "TCP")), state = "EXITED")
        val r = plan(listOf(c), listOf(ContainerSelection("app", 80)), existing = listOf(existing))
        assertFalse(r.forwards[0].enabled)
        assertTrue(r.notes.isNotEmpty())
    }

    @Test
    fun proxyPortIsAvoided() {
        val c = container("app", "bridge", listOf(ContainerPort(8888, 8888, "TCP")), ips = listOf("172.17.0.5"))
        val r = plan(listOf(c), listOf(ContainerSelection("app", 8888)), proxyEnabled = true)
        assertEquals(1024, r.forwards[0].localPort)
    }

    @Test
    fun twoPortsOnOneContainerGetDistinctNames() {
        val c = container(
            "svc", "bridge",
            listOf(ContainerPort(8080, 8080, "TCP"), ContainerPort(9090, 9090, "TCP")),
            ips = listOf("172.17.0.5"),
        )
        val r = plan(listOf(c), listOf(ContainerSelection("svc", 8080), ContainerSelection("svc", 9090)))
        assertEquals(listOf("svc 8080", "svc 9090"), r.forwards.map { it.name })
    }

    @Test
    fun unresolvableSelectionIsReportedNotSilentlyDropped() {
        val r = plan(emptyList(), listOf(ContainerSelection("missing", 80)))
        assertTrue(r.forwards.isEmpty())
        assertTrue(r.notes.any { it.contains("missing") })
    }

    // --- address helpers ---

    @Test
    fun subnetMatchSeparatesLanFromDockerBridge() {
        assertTrue(sameSubnet("192.168.1.77", "192.168.1.50"))
        assertFalse(sameSubnet("172.17.0.4", "192.168.1.50"))
        assertFalse(sameSubnet("10.8.0.2", "192.168.1.50"))
        assertFalse(sameSubnet("not-an-ip", "192.168.1.50"))
    }

    @Test
    fun allowedIpsParsing() {
        assertEquals(listOf("192.168.1.0/24", "10.8.0.0/24"), parseAllowedIps("192.168.1.0/24, 10.8.0.0/24"))
        assertEquals(emptyList<String>(), parseAllowedIps(""))
    }

    @Test
    fun forwardJsonRoundTripsSourceAndNote() {
        val f = Forward(
            id = "x", name = "a", localPort = 1, remoteIp = "10.0.0.1", remotePort = 2,
            enabled = false, source = ForwardSource("c", 3), note = "container stopped",
        )
        val back = Forward.fromJson(f.toJson())
        assertEquals(f, back)
    }

    @Test
    fun oldForwardJsonWithoutSourceStillLoads() {
        val o = org.json.JSONObject("""{"id":"a","name":"n","localPort":5,"remoteIp":"1.2.3.4","remotePort":6}""")
        val f = Forward.fromJson(o)
        assertNull(f.source)
        assertEquals("", f.note)
    }
}
