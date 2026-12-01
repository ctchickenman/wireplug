package org.metalmind.wireplug.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Parsing against the shape the API really returns: names keep Docker's
 * leading slash, unpublished ports come back with publicPort absent, and
 * networkSettings is an untyped JSON object.
 */
class UnraidClientTest {
    private val plex = JSONObject(
        """
        {
          "names": ["/plex"],
          "state": "RUNNING",
          "image": "linuxserver/plex",
          "lanIpPorts": ["192.168.1.50:32400", "192.168.1.50:1900"],
          "ports": [
            { "privatePort": 32400, "publicPort": 32400, "type": "TCP" },
            { "privatePort": 1900,  "publicPort": 1900,  "type": "UDP" },
            { "privatePort": 5353,  "type": "UDP" }
          ],
          "hostConfig": { "networkMode": "bridge" },
          "networkSettings": { "Networks": { "bridge": { "IPAddress": "172.17.0.4" } } }
        }
        """.trimIndent(),
    )

    private val jellyfin = JSONObject(
        """
        {
          "names": ["/jellyfin"],
          "state": "EXITED",
          "image": "jellyfin/jellyfin",
          "lanIpPorts": [],
          "ports": [ { "privatePort": 8096, "type": "TCP" } ],
          "hostConfig": { "networkMode": "br0" },
          "networkSettings": { "Networks": { "br0": { "IPAddress": "192.168.1.77" } } }
        }
        """.trimIndent(),
    )

    @Test
    fun nameLosesTheLeadingSlash() {
        assertEquals("plex", UnraidClient.parseContainer(plex).name)
    }

    @Test
    fun portsKeepTypeAndMissingPublicPort() {
        val c = UnraidClient.parseContainer(plex)
        assertEquals(3, c.ports.size)
        assertEquals(32400, c.ports[0].publicPort)
        assertTrue(c.ports[0].tcp)
        assertNull(c.ports[2].publicPort)
        assertEquals(false, c.ports[1].tcp)
    }

    @Test
    fun containerIpComesFromNetworkSettings() {
        assertEquals(listOf("172.17.0.4"), UnraidClient.parseContainer(plex).containerIps)
        assertEquals("br0", UnraidClient.parseContainer(jellyfin).networkMode)
        assertEquals(listOf("192.168.1.77"), UnraidClient.parseContainer(jellyfin).containerIps)
    }

    @Test
    fun absentNetworkSettingsIsTolerated() {
        val c = UnraidClient.parseContainer(JSONObject("""{"names":["/x"],"state":"RUNNING"}"""))
        assertEquals("x", c.name)
        assertTrue(c.containerIps.isEmpty())
        assertTrue(c.ports.isEmpty())
    }

    @Test
    fun serverIpPrefersLanIpPorts() {
        val list = listOf(UnraidClient.parseContainer(plex))
        assertEquals("192.168.1.50", UnraidClient.serverIp(list, "https://unraid.lan"))
    }

    @Test
    fun serverIpFallsBackToTheConfiguredHost() {
        assertEquals("192.168.1.50", UnraidClient.serverIp(emptyList(), "http://192.168.1.50:80"))
    }
}
