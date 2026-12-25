package com.omacom.omawrite.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate

class TlsPinTest {
    // Throwaway self-signed fixture generated for this unit test only.
    private val fixtureCertPem = """
        -----BEGIN CERTIFICATE-----
        MIIDGTCCAgGgAwIBAgIUcDp3e8cnE+y6sNKvqK0D9V1zc74wDQYJKoZIhvcNAQEL
        BQAwHDEaMBgGA1UEAwwRbm90ZXNtZXgtdGxzLXRlc3QwHhcNMjYxMjI1MTgwMDMw
        WhcNMzYxMjIyMTgwMDMwWjAcMRowGAYDVQQDDBFub3Rlc21leC10bHMtdGVzdDCC
        ASIwDQYJKoZIhvcNAQEBBQADggEPADCCAQoCggEBANWcywb/e4daA2p/ibn3Z+Zp
        aGL+z3qmnUfOeSgiOxq+jAP8eP0yHdVoqTsiRoFy8jpvhTO/CO+kmHs/ZxB3la8P
        WfkyPDbSr8tzrfDQpjoHzm015CMrzKOeYMfKxR+FlRbKViocAbh69d5Il4tkBQDs
        qtVLQYynXjboEHRWsoKRRDZTYELSQ9R8XGuTmmM24VYV2XeG2YDN6GLJFlNjEhNA
        F+UxksG7+ZO4sDBI69e6QBhzjjYiZ9jCrNEDe2XonUgDI4yl4PCdsgYjMobUDKNv
        cQI86w27toSefxfnXEydzAwn0wChN+k/8VhrLs0av0BOgIMxo9rRsatQqu96YwMC
        AwEAAaNTMFEwHQYDVR0OBBYEFLMtuP9dlAATCKaldfZgyET5KQkRMB8GA1UdIwQY
        MBaAFLMtuP9dlAATCKaldfZgyET5KQkRMA8GA1UdEwEB/wQFMAMBAf8wDQYJKoZI
        hvcNAQELBQADggEBAKDu98t+81Z7b2JX132dgj5Ht3U2VjbjneltXD3qAYO0aflY
        fVnli2XXfMRJ4SDTpbH1ZW2VzVlLpzKW/OZKvfpKPIKwwLuQUuW9BKyouiz8jBH+
        QoxoLSGqNNgwp3G58Qa/3K5HTb3qVA8yNhDgzXKs6nnqJbNJ3DLZFZS2jmjkiy99
        YMwZ2YWIYB/nzASlDwdPUbjso9+RVbnxVfts+xD1mbLJXSrODIAKgnkX4A0X0Bsl
        tGNyTHoJ8CXyIhU+hghGTnm6NwyUrjI1CfZS0VbzpxbkRLPfBpsW4MDUYjxxtkKU
        X1cxpmWq0SDPaMrOfoErcALJu74YHu+G1LFAFz8=
        -----END CERTIFICATE-----
    """.trimIndent()

    private val fixtureFingerprint = "29b01d7a7d750cb6c991c3c8c1f8e4e4a936d1d6b95034eb231e1f0eb09b7efd"

    private fun fixtureCert(): X509Certificate =
        CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(fixtureCertPem.toByteArray())) as X509Certificate

    @Test
    fun normalizeAcceptsColonUpperAndPrefixForms() {
        val colon = fixtureFingerprint.uppercase().replace(/(..)(?!$)/.toRegex(), "$1:")
        assertEquals(fixtureFingerprint, TlsPin.normalize(colon))
        assertEquals(fixtureFingerprint, TlsPin.normalize("sha256:$fixtureFingerprint"))
        assertEquals(fixtureFingerprint, TlsPin.normalize("  $fixtureFingerprint  "))
    }

    @Test
    fun isValidRequiresSixtyFourHexChars() {
        assertTrue(TlsPin.isValid(fixtureFingerprint))
        assertTrue(TlsPin.isValid(fixtureFingerprint.uppercase()))
        assertFalse(TlsPin.isValid(""))
        assertFalse(TlsPin.isValid(fixtureFingerprint.dropLast(1)))
        assertFalse(TlsPin.isValid(fixtureFingerprint + "0"))
        assertFalse(TlsPin.isValid("z".repeat(64)))
    }

    @Test
    fun fingerprintMatchesTheCertificateDerSha256() {
        val cert = fixtureCert()
        assertEquals(fixtureFingerprint, TlsPin.fingerprintOf(cert))
        assertTrue(TlsPin.matches(fixtureFingerprint, fixtureFingerprint))
        assertTrue(TlsPin.matches(fixtureFingerprint.uppercase(), fixtureFingerprint))
        assertFalse(TlsPin.matches(fixtureFingerprint, "0".repeat(64)))
        assertFalse(TlsPin.matches(fixtureFingerprint, ""))
    }

    @Test
    fun trustManagerAcceptsOnlyThePinnedCertificate() {
        val cert = fixtureCert()
        val pinned = TlsPin.trustManager(fixtureFingerprint)
        // Correct pin: no exception.
        pinned.checkServerTrusted(arrayOf(cert), "RSA")
        assertEquals(0, pinned.acceptedIssuers.size)

        val wrong = TlsPin.trustManager("0".repeat(64))
        var threw = false
        try {
            wrong.checkServerTrusted(arrayOf(cert), "RSA")
        } catch (e: CertificateException) {
            threw = true
        }
        assertTrue("wrong pin must be rejected", threw)

        var emptyThrew = false
        try {
            pinned.checkServerTrusted(emptyArray(), "RSA")
        } catch (e: CertificateException) {
            emptyThrew = true
        }
        assertTrue("empty chain must be rejected", emptyThrew)
    }

    @Test
    fun fingerprintFromJsonReadsFromPayloadAndResponse() {
        val payload = JSONObject().put("v", 2).put("certFingerprint", fixtureFingerprint.uppercase())
        assertEquals(fixtureFingerprint, TlsPin.fingerprintFromJson(payload))
        val legacy = JSONObject().put("fp", "$fixtureFingerprint")
        assertEquals(fixtureFingerprint, TlsPin.fingerprintFromJson(legacy))
        assertEquals("", TlsPin.fingerprintFromJson(JSONObject().put("v", 1)))
    }

    @Test
    fun urlClassification() {
        assertTrue(TlsPin.isHttps("https://192.168.1.16:47821"))
        assertFalse(TlsPin.isHttps("http://192.168.1.16:47821"))
        assertTrue(TlsPin.isLoopbackUrl("http://127.0.0.1:11434/v1"))
        assertTrue(TlsPin.isLoopbackUrl("http://localhost:1234"))
        assertFalse(TlsPin.isLoopbackUrl("http://192.168.1.16:47821"))
        assertFalse(TlsPin.isLoopbackUrl("http://100.92.221.0:47821"))
    }
}
