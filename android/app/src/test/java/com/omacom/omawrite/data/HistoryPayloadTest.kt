package com.omacom.omawrite.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryPayloadTest {
    private val shaA = "a".repeat(64)
    private val shaB = "b".repeat(64)
    private val shaC = "0123456789abcdef".repeat(4)
    private val idA = "1734000000000-$shaA"
    private val idB = "1734100000000-$shaB"
    private val idC = "999-$shaC"

    private fun versionsBody(vararg entries: String): String =
        """{"path":"Ideas/hist.md","versions":[${entries.joinToString(",")}]}"""

    private fun entry(id: String, sha: String, updatedAtMs: Long, sizeBytes: Long): String =
        """{"id":"$id","updatedAtMs":$updatedAtMs,"sha256":"$sha","sizeBytes":$sizeBytes}"""

    // 1. Happy path: exact fields, server order preserved verbatim (no re-sort).
    @Test
    fun parseVersionsHappyPathPreservesSentOrder() {
        // Older first on the wire: a sorting client would flip these.
        val body = versionsBody(
            entry(idA, shaA, 1734000000000L, 1234L),
            entry(idB, shaB, 1734100000000L, 5678L),
        )
        val versions = HistoryPayload.parseVersions(body)
        assertEquals(
            listOf(
                PageVersion(idA, 1734000000000L, shaA, 1234L),
                PageVersion(idB, 1734100000000L, shaB, 5678L),
            ),
            versions,
        )
    }

    // 2. Empty / missing / junk.
    @Test
    fun parseVersionsEmptyMissingAndJunk() {
        assertEquals(emptyList<PageVersion>(), HistoryPayload.parseVersions("""{"versions":[]}"""))
        assertEquals(emptyList<PageVersion>(), HistoryPayload.parseVersions("""{"path":"x.md"}"""))
        assertNull(HistoryPayload.parseVersions("not json"))
        assertNull(HistoryPayload.parseVersions(""))
    }

    // 3. Malformed entries skipped, valid kept; missing numeric fields default to 0.
    @Test
    fun parseVersionsSkipsMalformedEntriesKeepsValidWithDefaults() {
        val uppercaseId = "1734000000000-${"A".repeat(64)}"
        val shortId = "1734000000000-${"a".repeat(63)}"
        val noDashId = "1734000000000$shaA"
        val body = versionsBody(
            entry(uppercaseId, shaA.uppercase(), 1L, 1L),
            entry(shortId, shaA.dropLast(1), 2L, 2L),
            entry(noDashId, shaA, 3L, 3L),
            entry("../$idA", shaA, 4L, 4L),
            entry(idB, "", 5L, 5L),
            """{"id":"$idA","sha256":"$shaA"}""",
            entry(idC, shaC, 999L, 42L),
        )
        assertEquals(
            listOf(
                PageVersion(idA, 0L, shaA, 0L),
                PageVersion(idC, 999L, shaC, 42L),
            ),
            HistoryPayload.parseVersions(body),
        )
    }

    @Test
    fun parseVersionsSkipsNonObjectEntries() {
        val body = versionsBody("\"junk\"", "42", entry(idA, shaA, 7L, 8L))
        assertEquals(listOf(PageVersion(idA, 7L, shaA, 8L)), HistoryPayload.parseVersions(body))
    }

    // 4. restoreRequestBody round-trips exact keys/values, incl. blank baseSha256.
    @Test
    fun restoreRequestBodyExactKeysAndValues() {
        val obj = JSONObject(HistoryPayload.restoreRequestBody("Ideas/hist.md", idA, shaB))
        assertEquals("Ideas/hist.md", obj.getString("path"))
        assertEquals(idA, obj.getString("versionId"))
        assertEquals(shaB, obj.getString("baseSha256"))
        assertEquals(3, obj.length())
    }

    @Test
    fun restoreRequestBodyBlankBaseShaRoundTrips() {
        val obj = JSONObject(HistoryPayload.restoreRequestBody("Ideas/hist.md", idA, ""))
        assertEquals("", obj.getString("baseSha256"))
        assertEquals(3, obj.length())
    }

    // 5. VERSION_ID accept/reject.
    @Test
    fun versionIdAcceptsLowercaseHexAndRejectsOthers() {
        assertTrue(HistoryPayload.VERSION_ID.matches(idC))
        assertTrue(HistoryPayload.VERSION_ID.matches("999-${"0".repeat(64)}"))
        listOf(
            "999-${"A".repeat(64)}",
            "999-${"a".repeat(63)}",
            "999${"a".repeat(64)}",
            "../999-${"a".repeat(64)}",
            "999-${"a".repeat(64)}.md",
            "",
        ).forEach { bad -> assertTrue("should reject: $bad", !HistoryPayload.VERSION_ID.matches(bad)) }
    }

    // 6. mapList outcome mapping (no exception escapes).
    @Test
    fun mapList200Ok() {
        val body = versionsBody(entry(idA, shaA, 11L, 22L))
        assertEquals(
            HistoryOutcome.Ok(listOf(PageVersion(idA, 11L, shaA, 22L))),
            HistoryPayload.mapList(200, body),
        )
    }

    @Test
    fun mapListErrorCodes() {
        assertEquals(
            HistoryOutcome.Error("Invalid page path"),
            HistoryPayload.mapList(400, """{"error":"Invalid page path"}"""),
        )
        assertEquals(HistoryOutcome.Unauthorized, HistoryPayload.mapList(401, """{"error":"Unauthorized"}"""))
        assertEquals(HistoryOutcome.NotFound, HistoryPayload.mapList(404, """{"error":"Version not found"}"""))
        assertEquals(HistoryOutcome.Http(500), HistoryPayload.mapList(500, "boom"))
        assertEquals(HistoryOutcome.Http(413), HistoryPayload.mapList(413, ""))
        assertEquals(HistoryOutcome.Offline, HistoryPayload.mapList(0, "network down"))
    }

    @Test
    fun mapList400FallsBackAnd200JunkIsError() {
        assertEquals(
            HistoryOutcome.Error("Invalid page path"),
            HistoryPayload.mapList(400, """{}"""),
        )
        assertEquals(
            HistoryOutcome.Error("Bad server response from desktop."),
            HistoryPayload.mapList(200, "not json"),
        )
        assertEquals(
            HistoryOutcome.Error("Bad server response from desktop."),
            HistoryPayload.mapList(200, ""),
        )
    }

    // 7. mapRestore outcome mapping.
    @Test
    fun mapRestore200FromBody() {
        val body = """{"path":"Ideas/hist.md","sha256":"$shaA","updatedAtMs":1734,"conflict":false}"""
        assertEquals(
            HistoryOutcome.Ok(RestoredPage(shaA, 1734L, fetched = false)),
            HistoryPayload.mapRestore(200, body, idA),
        )
    }

    @Test
    fun mapRestore200JunkBodyFallsBackToVersionSuffix() {
        assertEquals(
            HistoryOutcome.Ok(RestoredPage(shaA, 0L, fetched = false)),
            HistoryPayload.mapRestore(200, "not json", idA),
        )
        assertEquals(
            HistoryOutcome.Ok(RestoredPage(shaA, 0L, fetched = false)),
            HistoryPayload.mapRestore(200, """{}""", idA),
        )
        // parseRestoreOk itself never throws and always yields fetched=false.
        assertEquals(
            RestoredPage(shaB, 5L, fetched = false),
            HistoryPayload.parseRestoreOk("""{"sha256":"$shaB","updatedAtMs":5}""", idA),
        )
        assertEquals(
            RestoredPage(shaA, 0L, fetched = false),
            HistoryPayload.parseRestoreOk("", idA),
        )
    }

    @Test
    fun mapRestore409ConflictPinsShaAndMsAndCarriesNoContent() {
        val body = """{"conflict":true,"path":"Ideas/hist.md","serverContent":"SECRET SERVER TEXT","serverSha256":"$shaB","serverUpdatedAtMs":4242}"""
        val outcome = HistoryPayload.mapRestore(409, body, idA)
        assertEquals(HistoryOutcome.Conflict(shaB, 4242L), outcome)
        // By construction Conflict has only these two fields; pin that surface.
        val fieldNames = HistoryOutcome.Conflict::class.java.declaredFields
            .map { it.name }
            .filter { it == "serverSha256" || it == "serverUpdatedAtMs" || it == "serverContent" }
        assertEquals(listOf("serverSha256", "serverUpdatedAtMs"), fieldNames.sorted())
    }

    @Test
    fun mapRestoreErrorCodes() {
        assertEquals(HistoryOutcome.NotFound, HistoryPayload.mapRestore(404, """{"error":"Version not found"}""", idA))
        assertEquals(HistoryOutcome.Unauthorized, HistoryPayload.mapRestore(401, "", idA))
        assertEquals(
            HistoryOutcome.Error("Invalid page path"),
            HistoryPayload.mapRestore(400, """{"error":"Invalid page path"}""", idA),
        )
        assertEquals(HistoryOutcome.Error("Invalid page path"), HistoryPayload.mapRestore(400, "junk", idA))
        assertEquals(HistoryOutcome.Offline, HistoryPayload.mapRestore(0, "network down", idA))
        assertEquals(HistoryOutcome.Http(500), HistoryPayload.mapRestore(500, "boom", idA))
        assertEquals(HistoryOutcome.Http(413), HistoryPayload.mapRestore(413, """{"error":"Request body too large"}""", idA))
    }

    @Test
    fun parseConflictDefaults() {
        assertEquals(shaB to 9L, HistoryPayload.parseConflict("""{"serverSha256":"$shaB","serverUpdatedAtMs":9}"""))
        assertEquals("" to 0L, HistoryPayload.parseConflict("""{}"""))
        assertEquals("" to 0L, HistoryPayload.parseConflict("not json"))
        assertEquals("" to 0L, HistoryPayload.parseConflict(""))
    }

    // 8. errorField.
    @Test
    fun errorFieldPresentMissingMalformed() {
        assertEquals("Version not found", HistoryPayload.errorField("""{"error":"Version not found"}"""))
        assertEquals("", HistoryPayload.errorField("""{}"""))
        assertEquals("", HistoryPayload.errorField("not json"))
        assertEquals("", HistoryPayload.errorField(""))
    }
}
