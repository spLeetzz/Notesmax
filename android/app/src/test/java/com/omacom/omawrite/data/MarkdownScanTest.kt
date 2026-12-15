package com.omacom.omawrite.data

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * JVM tests for [MarkdownScan], calquing desktop `vaultmanager.cpp`
 * (`stripFencedCodeBlocks` :87-111, `extractTags` :120-147,
 * `extractLinkTargets` :154-200, `cleanLinkTarget` :205-224,
 * `titleFromText` :65-78). `extractTags`/`extractLinkTargets` take
 * fence-stripped text, as at desktop call sites.
 */
class MarkdownScanTest {

    // ---- stripFencedCodeBlocks ----

    @Test
    fun stripFencesNoFenceIsIdentity() {
        assertEquals("plain\n\ntext\n", MarkdownScan.stripFencedCodeBlocks("plain\n\ntext\n"))
        assertEquals("", MarkdownScan.stripFencedCodeBlocks(""))
    }

    @Test
    fun stripFencesBacktickBlockRemovedIncludingFenceLines() {
        val text = "before\n```kotlin\ncode #notatag\n```\nafter"
        assertEquals("before\nafter", MarkdownScan.stripFencedCodeBlocks(text))
    }

    @Test
    fun stripFencesTildeBlockRemoved() {
        val text = "before\n~~~\ncode\n~~~\nafter"
        assertEquals("before\nafter", MarkdownScan.stripFencedCodeBlocks(text))
    }

    @Test
    fun stripFencesShorterRunDoesNotCloseLongerOpening() {
        // Opening run is 4 backticks; the inner 3-backtick line is content.
        val text = "a\n````\n```\nstill code\n````\nb"
        assertEquals("a\nb", MarkdownScan.stripFencedCodeBlocks(text))
    }

    @Test
    fun stripFencesLongerRunClosesShorterOpening() {
        val text = "a\n```\ncode\n````\nb"
        assertEquals("a\nb", MarkdownScan.stripFencedCodeBlocks(text))
    }

    @Test
    fun stripFencesDifferentMarkerDoesNotClose() {
        val text = "a\n```\n~~~\ncode\n```\nb"
        assertEquals("a\nb", MarkdownScan.stripFencedCodeBlocks(text))
    }

    @Test
    fun stripFencesIndentedFencesCount() {
        val text = "a\n  ```\ncode\n   ```\nb"
        assertEquals("a\nb", MarkdownScan.stripFencedCodeBlocks(text))
    }

    @Test
    fun stripFencesUnclosedDropsRest() {
        assertEquals("a", MarkdownScan.stripFencedCodeBlocks("a\n```\ncode\nmore"))
    }

    @Test
    fun stripFencesInlineAndShortRunsAreNotFences() {
        val text = "a `code` b\n``not a fence``\nc"
        assertEquals(text, MarkdownScan.stripFencedCodeBlocks(text))
    }

    // ---- extractTags ----

    @Test
    fun extractTagsHeadingMintsNothingButTrailingTagCounts() {
        // "## Heading": first '#' is followed by '#', second '#' does not
        // follow whitespace. The trailing #heading-tag counts.
        val text = "## Heading #heading-tag\n\nbody #ideas #project/x done"
        assertEquals(
            listOf("heading-tag", "ideas", "project/x"),
            MarkdownScan.extractTags(text),
        )
    }

    @Test
    fun extractTagsUrlFragmentAndMidWordHashMintNothing() {
        assertEquals(
            listOf("real"),
            MarkdownScan.extractTags("see page.md#section and word#nope but #real here"),
        )
    }

    @Test
    fun extractTagsAtTextStartAndAfterNewlineAndTab() {
        assertEquals(
            listOf("first", "second", "third"),
            MarkdownScan.extractTags("#first line\n#second\t#third"),
        )
    }

    @Test
    fun extractTagsTrailingDashAndSlashTrimmed() {
        assertEquals(
            listOf("a", "b", "c-d/e", "d"),
            MarkdownScan.extractTags("#a- #b/ #c-d/e- #d//"),
        )
    }

    @Test
    fun extractTagsDedupedCaseInsensitivelyFirstCasingKept() {
        assertEquals(
            listOf("Ideas", "Other"),
            MarkdownScan.extractTags("#Ideas #ideas #IDEAS #Other #other"),
        )
    }

    @Test
    fun extractTagsStartCharsLetterDigitUnderscore() {
        assertEquals(
            listOf("_private", "9lives", "a1_b-c/d"),
            MarkdownScan.extractTags("#_private #9lives #a1_b-c/d"),
        )
        // '-' and '/' cannot start a tag.
        assertEquals(emptyList<String>(), MarkdownScan.extractTags("#-bad #/bad ##"))
    }

    @Test
    fun extractTagsPrecedingCharMustBeWhitespaceOrStart() {
        assertEquals(emptyList<String>(), MarkdownScan.extractTags("(#paren)"))
        assertEquals(listOf("tabbed"), MarkdownScan.extractTags("x\t#tabbed"))
    }

