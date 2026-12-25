package com.omacom.omawrite.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class PageSearchIncrementalTest {

    private fun snap(
        path: String,
        title: String,
        content: String,
        updatedAtMs: Long = 0L,
    ): PageSnapshot = PageSnapshot(
        path = path,
        title = title,
        collection = path.substringBefore('/'),
        content = content,
        updatedAtMs = updatedAtMs,
    )

    @Test
    fun updateIndexedFromEmptyEqualsFullIndex() {
        val pages = listOf(
            snap("Inbox/A.md", "Alpha", "# Alpha\n#ideas unicorn"),
            snap("Inbox/B.md", "Beta", "# Beta\nplain"),
        )
        assertEquals(PageSearch.index(pages), PageSearch.updateIndexed(emptyList(), pages))
    }

    @Test
    fun updateIndexedReusesUnchangedEntriesAndMatchesFullIndex() {
        val a = snap("Inbox/A.md", "Alpha", "# Alpha\n#ideas unicorn")
        val b = snap("Inbox/B.md", "Beta", "# Beta\nlink target")
        val original = PageSearch.index(listOf(a, b))

        val same = PageSearch.updateIndexed(original, listOf(a, b))
        assertEquals(original, same)
        assertSame(original[0], same[0])
        assertSame(original[1], same[1])

        val bEdited = b.copy(content = "# Beta\nedited body", updatedAtMs = 5L)
        val c = snap("Ideas/C.md", "Gamma", "# Gamma\nnew page")
        val fresh = listOf(a, bEdited, c)
        val incremental = PageSearch.updateIndexed(original, fresh)
        val full = PageSearch.index(fresh)

        assertSame(original[0], incremental[0])
        assertEquals(full, incremental)
        assertEquals(
            PageSearch.search(full, "edited"),
            PageSearch.search(incremental, "edited"),
        )
        assertEquals(1, PageSearch.search(incremental, "unicorn").size)
        assertEquals(0, PageSearch.search(incremental, "link").size)

        // Removal is reflected identically to a full index.
        val withoutB = listOf(a, c)
        assertEquals(
            PageSearch.index(withoutB),
            PageSearch.updateIndexed(incremental, withoutB),
        )
    }
}
