package com.omacom.omawrite.ui

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * JVM tests for the nested-folder display derivation in OmawriteApp.kt
 * ([folderOfPath] / [folderDepthOf]), whose folder/depth values drive the
 * browsing headers, search rows, and card subtitles. Expectations are
 * traced from those functions' current behaviour; quirks (trailing slash,
 * dot/empty segments, backslash) are pinned and commented rather than
 * "fixed" here (visibility-only extraction, bodies unchanged).
 */
class NestedDisplayTest {

    private fun check(path: String, folder: String, depth: Int) {
        assertEquals(folder, folderOfPath(path))
        assertEquals(depth, folderDepthOf(path))
    }

    @Test
    fun rootAndNested() {
        check("Col/a.md", "", 0)
        check("Col/Sub/a.md", "Sub", 1)
        check("Col/Sub/Deep/a.md", "Sub/Deep", 2)
        check("Col/A/B/C/a.md", "A/B/C", 3)
    }

    @Test
    fun bareAndEmpty() {
        // Bare filename: drop(1) empties it; the first segment is assumed
        // to be the collection even when absent.
        check("a.md", "", 0)
        check("", "", 0)
        // Last segment is always treated as the file.
        check("Col/Sub", "", 0)
        check("/", "", 0)
    }

    @Test
    fun trailingSlashQuirk() {
        // Quirk: the trailing empty segment becomes the dropped "file", so
        // the real filename leaks into the folder (depth inflated); pinned.
        check("Col/a.md/", "a.md", 1)
        check("Col/Sub/a.md/", "Sub/a.md", 2)
        // dropLast removes the empty segment here, so these stay plain.
        check("Col/", "", 0)
        check("Col/Sub/", "Sub", 1)
    }

    @Test
    fun dotAndEmptySegmentsKeptVerbatim() {
        // No normalization: "." and ".." are kept verbatim (unlike
        // cleanLinkTarget, which drops/resolves them).
        check("Col/./a.md", ".", 1)
        check("Col/Sub/../a.md", "Sub/..", 2)
        // Leading "." is consumed as the fake collection segment.
        check("./a.md", "", 0)
        // Quirk: one empty middle segment joins to "" -> depth also 0.
        check("Col//a.md", "", 0)
        // Folder ends with '/' (renders "Col/Sub/" in header/subtitle).
        check("Col/Sub//a.md", "Sub/", 2)
        // Folder is a lone '/', non-empty so depth = 1 slash + 1.
        check("Col///a.md", "/", 2)
        // Leading slash: "" is dropped as the collection, Col is the folder.
        check("/Col/a.md", "Col", 1)
    }

    @Test
    fun noTrimming() {
        check("Col/ Sub /a.md", " Sub ", 1)
    }

    @Test
    fun backslashIsNotASeparator() {
        // split('/') only: the whole string is one segment, dropped as the
        // assumed collection.
        check("Col\\Sub\\a.md", "", 0)
        // Backslash is preserved in the folder, not a separator (no '/' in
        // the folder, so depth stays 1).
        check("Col/Sub\\Deep/a.md", "Sub\\Deep", 1)
    }
}
