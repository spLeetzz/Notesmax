package com.omacom.omawrite.data

import org.junit.Assert.assertEquals
import org.junit.Test

class PageLinksApplyDiffTest {

    private fun page(path: String, content: String): NotePage {
        val name = path.substringAfterLast('/')
        val collection = if (path.contains('/')) path.substringBefore('/') else ""
        return NotePage(
            path = path,
            collection = collection,
            name = name,
            title = name.removeSuffix(".md"),
            content = content,
            baseContent = "",
            baseSha256 = "",
            updatedAtMs = 0L,
            dirty = false,
            deleted = false,
        )
    }

    private fun assertSameLinks(expected: PageLinks.LinkIndex, actual: PageLinks.LinkIndex, paths: List<String>) {
        for (path in paths) {
            assertEquals(
                PageLinks.backlinkPathsFor(path, expected),
                PageLinks.backlinkPathsFor(path, actual),
            )
            assertEquals(
                PageLinks.outgoingPathsFor(path, expected),
                PageLinks.outgoingPathsFor(path, actual),
            )
        }
    }

    @Test
    fun applyDiffMatchesFullBuildForEditAddAndRemove() {
        val alpha = page("Inbox/Alpha.md", "[[Beta]]")
        val beta = page("Ideas/Beta.md", "plain")
        val built = PageLinks.build(listOf(alpha, beta))
        assertEquals(listOf("Ideas/Beta.md"), PageLinks.outgoingPathsFor(alpha.path, built))

        val edited = alpha.copy(content = "[[Gamma]]")
        val gamma = page("Ideas/Gamma.md", "back [[Alpha]]")
        val afterEditAdd = PageLinks.applyDiff(built, listOf(edited, beta, gamma))
        val fullAfterEditAdd = PageLinks.build(listOf(edited, beta, gamma))
        assertSameLinks(
            fullAfterEditAdd,
            afterEditAdd,
            listOf(edited.path, beta.path, gamma.path),
        )

        val afterRemove = PageLinks.applyDiff(afterEditAdd, listOf(edited, gamma))
        val fullAfterRemove = PageLinks.build(listOf(edited, gamma))
        assertSameLinks(
            fullAfterRemove,
            afterRemove,
            listOf(edited.path, gamma.path, beta.path),
        )
    }

    @Test
    fun applyDiffWithNoChangesReturnsSameIndex() {
        val alpha = page("Inbox/Alpha.md", "[[Beta]]")
        val beta = page("Ideas/Beta.md", "plain")
        val built = PageLinks.build(listOf(alpha, beta))
        val same = PageLinks.applyDiff(built, listOf(alpha, beta))
        assertSameLinks(built, same, listOf(alpha.path, beta.path))
    }
}