    @Test
    fun extractTagsUnicodeLettersAndScanResume() {
        assertEquals(listOf("café-x"), MarkdownScan.extractTags("say #café-x now"))
        // After consuming #one, the next '#' follows 'e', so #two mints nothing.
        assertEquals(listOf("one"), MarkdownScan.extractTags("#one#two"))
        assertEquals(emptyList<String>(), MarkdownScan.extractTags(""))
    }

    @Test
    fun extractTagsNfdCombiningMarkContinuesTag() {
        // "cafe" + combining acute (NFD): the mark continues the tag
        // instead of truncating it to "cafe".
        val nfdTag = "cafe" + 0x0301.toChar()
        assertEquals(listOf(nfdTag), MarkdownScan.extractTags("say #$nfdTag now"))
        // Supplementary-plane combining mark U+E0100 continues the tag too.
        val astralTag = "cafe" + String(Character.toChars(0xE0100))
        assertEquals(listOf(astralTag), MarkdownScan.extractTags("say #$astralTag now"))
        // Mid-tag astral Mn, astral Mc, and non-mark truncation.
        val midTag = "ta" + String(Character.toChars(0x16AF0)) + "ra"
        assertEquals(listOf(midTag), MarkdownScan.extractTags("say #$midTag now"))
        val mcTag = "cafe" + String(Character.toChars(0x1D165))
        assertEquals(listOf(mcTag), MarkdownScan.extractTags("say #$mcTag now"))
        val grin = String(Character.toChars(0x1F600))
        assertEquals(listOf("ab"), MarkdownScan.extractTags("say #ab${grin}cd now"))
        // An astral mark cannot start a tag; a lone surrogate never continues it.
        assertEquals(listOf("ok"), MarkdownScan.extractTags("#" + String(Character.toChars(0xE0100)) + "cafe #ok"))
        assertEquals(listOf("ab"), MarkdownScan.extractTags("say #ab" + 0xD800.toChar() + "cd now"))
        // Consecutive astral marks, BMP-to-astral sequence, trim at the
        // low surrogate, separator edge, EOF pair, and lone low surrogate.
        val vs17 = String(Character.toChars(0xE0100))
        val vs18 = String(Character.toChars(0xE0101))
        assertEquals(listOf("a" + vs17 + vs18), MarkdownScan.extractTags("#a" + vs17 + vs18 + " end"))
        val bmpToAstral = "cafe" + 0x0301.toChar() + vs17
        assertEquals(listOf(bmpToAstral), MarkdownScan.extractTags("#$bmpToAstral end"))
        assertEquals(listOf("cafe" + vs17), MarkdownScan.extractTags("#cafe" + vs17 + "- end"))
        assertEquals(listOf("a-" + vs17), MarkdownScan.extractTags("#a-" + vs17 + " end"))
        assertEquals(listOf("ab"), MarkdownScan.extractTags("#ab" + 0xD800.toChar()))
        assertEquals(listOf("ab"), MarkdownScan.extractTags("#ab" + 0xDC00.toChar() + "cd"))
        // Astral letters do not continue or start a tag (Option A).
        val deseret = String(Character.toChars(0x10400))
        assertEquals(listOf("ab"), MarkdownScan.extractTags("#ab" + deseret + "cd"))
        assertEquals(emptyList<String>(), MarkdownScan.extractTags("#" + String(Character.toChars(0x20000)) + " x"))
    }

    @Test
    fun extractTagsFencedCodeExcludedViaStripComposition() {
        val stripped = MarkdownScan.stripFencedCodeBlocks(
            "kept #kept\n```\n#fenced\n```\nalso #also",
        )
        assertEquals(listOf("kept", "also"), MarkdownScan.extractTags(stripped))
    }

    @Test
    fun extractTagsInlineCodeSpansNotStripped() {
        // Desktop parity (vaultmanager.cpp:80-86): inline spans stay in the
        // text, so a space-preceded #tag inside backticks counts. A
        // backtick-adjacent '#' does not count: the preceding-char rule
        // (whitespace or text start) still applies — code over comment.
        assertEquals(listOf("inline"), MarkdownScan.extractTags("use `x #inline` here"))
        assertEquals(emptyList<String>(), MarkdownScan.extractTags("use `#adjacent` here"))
    }

    // ---- extractLinkTargets ----

    @Test
    fun extractLinksWikiForms() {
        val text = "[[Alpha]] [[Beta|B]] [[Gamma#Head]] [[Delta#Head|Alias]]"
        assertEquals(
            listOf("Alpha", "Beta", "Gamma", "Delta"),
            MarkdownScan.extractLinkTargets(text),
        )
    }

    @Test
    fun extractLinksWikiWhitespaceTrimmedAndEmptyDropped() {
        assertEquals(
            listOf("Spaced Name"),
            MarkdownScan.extractLinkTargets("[[  Spaced Name  ]]"),
        )
        assertEquals(
            emptyList<String>(),
            MarkdownScan.extractLinkTargets("[[]] [[#head]] plain"),
        )
    }

