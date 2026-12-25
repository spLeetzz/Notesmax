package com.omacom.omawrite.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * JVM tests for [PageLinks]. Fixtures and expectations port the desktop
 * vectors in `tests/notesmex_tests.cpp` (`vaultSearchTagsBacklinksAndRecent`
 * Alpha/Beta fixture and the `resolveWikilink` path/heading/missing checks)
 * against the semantics of `VaultManager::resolveLinkTarget` /
 * `backlinksFor` / `outgoingLinksFor` / `outgoingLinkTargetsFor`
 * (`src/vaultmanager.cpp:961-1288`), per packet S11 §4.5. Extraction itself
 * is pinned in `MarkdownScanTest`; here it is exercised through the
 * [PageLinks] pipeline.
 *
 * Ordering note: desktop assertions sort path lists or use single-element
 * lists; here list order is snapshot input order (see [PageLinks] KDoc),
 * so expectations below are written in the fixture order given.
 */
class PageLinksTest {

    private fun page(
        path: String,
        content: String,
        updatedAtMs: Long = 0,
    ): NotePage {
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
            updatedAtMs = updatedAtMs,
            dirty = false,
            deleted = false,
        )
    }

    private fun backlinkPaths(index: PageLinks.LinkIndex, path: String): List<String> =
        PageLinks.backlinkPathsFor(path, index)

    private fun outgoingPaths(index: PageLinks.LinkIndex, path: String): List<String> =
        PageLinks.outgoingPathsFor(path, index)

    private fun resolved(link: PageLinks.ResolvedLink) = link.resolvedPath

    /** Desktop Alpha/Beta/Gamma fixture (`notesmex_tests.cpp` vaultSearchTagsBacklinksAndRecent). */
    private fun desktopPages(): List<NotePage> = listOf(
        page(
            "Inbox/Alpha.md",
            "# Alpha\n\n#ideas #project/x\nBody mentions [[Beta]] and unicornword.\n",
        ),
        page(
            "Ideas/Beta.md",
            "# Beta\n\nLinks back [[Alpha]]\nAnother #ideas note\n",
        ),
        page("Inbox/Gamma.md", "# Gamma\n\nplain body\n"),
    )

    // ---- Desktop vectors (backlinks/outgoing + resolveWikilink) ----

    @Test
    fun desktopAlphaBetaBacklinksAndOutgoing() {
        val index = PageLinks.build(desktopPages())
        assertEquals(
            listOf("Ideas/Beta.md"),
            backlinkPaths(index, "Inbox/Alpha.md"),
        )
        assertEquals(
            listOf("Inbox/Alpha.md"),
            outgoingPaths(index, "Ideas/Beta.md"),
        )
        assertEquals(listOf("Ideas/Beta.md"), outgoingPaths(index, "Inbox/Alpha.md"))
        assertEquals(listOf("Inbox/Alpha.md"), backlinkPaths(index, "Ideas/Beta.md"))
        assertEquals(
            listOf(PageLinks.ResolvedLink("Alpha", "Inbox/Alpha.md")),
            PageLinks.outgoingTargetsFor("Ideas/Beta.md", index),
        )
        assertEquals(emptyList<String>(), outgoingPaths(index, "Inbox/Gamma.md"))
        assertEquals(emptyList<String>(), backlinkPaths(index, "Inbox/Gamma.md"))
        assertEquals(
            listOf("Inbox/Alpha.md"),
            PageLinks.backlinksFor("Ideas/Beta.md", index).map { it.path },
        )
    }

    @Test
    fun desktopResolveWikilinkVectors() {
        val index = PageLinks.build(desktopPages())
        val alpha = desktopPages()[0]
        // Path form, heading form, missing (notesmex_tests.cpp resolveWikilink checks).
        assertEquals("Ideas/Beta.md", PageLinks.resolve("Ideas/Beta", alpha, index))
        assertEquals("Ideas/Beta.md", PageLinks.resolve("Beta#Heading", alpha, index))
        assertNull(PageLinks.resolve("Nope", alpha, index))
        // Source-less resolution still reaches the bare-anywhere step.
        assertEquals("Ideas/Beta.md", PageLinks.resolve("Beta", null, index))
    }

    // ---- Resolution precedence ----

    @Test
    fun vaultRelativeBeatsBasenameFirstWins() {
        val alpha = page("Inbox/Alpha.md", "[[Ideas/Beta]] [[Beta]]")
        val pages = listOf(
            page("Inbox/Beta.md", "# Beta\nplain\n"),
            page("Ideas/Beta.md", "# Beta\nplain\n"),
            alpha,
        )
        val index = PageLinks.build(pages)
        // Slashed target hits step 1 (vault-relative), not first-in-list basename.
        assertEquals("Ideas/Beta.md", PageLinks.resolve("Ideas/Beta", alpha, index))
        // Bare target hits step 2/3 (source collection) before step 4.
        assertEquals("Inbox/Beta.md", PageLinks.resolve("Beta", alpha, index))
    }

    @Test
    fun sourceCollectionBeatsBareAnywhereForDuplicateBasenames() {
        val alpha = page("Inbox/Alpha.md", "[[Note]]")
        val betaInIdeas = page("Ideas/Beta.md", "# Beta\nplain\n")
        val pages = listOf(
            page("Ideas/Note.md", "# Note\nplain\n"),
            page("Inbox/Note.md", "# Note\nplain\n"),
            alpha,
            betaInIdeas,
        )
        val index = PageLinks.build(pages)
        // Bare [[Note]] from Inbox picks Inbox/Note although Ideas/Note is first in list.
        assertEquals("Inbox/Note.md", PageLinks.resolve("Note", alpha, index))
        assertEquals(listOf("Inbox/Note.md"), outgoingPaths(index, "Inbox/Alpha.md"))
        assertEquals(listOf("Inbox/Alpha.md"), backlinkPaths(index, "Inbox/Note.md"))
        assertEquals(emptyList<String>(), backlinkPaths(index, "Ideas/Note.md"))
        // From Ideas, the same bare name picks the Ideas page; source-less picks first.
        assertEquals("Ideas/Note.md", PageLinks.resolve("Note", betaInIdeas, index))
        assertEquals("Ideas/Note.md", PageLinks.resolve("Note", null, index))
    }

    @Test
    fun slashedTargetFallsBackToBasenameAnywhereFirstWins() {
        val alpha = page("Inbox/Alpha.md", "[[Sub/Note]] [[Note]]")
        val pages = listOf(
            page("Ideas/Note.md", "# Note\nplain\n"),
            page("Inbox/Note.md", "# Note\nplain\n"),
            alpha,
        )
        val index = PageLinks.build(pages)
        // Desktop quirk: a slashed target skips bare-in-source-collection,
        // then step 4 matches on basename alone, first-in-list.
        assertEquals("Ideas/Note.md", PageLinks.resolve("Sub/Note", alpha, index))
        assertEquals("Inbox/Note.md", PageLinks.resolve("Note", alpha, index))
    }

    @Test
    fun duplicateBasenameFirstInListWinsWithoutSourceCollectionHit() {
        val alpha = page("Inbox/Alpha.md", "[[Note]]")
        val ideasFirst = PageLinks.build(
            listOf(
                page("Ideas/Note.md", "# Note\nplain\n"),
                page("Archive/Note.md", "# Note\nplain\n"),
                alpha,
            ),
        )
        assertEquals("Ideas/Note.md", PageLinks.resolve("Note", alpha, ideasFirst))

        val archiveFirst = PageLinks.build(
            listOf(
                page("Archive/Note.md", "# Note\nplain\n"),
                page("Ideas/Note.md", "# Note\nplain\n"),
                alpha,
            ),
        )
        // First-in-list is snapshot input order (documented divergence from
        // desktop index order; membership is the same).
        assertEquals("Archive/Note.md", PageLinks.resolve("Note", alpha, archiveFirst))
        assertEquals("Archive/Note.md", PageLinks.resolve("Note", null, archiveFirst))
    }

    @Test
    fun mdSuffixOptionalAndCaseInsensitiveEverywhere() {
        val alpha = page("Inbox/Alpha.md", "x")
        val index = PageLinks.build(
            listOf(page("Ideas/Beta.md", "# Beta\nplain\n"), alpha),
        )
        for (target in listOf(
            "Ideas/Beta", "Ideas/Beta.md", "ideas/beta", "IDEAS/BETA.MD",
            "/Ideas/Beta.md", "Beta", "Beta.md", "beta", "BETA",
        )) {
            assertEquals(target, "Ideas/Beta.md", PageLinks.resolve(target, alpha, index))
        }
    }

    @Test
    fun dotSegmentsCollapseIncludingAcrossSourceCollection() {
        val alpha = page("Inbox/Alpha.md", "x")
        val index = PageLinks.build(
            listOf(page("Ideas/My Page.md", "# My Page\nplain\n"), alpha),
        )
        // Step 1 after cleaning.
        assertEquals("Ideas/My Page.md", PageLinks.resolve("./Ideas/My%20Page.md", null, index))
        assertEquals("Ideas/My Page.md", PageLinks.resolve("Ideas/../Ideas/My Page", null, index))
        // Step 2: ../ escapes the source collection (Inbox/../Ideas/...).
        assertEquals("Ideas/My Page.md", PageLinks.resolve("../Ideas/My%20Page", alpha, index))
        // Markdown-link pipeline: percent-decoding happens in resolution.
        assertEquals(
            listOf(PageLinks.ResolvedLink("Ideas/My%20Page.md", "Ideas/My Page.md")),
            PageLinks.extractAndResolve(alpha, "[x](Ideas/My%20Page.md)", index),
        )
    }

    @Test
    fun fileSchemeStrippedThenUniqueSuffixResolved() {
        val alpha = page("Inbox/Alpha.md", "x")
        val index = PageLinks.build(
            listOf(page("Ideas/Beta.md", "# Beta\nplain\n"), alpha),
        )
        assertEquals("Ideas/Beta.md", PageLinks.resolve("file:Ideas/Beta.md", alpha, index))
        // Step 0: Ideas/Beta.md is the unique segment-boundary suffix.
        assertEquals("Ideas/Beta.md", PageLinks.resolve("file:///vault/Ideas/Beta.md", alpha, index))
        // Pipeline: extraction keeps file: destinations (web schemes are dropped there).
        assertEquals(
            listOf(PageLinks.ResolvedLink("file:///vault/Ideas/Beta.md", "Ideas/Beta.md")),
            PageLinks.extractAndResolve(alpha, "[x](file:///vault/Ideas/Beta.md)", index),
        )
    }

    @Test
    fun fileAbsoluteUniqueSuffixDisambiguatesDuplicateBasename() {
        val alpha = page("Inbox/Alpha.md", "x")
        val index = PageLinks.build(
            listOf(
                page("Inbox/Page.md", "# Page\nplain\n"),
                page("Ideas/Page.md", "# Page\nplain\n"),
                page("Inbox/My Page.md", "# My Page\nplain\n"),
                page("Ideas/My Page.md", "# My Page\nplain\n"),
                alpha,
            ),
        )
        // Step 0: exactly one indexed path is a segment-boundary suffix, so
        // the trailing Collection/Name picks Ideas/Page even though
        // Inbox/Page is first in list, in the source collection, and would
        // win both the bare-in-collection and basename steps below.
        assertEquals("Ideas/Page.md", PageLinks.resolve("file:///vault/Ideas/Page.md", alpha, index))
        assertEquals("Ideas/Page.md", PageLinks.resolve("/vault/Ideas/Page.md", alpha, index))
        assertEquals("Ideas/Page.md", PageLinks.resolve("FILE:///VAULT/IDEAS/PAGE.MD", alpha, index))
        assertEquals("Ideas/Page.md", PageLinks.resolve("file:///vault/Ideas/Page", alpha, index))
        assertEquals("Ideas/Page.md", PageLinks.resolve("file:///vault/Ideas/Page.md#Heading", alpha, index))
        // Percent-decoding (cleanLinkTarget) runs before suffix matching.
        assertEquals(
            "Ideas/My Page.md",
            PageLinks.resolve("file:///vault/Ideas/My%20Page.md", alpha, index),
        )
        // Source-less resolution reaches step 0 too.
        assertEquals("Ideas/Page.md", PageLinks.resolve("file:///vault/Ideas/Page.md", null, index))
        // Pipeline: extraction keeps file: destinations, step 0 disambiguates.
        assertEquals(
            listOf(PageLinks.ResolvedLink("file:///vault/Ideas/Page.md", "Ideas/Page.md")),
            PageLinks.extractAndResolve(alpha, "[x](file:///vault/Ideas/Page.md)", index),
        )
        // Segment boundary: xIdeas is not the Ideas collection segment, so
        // no suffix candidate; existing precedence ends at basename first-wins.
        assertEquals("Inbox/Page.md", PageLinks.resolve("file:///vault/xIdeas/Page.md", alpha, index))
        // No suffix candidate at all: fall through to basename precedence.
        assertEquals(
            "Inbox/Page.md",
            PageLinks.resolve("file:///somewhere/else/Col/Page.md", alpha, index),
        )
        // Relative targets never enter step 0: existing precedence unchanged.
        assertEquals("Ideas/Page.md", PageLinks.resolve("Ideas/Page.md", alpha, index))
        assertEquals("Inbox/Page.md", PageLinks.resolve("Page", alpha, index))
    }

    @Test
    fun ambiguousSuffixFallsThroughToExistingPrecedence() {
        val alpha = page("Inbox/Alpha.md", "x")
        // Both indexed paths are segment-boundary suffixes of the target, so
        // step 0 cannot tell whether "vault" is the vault root or a
        // collection segment and falls through. Desktop with a known
        // vaultAbs=/vault would strip it and hit Ideas/Page.md at step 1;
        // here the cleaned literal path hits vault/Ideas/Page.md at step 1.
        val nested = PageLinks.build(
            listOf(
                page("Ideas/Page.md", "# Page\nplain\n"),
                page("vault/Ideas/Page.md", "# Page\nplain\n"),
                alpha,
            ),
        )
        assertEquals(
            "vault/Ideas/Page.md",
            PageLinks.resolve("file:///vault/Ideas/Page.md", alpha, nested),
        )
        assertEquals(
            "vault/Ideas/Page.md",
            PageLinks.resolve("/vault/Ideas/Page.md", alpha, nested),
        )
        assertEquals(
            "vault/Ideas/Page.md",
            PageLinks.resolve("file:///vault/Ideas/Page.md", null, nested),
        )

        // Same ambiguity against a root page: step 0 falls through, steps
        // 1-2 miss on vault/Ideas/Page, and basename first-wins (root listed
        // first) decides — again where desktop strips /vault to Ideas/Page.md.
        val rootFirst = PageLinks.build(
            listOf(
                page("Page.md", "# Page\nplain\n"),
                page("Ideas/Page.md", "# Page\nplain\n"),
                alpha,
            ),
        )
        assertEquals(
            "Page.md",
            PageLinks.resolve("file:///vault/Ideas/Page.md", alpha, rootFirst),
        )
    }

    @Test
    fun anchorsStrippedInResolveAliasesStrippedByExtraction() {
        val alpha = page("Inbox/Alpha.md", "x")
        val index = PageLinks.build(
            listOf(page("Ideas/Beta.md", "# Beta\nplain\n"), alpha),
        )
        assertEquals("Ideas/Beta.md", PageLinks.resolve("Ideas/Beta#Heading", null, index))
        assertEquals("Ideas/Beta.md", PageLinks.resolve("Ideas/Beta?x=1", null, index))
        assertNull(PageLinks.resolve("#Heading", alpha, index))
        assertNull(PageLinks.resolve("   ", alpha, index))
        assertNull(PageLinks.resolve("", alpha, index))

        val links = PageLinks.extractAndResolve(
            alpha,
            "[[Beta#Head|Alias]] [x](Ideas/Beta.md#frag) [y](Ideas/Beta.md?q=1)",
            index,
        )
        assertEquals(
            listOf(
                PageLinks.ResolvedLink("Beta", "Ideas/Beta.md"),
                PageLinks.ResolvedLink("Ideas/Beta.md", "Ideas/Beta.md"),
            ),
            links,
        )
    }

    // ---- Extraction pipeline through PageLinks ----

    @Test
    fun extractionFormsDedupeAndSkipsThroughPipeline() {
        val alpha = page(
            "Inbox/Alpha.md",
            "[[ Beta ]] [x](<Ideas/Beta.md>) [y](Ideas/Beta.md \"Title\") " +
                "[[Missing]] [n](notes.txt) [w](https://example.com/Beta.md)",
        )
        val beta = page("Ideas/Beta.md", "# Beta\nplain\n")
        val index = PageLinks.build(listOf(alpha, beta))
        // Wiki whitespace trimmed; <> unwrapped; title attribute dropped;
        // the two markdown spellings of Ideas/Beta.md extract identically
        // and dedupe; non-.md and web destinations never appear.
        assertEquals(
            listOf(
                PageLinks.ResolvedLink("Beta", "Ideas/Beta.md"),
                PageLinks.ResolvedLink("Ideas/Beta.md", "Ideas/Beta.md"),
                PageLinks.ResolvedLink("Missing", null),
            ),
            PageLinks.outgoingTargetsFor(alpha.path, index),
        )
        // Outgoing collapses both spellings to one distinct resolved page.
        assertEquals(listOf("Ideas/Beta.md"), outgoingPaths(index, alpha.path))
    }

    @Test
    fun fencedLinksMintNothingInlineCodeStillCounts() {
        val alpha = page("Inbox/Alpha.md", "x")
        val index = PageLinks.build(
            listOf(alpha, page("Ideas/Beta.md", "# Beta\nplain\n")),
        )
        assertEquals(
            listOf(PageLinks.ResolvedLink("Beta", "Ideas/Beta.md")),
            PageLinks.extractAndResolve(
                alpha,
                "```\n[[Ghost]] [x](Ghost.md)\n```\nvisible [[Beta]]",
                index,
            ),
        )
        // Desktop parity (MarkdownScan): inline code spans are not stripped.
        assertEquals(
            listOf("Beta"),
            PageLinks.extractAndResolve(alpha, "use `[[Beta]]` here", index)
                .map { it.target },
        )
    }

    @Test
    fun extractAndResolveReadsLiveContentAndForeignSource() {
        val alpha = page("Inbox/Alpha.md", "[[Beta]]")
        val index = PageLinks.build(
            listOf(
                alpha,
                page("Ideas/Beta.md", "# Beta\nplain\n"),
                page("Archive/Gamma.md", "# Gamma\nplain\n"),
            ),
        )
        // Live editor text wins over the snapshot's saved content.
        assertEquals(
            listOf(PageLinks.ResolvedLink("Gamma", "Archive/Gamma.md")),
            PageLinks.extractAndResolve(alpha, "[[Gamma]]", index),
        )
        // A source page not in the index still resolves via its collection.
        val unsaved = page("Inbox/New.md", "")
        assertEquals(
            listOf(PageLinks.ResolvedLink("Beta", "Ideas/Beta.md")),
            PageLinks.extractAndResolve(unsaved, "[[Beta]]", index),
        )
    }

    // ---- Self-links, unresolved, distinctness, ordering ----

    @Test
    fun selfLinkResolvesButIsExcludedFromOutgoingAndBacklinks() {
        val alpha = page("Inbox/Alpha.md", "[[Alpha]] [[Beta]]")
        val beta = page("Ideas/Beta.md", "[[Beta]] self too")
        val index = PageLinks.build(listOf(alpha, beta))

        assertEquals("Inbox/Alpha.md", PageLinks.resolve("Alpha", alpha, index))
        assertEquals(
            listOf(
                PageLinks.ResolvedLink("Alpha", "Inbox/Alpha.md"),
                PageLinks.ResolvedLink("Beta", "Ideas/Beta.md"),
            ),
            PageLinks.outgoingTargetsFor(alpha.path, index),
        )
        assertEquals(listOf("Ideas/Beta.md"), outgoingPaths(index, alpha.path))
        assertEquals(emptyList<String>(), outgoingPaths(index, beta.path))
        assertEquals(emptyList<String>(), backlinkPaths(index, alpha.path))
        assertEquals(listOf("Inbox/Alpha.md"), backlinkPaths(index, beta.path))
    }

    @Test
    fun unresolvedPresentInTargetsAbsentFromOutgoingAndBacklinks() {
        val alpha = page("Inbox/Alpha.md", "[[Nope]] [x](Missing/Nothing.md) [[Beta]]")
        val beta = page("Ideas/Beta.md", "# Beta\nplain\n")
        val index = PageLinks.build(listOf(alpha, beta))

        assertEquals(
            listOf(
                PageLinks.ResolvedLink("Nope", null),
                PageLinks.ResolvedLink("Missing/Nothing.md", null),
                PageLinks.ResolvedLink("Beta", "Ideas/Beta.md"),
            ),
            PageLinks.outgoingTargetsFor(alpha.path, index),
        )
        assertNull(resolved(PageLinks.outgoingTargetsFor(alpha.path, index)[0]))
        assertEquals(listOf("Ideas/Beta.md"), outgoingPaths(index, alpha.path))
        assertEquals(listOf("Inbox/Alpha.md"), backlinkPaths(index, beta.path))
        assertNull(PageLinks.resolve("Nope", alpha, index))
    }

    @Test
    fun outgoingDistinctFirstMentionOrderTargetsKeepMultiplicity() {
        val alpha = page(
            "Inbox/Alpha.md",
            "[x](Ideas/Beta.md) [[Gamma]] [[Beta]] [y](Inbox/Gamma.md)",
        )
        val index = PageLinks.build(
            listOf(
                alpha,
                page("Ideas/Beta.md", "# Beta\nplain\n"),
                page("Inbox/Gamma.md", "# Gamma\nplain\n"),
            ),
        )
        assertEquals(
            listOf("Ideas/Beta.md", "Inbox/Gamma.md", "Ideas/Beta.md", "Inbox/Gamma.md"),
            PageLinks.outgoingTargetsFor(alpha.path, index).map { it.resolvedPath },
        )
        assertEquals(
            listOf("Ideas/Beta.md", "Inbox/Gamma.md"),
            outgoingPaths(index, alpha.path),
        )
        assertEquals(listOf("Inbox/Alpha.md"), backlinkPaths(index, "Inbox/Gamma.md"))
        assertEquals(listOf("Inbox/Alpha.md"), backlinkPaths(index, "Ideas/Beta.md"))
    }

    @Test
    fun backlinksDistinctSourcesInSnapshotOrder() {
        val pages = listOf(
            page("Inbox/Gamma.md", "[[Target]]"),
            page("Ideas/Alpha.md", "[[Target]] [[Target]]"),
            page("Inbox/Target.md", "# Target\nplain\n"),
            page("Archive/Beta.md", "[[Target]]"),
        )
        val index = PageLinks.build(pages)
        assertEquals(
            listOf("Inbox/Gamma.md", "Ideas/Alpha.md", "Archive/Beta.md"),
            backlinkPaths(index, "Inbox/Target.md"),
        )
    }

    @Test
    fun queryPathFormsCanonicaliseBareAndUnknownAreEmpty() {
        val index = PageLinks.build(desktopPages())
        val expected = listOf("Ideas/Beta.md")
        assertEquals(expected, backlinkPaths(index, "Inbox/Alpha.md"))
        assertEquals(expected, backlinkPaths(index, "inbox/alpha"))
        assertEquals(expected, backlinkPaths(index, "INBOX/ALPHA.MD"))
        // Bare names are not resolved for queries (packet: canonical paths only).
        assertEquals(emptyList<String>(), backlinkPaths(index, "Alpha"))
        assertEquals(emptyList<String>(), backlinkPaths(index, ""))
        assertEquals(emptyList<String>(), backlinkPaths(index, "Inbox/Nope.md"))
        assertEquals(emptyList<String>(), outgoingPaths(index, "Inbox/Nope.md"))
        assertEquals(
            emptyList<PageLinks.ResolvedLink>(),
            PageLinks.outgoingTargetsFor("Inbox/Nope.md", index),
        )
        assertEquals(emptyList<String>(), outgoingPaths(index, "Beta"))
    }

    // ---- Index maps ----

    @Test
    fun indexMapsAreFirstWinsInSnapshotOrder() {
        val index = PageLinks.build(
            listOf(
                page("Ideas/Beta.md", "# Beta one\nplain\n"),
                page("ideas/beta.md", "# Beta two\nplain\n"),
            ),
        )
        assertEquals("Ideas/Beta.md", index.byPathLower.getValue("ideas/beta.md").path)
        assertEquals("Ideas/Beta.md", index.byPathNoExtLower.getValue("ideas/beta").path)
        assertEquals("Ideas/Beta.md", index.byNameNoExtLower.getValue("beta").path)
        assertEquals(
            "Ideas/Beta.md",
            index.byCollectionNameLower.getValue("ideas/beta").path,
        )
        assertEquals("Ideas/Beta.md", PageLinks.resolve("Beta", null, index))
    }

    @Test
    fun emptyVaultAndLinklessPage() {
        val empty = PageLinks.build(emptyList())
        assertNull(PageLinks.resolve("Beta", null, empty))
        assertEquals(emptyList<String>(), backlinkPaths(empty, "Inbox/Alpha.md"))
        assertEquals(
            emptyList<PageLinks.ResolvedLink>(),
            PageLinks.outgoingTargetsFor("Inbox/Alpha.md", empty),
        )

        val plain = page("Inbox/Plain.md", "# Plain\nno links here\n")
        val index = PageLinks.build(listOf(plain))
        assertEquals(emptyList<String>(), index.rawTargetsBySource.getValue(plain.path))
        assertEquals(
            emptyList<PageLinks.ResolvedLink>(),
            PageLinks.outgoingTargetsFor(plain.path, index),
        )
        assertEquals(emptyList<String>(), backlinkPaths(index, plain.path))
    }

    // ---- Incremental updates ----

    @Test
    fun updatePageContentChangePatchesBacklinksInSnapshotOrder() {
        val alpha = page("Inbox/Alpha.md", "[[Beta]]")
        val beta = page("Ideas/Beta.md", "# Beta\nplain\n")
        val gamma = page("Archive/Gamma.md", "[[Beta]] [[Delta]]")
        val delta = page("Inbox/Delta.md", "# Delta\nplain\n")
        val index = PageLinks.build(listOf(alpha, beta, gamma, delta))
        assertEquals(
            listOf("Inbox/Alpha.md", "Archive/Gamma.md"),
            backlinkPaths(index, "Ideas/Beta.md"),
        )
        assertEquals(listOf("Archive/Gamma.md"), backlinkPaths(index, "Inbox/Delta.md"))

        val changedAlpha = page(
            "Inbox/Alpha.md",
            "# Alpha\n\nnow [[Delta]] and [[Gamma]]\n",
            updatedAtMs = 999,
        )
        val updated = PageLinks.updatePage(index, changedAlpha)

        // Snapshot replaced in place; order preserved; old index untouched.
        assertEquals(changedAlpha, updated.pages[0])
        assertEquals(
            listOf("Inbox/Alpha.md", "Archive/Gamma.md"),
            backlinkPaths(index, "Ideas/Beta.md"),
        )
        assertEquals(
            listOf("Inbox/Delta.md", "Archive/Gamma.md"),
            outgoingPaths(updated, "Inbox/Alpha.md"),
        )
        assertEquals(listOf("Archive/Gamma.md"), backlinkPaths(updated, "Ideas/Beta.md"))
        // Alpha (position 0) inserted before Gamma (position 2) for Delta.
        assertEquals(
            listOf("Inbox/Alpha.md", "Archive/Gamma.md"),
            backlinkPaths(updated, "Inbox/Delta.md"),
        )
        assertEquals(listOf("Inbox/Alpha.md"), backlinkPaths(updated, "Archive/Gamma.md"))
        // Unchanged pages keep their outgoing links.
        assertEquals(
            listOf("Ideas/Beta.md", "Inbox/Delta.md"),
            outgoingPaths(updated, "Archive/Gamma.md"),
        )
        // Incremental result matches a full rebuild of the new snapshot.
        val rebuilt = PageLinks.build(updated.pages)
        for (path in listOf(alpha.path, beta.path, gamma.path, delta.path)) {
            assertEquals(backlinkPaths(rebuilt, path), backlinkPaths(updated, path))
            assertEquals(outgoingPaths(rebuilt, path), outgoingPaths(updated, path))
        }
    }

    @Test
    fun updatePageContentChangeToSelfLinkOnly() {
        val alpha = page("Inbox/Alpha.md", "[[Beta]]")
        val beta = page("Ideas/Beta.md", "# Beta\nplain\n")
        val index = PageLinks.build(listOf(alpha, beta))

        val updated = PageLinks.updatePage(
            index,
            page("Inbox/Alpha.md", "no links [[Alpha]]"),
        )
        assertEquals(
            listOf(PageLinks.ResolvedLink("Alpha", "Inbox/Alpha.md")),
            PageLinks.outgoingTargetsFor(alpha.path, updated),
        )
        assertEquals(emptyList<String>(), outgoingPaths(updated, alpha.path))
        assertEquals(emptyList<String>(), backlinkPaths(updated, beta.path))
        assertEquals(emptyList<String>(), backlinkPaths(updated, alpha.path))
    }

    @Test
    fun updatePageAddStealsResolutionRemoveRestoresIt() {
        val alpha = page("Inbox/Alpha.md", "[[Note]] [[Ghost]]")
        val index = PageLinks.build(
            listOf(page("Ideas/Note.md", "# Note\nplain\n"), alpha),
        )
        assertEquals(listOf("Ideas/Note.md"), outgoingPaths(index, alpha.path))
        assertEquals(
            listOf(
                PageLinks.ResolvedLink("Note", "Ideas/Note.md"),
                PageLinks.ResolvedLink("Ghost", null),
            ),
            PageLinks.outgoingTargetsFor(alpha.path, index),
        )

        // Structural add: Inbox/Note now wins [[Note]] via source collection,
        // so every source must be re-resolved (cached raws reused).
        val withNote = PageLinks.updatePage(index, page("Inbox/Note.md", "# Note\nplain\n"))
        assertEquals("Inbox/Note.md", withNote.pages.last().path)
        assertEquals(listOf("Inbox/Note.md"), outgoingPaths(withNote, alpha.path))
        assertEquals(listOf("Inbox/Alpha.md"), backlinkPaths(withNote, "Inbox/Note.md"))
        assertEquals(emptyList<String>(), backlinkPaths(withNote, "Ideas/Note.md"))

        val withGhost = PageLinks.updatePage(withNote, page("Archive/Ghost.md", "# Ghost\nplain\n"))
        assertEquals(
            listOf("Inbox/Note.md", "Archive/Ghost.md"),
            outgoingPaths(withGhost, alpha.path),
        )
        assertEquals(listOf("Inbox/Alpha.md"), backlinkPaths(withGhost, "Archive/Ghost.md"))

        val removed = PageLinks.removePage(withGhost, "Inbox/Note.md")
        assertEquals(
            listOf("Ideas/Note.md", "Archive/Ghost.md"),
            outgoingPaths(removed, alpha.path),
        )
        assertEquals(listOf("Inbox/Alpha.md"), backlinkPaths(removed, "Ideas/Note.md"))
        assertEquals(emptyList<String>(), backlinkPaths(removed, "Inbox/Note.md"))

        // Removing an unknown path is a no-op returning the same index.
        assertSame(removed, PageLinks.removePage(removed, "Inbox/Nope.md"))

        val rebuilt = PageLinks.build(removed.pages)
        for (path in listOf(alpha.path, "Ideas/Note.md", "Archive/Ghost.md")) {
            assertEquals(backlinkPaths(rebuilt, path), backlinkPaths(removed, path))
            assertEquals(outgoingPaths(rebuilt, path), outgoingPaths(removed, path))
        }
    }

    @Test
    fun updatePageCollectionChangeIsStructural() {
        val alpha = page("Inbox/Alpha.md", "[[Note]]")
        val index = PageLinks.build(
            listOf(
                page("Ideas/Note.md", "# Note\nplain\n"),
                page("Inbox/Note.md", "# Note\nplain\n"),
                alpha,
            ),
        )
        assertEquals(listOf("Inbox/Note.md"), outgoingPaths(index, alpha.path))

        // Same path, different collection field: resolution follows the
        // new collection, so this goes through the structural path.
        val moved = alpha.copy(collection = "Ideas")
        val updated = PageLinks.updatePage(index, moved)
        assertEquals("Ideas", updated.pages[2].collection)
        assertEquals(listOf("Ideas/Note.md"), outgoingPaths(updated, alpha.path))
        assertEquals(listOf("Inbox/Alpha.md"), backlinkPaths(updated, "Ideas/Note.md"))
    }
}
