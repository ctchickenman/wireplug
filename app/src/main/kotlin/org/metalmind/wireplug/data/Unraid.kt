package org.metalmind.wireplug.data

import org.json.JSONArray
import org.json.JSONObject

/**
 * One chosen app port on the Unraid server. Keyed by container name, not by
 * the API's `id`: that id is a PrefixedID built from the flash GUID and the
 * host name, so it changes when the box is renamed or a container is
 * recreated by a template update. Names survive both and are what the user
 * recognises.
 */
data class ContainerSelection(val container: String, val port: Int) {
    val key: String get() = "$container:$port"

    fun toJson(): JSONObject = JSONObject().apply {
        put("container", container)
        put("port", port)
    }

    companion object {
        fun fromJson(o: JSONObject) = ContainerSelection(o.optString("container"), o.optInt("port"))
    }
}

/** Marks a forward as generated from Unraid, so a re-sync can find it again. */
data class ForwardSource(val container: String, val port: Int) {
    val key: String get() = "$container:$port"

    fun toJson(): JSONObject = JSONObject().apply {
        put("container", container)
        put("port", port)
    }

    companion object {
        fun fromJson(o: JSONObject?) =
            if (o == null || o.optString("container").isBlank()) null
            else ForwardSource(o.getString("container"), o.optInt("port"))
    }
}

data class UnraidSettings(
    /** Scheme, host and optional port, as the user typed it: https://192.168.1.5 */
    val baseUrl: String = "",
    /** Held in the Keystore blob, never in the plain JSON and never logged (S1, S6). */
    val apiKey: String = "",
    /** Leaf certificate SHA-256, lower-case hex, colon-free. Empty for plain HTTP. */
    val pinnedCert: String = "",
    val selections: List<ContainerSelection> = emptyList(),
    val lastSync: Long = 0,
) {
    val isConfigured: Boolean get() = baseUrl.isNotBlank() && apiKey.isNotBlank()
    val usesTls: Boolean get() = baseUrl.startsWith("https://")
    val needsCertPin: Boolean get() = usesTls && pinnedCert.isBlank()

    /** Everything but the key, for plain storage. */
    fun toJson(): JSONObject = JSONObject().apply {
        put("baseUrl", baseUrl)
        put("pinnedCert", pinnedCert)
        put("lastSync", lastSync)
        put("selections", JSONArray().apply { selections.forEach { put(it.toJson()) } })
    }

    companion object {
        fun fromJson(o: JSONObject?, apiKey: String): UnraidSettings {
            if (o == null) return UnraidSettings(apiKey = apiKey)
            val a = o.optJSONArray("selections")
            return UnraidSettings(
                baseUrl = o.optString("baseUrl"),
                apiKey = apiKey,
                pinnedCert = o.optString("pinnedCert"),
                lastSync = o.optLong("lastSync"),
                selections = (0 until (a?.length() ?: 0)).map { ContainerSelection.fromJson(a!!.getJSONObject(it)) },
            )
        }
    }
}

/** One entry of `docker.containers`. Only the fields WirePlug needs. */
data class UnraidContainer(
    val name: String,
    /** RUNNING, PAUSED or EXITED. The API folds restarting, created and dead into EXITED. */
    val state: String,
    val image: String,
    val ports: List<ContainerPort>,
    /** Host-side "ip:port" strings the server computes for its own published ports. */
    val lanIpPorts: List<String>,
    /** bridge, host, br0, a macvlan network name, ... */
    val networkMode: String,
    /** Addresses from networkSettings.Networks.*.IPAddress; empty for host and bridge modes. */
    val containerIps: List<String>,
) {
    val running: Boolean get() = state == "RUNNING"
}

data class ContainerPort(val privatePort: Int, val publicPort: Int?, val type: String) {
    val tcp: Boolean get() = type.equals("TCP", ignoreCase = true)
}

// --- address helpers ---

/** True when [ip] is an IPv4 literal. */
fun isIpV4(ip: String): Boolean {
    val p = ip.split('.')
    return p.size == 4 && p.all { it.isNotEmpty() && it.length <= 3 && it.all(Char::isDigit) && it.toInt() <= 255 }
}

private fun ipToLong(ip: String): Long? {
    val p = ip.split('.')
    if (p.size != 4 || !p.all { it.isNotEmpty() && it.length <= 3 && it.all(Char::isDigit) }) return null
    var v = 0L
    for (s in p) {
        val n = s.toInt()
        if (n > 255) return null
        v = (v shl 8) or n.toLong()
    }
    return v
}

/**
 * True when [ip] falls inside one of [cidrs], each "a.b.c.d/len" or a bare
 * address. Used to decide whether a container's own address is reachable the
 * same way the tunnel reaches the LAN (F9, F15).
 */
fun ipInCidrs(ip: String, cidrs: List<String>): Boolean {
    val v = ipToLong(ip) ?: return false
    for (entry in cidrs) {
        val t = entry.trim()
        if (t.isEmpty()) continue
        val slash = t.indexOf('/')
        if (slash < 0) {
            if (ipToLong(t) == v) return true
            continue
        }
        val base = ipToLong(t.substring(0, slash)) ?: continue
        val bits = t.substring(slash + 1).toIntOrNull() ?: continue
        if (bits !in 0..32) continue
        val mask = if (bits == 0) 0L else (0xFFFFFFFFL shl (32 - bits)) and 0xFFFFFFFFL
        if ((base and mask) == (v and mask)) return true
    }
    return false
}

/** Splits the tunnel's allowedIPs setting into entries. */
fun parseAllowedIps(s: String): List<String> = s.split(',').map { it.trim() }.filter { it.isNotEmpty() }