    @Test
    fun extractLinksMarkdownForms() {
        val text = "[x](Beta.md) [y](<Gamma Delta.md>) [z](Delta.md \"Title\") ![img](Pic.md)"
        assertEquals(
            listOf("Beta.md", "Gamma Delta.md", "Delta.md", "Pic.md"),
            MarkdownScan.extractLinkTargets(text),
        )
    }

    @Test
    fun extractLinksMarkdownNonMdSkippedAnchorQueryCut() {
        val text = "[x](notes.txt) [y](image.png) [z](Page.md#anchor) [w](q.md?query=1)"
        assertEquals(
            listOf("Page.md", "q.md"),
            MarkdownScan.extractLinkTargets(text),
        )
    }

    @Test
    fun extractLinksWebSkippedFileKept() {
        val text = "[x](https://example.com/Page.md) [y](http://e.com/a.md) " +
            "[z](file:///vault/Page.md) [w](Local.md)"
        assertEquals(
            listOf("file:///vault/Page.md", "Local.md"),
            MarkdownScan.extractLinkTargets(text),
        )
    }

    @Test
    fun extractLinksMergedByOffsetDedupedCaseInsensitively() {
        val text = "[[Beta]] [x](alpha.md) [[beta]] [y](ALPHA.md) [[Gamma]]"
        assertEquals(
            listOf("Beta", "alpha.md", "Gamma"),
            MarkdownScan.extractLinkTargets(text),
        )
    }

    @Test
    fun extractLinksFencedCodeExcludedViaStripComposition() {
        val stripped = MarkdownScan.stripFencedCodeBlocks(
            "[[Kept]]\n```\n[[Fenced]] [x](Fenced.md)\n```\n[y](Kept2.md)",
        )
        assertEquals(
            listOf("Kept", "Kept2.md"),
            MarkdownScan.extractLinkTargets(stripped),
        )
        assertEquals(emptyList<String>(), MarkdownScan.extractLinkTargets("no links here"))
    }

    // ---- cleanLinkTarget ----

    @Test
    fun cleanLinkTargetUnwrapCutDecode() {
        assertEquals(
            "My Page.md",
            MarkdownScan.cleanLinkTarget("  <My%20Page.md#frag>  "),
        )
        assertEquals("Page.md", MarkdownScan.cleanLinkTarget("Page.md?x=1#y"))
        assertEquals("", MarkdownScan.cleanLinkTarget("#only"))
    }

    @Test
    fun cleanLinkTargetPlusIsNotSpaceAndInvalidPercentKeptLiteral() {
        assertEquals("a+b.md", MarkdownScan.cleanLinkTarget("a+b.md"))
        assertEquals("%zz.md", MarkdownScan.cleanLinkTarget("%zz.md"))
        assertEquals("été.md", MarkdownScan.cleanLinkTarget("%C3%A9t%C3%A9.md"))
    }

    @Test
    fun cleanLinkTargetCollapsesSegments() {
        assertEquals(
            "Ideas/Page.md",
            MarkdownScan.cleanLinkTarget("/Ideas/./Sub/../Page.md"),
        )
        assertEquals("../outside.md", MarkdownScan.cleanLinkTarget("../outside.md"))
        assertEquals("Page.md", MarkdownScan.cleanLinkTarget("./Page.md"))
        assertEquals("a/b.md", MarkdownScan.cleanLinkTarget("a//b.md"))
        assertEquals("", MarkdownScan.cleanLinkTarget(""))
    }

    // ---- extractTitle ----

    @Test
    fun extractTitleFirstHeadingWithinTwelveLines() {
        val twelve = (List(11) { "filler" } + "# Twelve Line Title").joinToString("\n")
        assertEquals("Twelve Line Title", MarkdownScan.extractTitle(twelve, "File.md"))
        val thirteen = (List(12) { "filler" } + "# Thirteen").joinToString("\n")
        assertEquals("File", MarkdownScan.extractTitle(thirteen, "File.md"))
    }

    @Test
    fun extractTitleSpacedHeadingAndEmptyHeadingSkipped() {
        assertEquals(
            "Spaced Title",
            MarkdownScan.extractTitle("#   Spaced Title  \nbody", "File.md"),
        )
        assertEquals(
            "Real",
            MarkdownScan.extractTitle("# \n# Real", "File.md"),
        )
        // "## Sub" is not a "# " heading.
        assertEquals("File", MarkdownScan.extractTitle("## Sub\nbody", "File.md"))
    }

    @Test
    fun extractTitleFallbackStripsMdCaseInsensitively() {
        assertEquals("Page", MarkdownScan.extractTitle("no heading", "Page.MD"))
        assertEquals("Page.txt", MarkdownScan.extractTitle("no heading", "Page.txt"))
        assertEquals("NoExt", MarkdownScan.extractTitle("no heading", "NoExt"))
    }
}
