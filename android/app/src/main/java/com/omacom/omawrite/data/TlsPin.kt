package com.omacom.omawrite.data

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Certificate pinning for the notesmex desktop sync daemon.
 *
 * The daemon serves HTTPS with a self-signed certificate whose SHA-256
 * fingerprint travels inside the pairing QR payload (and is echoed by
 * GET /api/cert-fingerprint for the manual short-code probe). Every HTTPS
 * connection to the daemon is validated by comparing the leaf certificate's
 * SHA-256 against that pin; the platform trust store is deliberately not used
 * (a self-signed LAN certificate can never be trusted by Android otherwise).
 */
object TlsPin {
    const val HEADER_NAME = "x-notesmax-cert-fingerprint"
    const val PIN_HEADER = HEADER_NAME

    private val HEX_64 = Regex("^[0-9a-f]{64}$")

    /** Lowercase hex SHA-256, accepting optional `sha256:` prefix, colons or spaces. */
    fun normalize(raw: String): String =
        raw.trim().lowercase().removePrefix("sha256:").replace(":", "").replace(" ", "")

    fun isValid(raw: String): Boolean = HEX_64.matches(normalize(raw))

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    fun fingerprintOf(cert: X509Certificate): String = sha256Hex(cert.encoded)

    fun matches(presentedFingerprint: String, pinnedFingerprint: String): Boolean {
        val pinned = normalize(pinnedFingerprint)
        return pinned.isNotEmpty() && normalize(presentedFingerprint) == pinned
    }

    /** The fingerprint carried by a pairing QR payload or pair/status response. */
    fun fingerprintFromJson(obj: JSONObject): String =
        normalize(obj.optString("certFingerprint").ifBlank { obj.optString("fp") })

    fun isLoopbackUrl(urlStr: String): Boolean {
        val host = runCatching { URI(urlStr).host ?: "" }.getOrDefault("").lowercase()
        return host == "127.0.0.1" || host == "localhost" || host == "::1" || host == "[::1]"
    }

    fun isHttps(urlStr: String): Boolean = urlStr.startsWith("https://", ignoreCase = true)

    fun trustManager(pinnedFingerprint: String): X509TrustManager {
        val pinned = normalize(pinnedFingerprint)
        require(isValid(pinned)) { "Invalid desktop certificate pin." }
        return object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                throw CertificateException("Client certificates are not used by notesmex sync.")
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                val leaf = chain?.firstOrNull()
                    ?: throw CertificateException("Desktop did not present a certificate.")
                val presented = fingerprintOf(leaf)
                if (!matches(presented, pinned)) {
                    throw CertificateException("Desktop certificate does not match the pinned fingerprint.")
                }
                leaf.checkValidity()
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
    }

    fun socketFactory(pinnedFingerprint: String): SSLSocketFactory {
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, arrayOf<TrustManager>(trustManager(pinnedFingerprint)), SecureRandom())
        return ctx.socketFactory
    }

    /**
     * Identity is established by the certificate pin, not by the hostname: the
     * same desktop is reached by LAN IP, Tailscale IP and localhost, none of
     * which are in the self-signed certificate's SAN list reliably.
     */
    fun hostnameVerifier(): HostnameVerifier = HostnameVerifier { _, _ -> true }

    fun configure(conn: HttpsURLConnection, pinnedFingerprint: String) {
        val pin = normalize(pinnedFingerprint)
        require(isValid(pin)) { "Missing desktop certificate pin — re-pair with desktop." }
        conn.sslSocketFactory = socketFactory(pin)
        conn.hostnameVerifier = hostnameVerifier()
    }

    /**
     * Applies the transport policy to an already-created connection.
     * Returns null when the connection is safe to use, otherwise a user-facing
     * error message; plaintext is only allowed to loopback (local AI servers).
     */
    fun prepare(conn: HttpURLConnection, urlStr: String, pinnedFingerprint: String): String? {
        if (!isHttps(urlStr)) {
            return if (isLoopbackUrl(urlStr)) null
            else "Refusing unencrypted connection to a non-loopback address — re-pair with desktop."
        }
        val pin = normalize(pinnedFingerprint)
        if (!isValid(pin)) return "Missing desktop certificate pin — re-pair with desktop."
        val https = conn as? HttpsURLConnection ?: return "Not an HTTPS connection."
        configure(https, pin)
        return null
    }

    /**
     * First-contact pin discovery for the manual short-code flow: read the
     * server's leaf certificate fingerprint over an unauthenticated TLS
     * handshake and confirm GET /api/cert-fingerprint reports the same value.
     * The QR flow does not use this; it takes the pin out-of-band from the QR.
     */
    fun probeFingerprint(baseUrl: String, timeoutMs: Int = 4000): String? {
        val base = baseUrl.trimEnd('/')
        if (!isHttps(base)) return null
        val trustAll = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        return runCatching {
            val ctx = SSLContext.getInstance("TLS")
            ctx.init(null, arrayOf<TrustManager>(trustAll), SecureRandom())
            val conn = (URI("$base/api/cert-fingerprint").toURL().openConnection() as HttpsURLConnection).apply {
                sslSocketFactory = ctx.socketFactory
                hostnameVerifier = hostnameVerifier()
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                requestMethod = "GET"
                setRequestProperty("Accept", "application/json")
            }
            try {
                if (conn.responseCode != 200) return@runCatching null
                val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val leafPin = conn.serverCertificates.firstOrNull()?.let {
                    fingerprintOf(it as X509Certificate)
                } ?: return@runCatching null
                val reported = fingerprintFromJson(JSONObject(body))
                if (isValid(leafPin) && matches(leafPin, reported)) leafPin else null
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }
}
