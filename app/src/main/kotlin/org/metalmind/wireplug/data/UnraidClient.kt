package org.metalmind.wireplug.data

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.security.MessageDigest
import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/** Everything that can go wrong talking to the server, in plain words (S6). */
open class UnraidException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * The server presented a certificate that has not been confirmed yet. The
 * fingerprint is shown to the user, who decides whether to trust it.
 */
class CertUnpinned(val fingerprint: String) :
    UnraidException("Unverified certificate $fingerprint")

/**
 * Reads the Docker list over Unraid's GraphQL API.
 *
 * The endpoint is the webGUI's own `/graphql`, which nginx serves over both
 * plain HTTP and HTTPS on the box's LAN address. Requests go out over the
 * Java network stack, so they reach the server only while the phone is on the
 * home network; the WireGuard tunnel is userspace inside the Go engine and
 * this stack cannot see it.
 */
class UnraidClient(
    private val baseUrl: String,
    private val apiKey: String,
    private val pinnedCert: String,
) {
    /**
     * Returns the container list. Throws [UnraidException], or [CertUnpinned]
     * when an HTTPS server has not been pinned yet.
     */
    fun fetchContainers(): List<UnraidContainer> {
        val body = post(QUERY)
        val root = try {
            JSONObject(body)
        } catch (e: Exception) {
            throw UnraidException("The server did not answer with JSON")
        }
        root.optJSONArray("errors")?.let { errs ->
            if (errs.length() > 0) {
                val first = errs.optJSONObject(0)?.optString("message").orEmpty()
                throw UnraidException(
                    if (first.contains("permission", true) || first.contains("forbidden", true))
                        "The API key may not read Docker. Create it with --roles VIEWER."
                    else first.ifBlank { "The query was rejected" },
                )
            }
        }
        val docker = root.optJSONObject("data")?.optJSONObject("docker")
            ?: throw UnraidException("No Docker data: is the Unraid API enabled?")
        val containers = docker.optJSONArray("containers") ?: JSONArray()
        return (0 until containers.length()).map { parseContainer(containers.getJSONObject(it)) }
    }

    /** A cheap call that proves the address, the key and the certificate are good. */
    fun probe(): Int = fetchContainers().size

    private fun post(query: String): String {
        val url = URL(baseUrl.trim().trimEnd('/') + "/graphql")
        val conn = url.openConnection() as HttpURLConnection
        conn.connectTimeout = 5_000
        conn.readTimeout = 20_000
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
        conn.setRequestProperty("Accept", "application/json")
        conn.setRequestProperty("x-api-key", apiKey)
        if (conn is HttpsURLConnection) applyPinning(conn)
        val payload = JSONObject().put("query", query).toString()
        try {
            conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            val status = conn.responseCode
            val stream = if (status in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader().use { it?.readText() } ?: ""
            return when {
                status in 200..299 -> text
                status == 401 || status == 403 ->
                    throw UnraidException("The server rejected the API key ($status). It needs the VIEWER role.")
                status == 404 ->
                    throw UnraidException("No API at $baseUrl/graphql ($status). Is this an Unraid 7.2 server?")
                else -> throw UnraidException("The server returned HTTP $status: ${text.take(160)}")
            }
        } catch (e: UnraidException) {
            throw e
        } catch (e: java.net.SocketTimeoutException) {
            throw UnraidException("No answer from ${url.host} within ${conn.readTimeout / 1000} s")
        } catch (e: javax.net.ssl.SSLException) {
            throw e.toUnraid(url.host)
        } catch (e: Exception) {
            throw UnraidException("Cannot reach ${url.host}: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Trusts exactly one certificate: the leaf the user confirmed. Unraid's
     * webGUI uses a self-signed certificate whose subject rarely matches the
     * address it is reached by, so hostname matching is replaced by pinning
     * the leaf's fingerprint, which identifies the key rather than a name.
     *
     * An unpinned certificate is rejected rather than accepted-then-asked, so
     * the API key is never sent to a server the user has not approved. The
     * fingerprint is captured on the way out so the UI can show it.
     */
    private fun applyPinning(conn: HttpsURLConnection) {
        observedFingerprint = null
        val tm = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) {
                val leaf = chain?.firstOrNull()
                    ?: throw java.security.cert.CertificateException("The server sent no certificate")
                val fp = fingerprintOf(leaf)
                observedFingerprint = fp
                when {
                    pinnedCert.isBlank() ->
                        throw java.security.cert.CertificateException("certificate not pinned yet")
                    fp.equals(pinnedCert, ignoreCase = true) -> {}
                    else -> throw java.security.cert.CertificateException(
                        "certificate changed: expected ${pinnedCert.take(23)}…, got ${fp.take(23)}…",
                    )
                }
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val ctx = SSLContext.getInstance("TLS").apply { init(null, arrayOf<TrustManager>(tm), null) }
        conn.setSSLSocketFactory(ctx.socketFactory)
        conn.hostnameVerifier = HostnameVerifier { _, _ -> true }
    }

    /** The leaf seen during the last handshake, when one was rejected for pinning. */
    private var observedFingerprint: String? = null

    private fun Throwable.toUnraid(host: String): UnraidException {
        observedFingerprint?.let { if (pinnedCert.isBlank()) return CertUnpinned(it) }
        if (this is UnraidException) return this
        return UnraidException("TLS with $host failed: ${message ?: javaClass.simpleName}", this)
    }

    companion object {
        /**
         * The live schema is `docker { containers }`. The example in
         * docs.unraid.net uses `dockerContainers`, which was removed in
         * unraid-api v3.0.0 and fails on any current server.
         */
        private const val QUERY = """
            query WirePlugContainers {
              docker {
                containers {
                  names
                  state
                  image
                  lanIpPorts
                  ports { privatePort publicPort type }
                  hostConfig { networkMode }
                  networkSettings
                }
              }
            }
        """

        /** SHA-256 of the leaf certificate, lower-case hex. */
        fun fingerprintOf(cert: X509Certificate): String =
            MessageDigest.getInstance("SHA-256").digest(cert.encoded)
                .joinToString("") { "%02x".format(it) }

        fun parseContainer(o: JSONObject): UnraidContainer {
            // Docker keeps a leading slash on names; the API passes it through.
            val name = (o.optJSONArray("names")?.optString(0) ?: "").trim().trimStart('/')
            val ports = o.optJSONArray("ports") ?: JSONArray()
            val ips = mutableListOf<String>()
            (o.optJSONObject("networkSettings") ?: JSONObject())
                .optJSONObject("Networks")?.let { nets ->
                    for (k in nets.keys()) {
                        val ip = nets.optJSONObject(k)?.optString("IPAddress").orEmpty()
                        if (ip.isNotBlank()) ips.add(ip)
                    }
                }
            return UnraidContainer(
                name = name.ifBlank { o.optString("id").take(12) },
                state = o.optString("state"),
                image = o.optString("image"),
                ports = (0 until ports.length()).map {
                    val p = ports.getJSONObject(it)
                    ContainerPort(
                        privatePort = p.optInt("privatePort"),
                        publicPort = if (p.isNull("publicPort")) null else p.optInt("publicPort"),
                        type = p.optString("type", "TCP"),
                    )
                },
                lanIpPorts = (o.optJSONArray("lanIpPorts") ?: JSONArray()).let { a ->
                    (0 until a.length()).map { a.getString(it) }
                },
                networkMode = o.optJSONObject("hostConfig")?.optString("networkMode").orEmpty(),
                containerIps = ips,
            )
        }

        /**
         * The server's own LAN address, taken from the `lanIpPorts` strings it
         * computed for itself. Falls back to resolving the configured host.
         */
        fun serverIp(containers: List<UnraidContainer>, baseUrl: String): String {
            for (c in containers) {
                for (e in c.lanIpPorts) {
                    val ip = e.substringBeforeLast(':')
                    if (isIpV4(ip)) return ip
                }
            }
            val host = baseUrl.trim().removePrefix("https://").removePrefix("http://")
                .substringBefore('/').substringBefore(':')
            if (isIpV4(host)) return host
            return runCatching {
                InetAddress.getByName(host).hostAddress.orEmpty()
            }.getOrDefault("")
        }
    }
}
