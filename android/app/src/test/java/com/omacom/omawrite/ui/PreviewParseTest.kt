package com.omacom.omawrite.ui

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * JVM tests for the rendered-preview subset parser in OmawriteApp.kt
 * ([parsePreviewBlocks] / [parseInline]), whose spans are consumed by
 * `InlineStyledText` / `RenderedNotePreview`. Expectations are traced from
 * that parser's current behaviour; quirks are pinned and commented rather
 * than "fixed" here (behaviour-preserving extraction, no renderer change).
 */
class PreviewParseTest {

    private fun plain(text: String): InlineSeg = InlineSeg(text, InlineKind.PLAIN)

    private fun seg(text: String, kind: InlineKind, url: String? = null): InlineSeg =
        InlineSeg(text, kind, url)

    // ---- headings ----

    @Test
    fun headingLevelsAndInlineSpans() {
        assertEquals(
            listOf(
                PreviewBlock.Heading(1, listOf(plain("Title"))),
                PreviewBlock.Heading(2, listOf(plain("Sub "), seg("b", InlineKind.BOLD))),
                PreviewBlock.Heading(6, listOf(plain("Deep"))),
            ),
            parsePreviewBlocks("# Title\n\n## Sub **b**\n\n###### Deep"),
        )
        assertEquals(
            listOf(PreviewBlock.Heading(2, listOf(plain("Title "), seg("#tag", InlineKind.TAG)))),
            parsePreviewBlocks("## Title #tag"),
        )
    }

    @Test
    fun headingNeedsSpaceAfterHashes() {
        // Quirk: the block heading regex needs \s+ after the hashes, so
        // "#NoSpace" is a paragraph and the inline tag rule (start-of-text
        // '#') then claims it as a TAG. Seven hashes match neither rule.
        assertEquals(
            listOf(PreviewBlock.Paragraph(listOf(seg("#NoSpace", InlineKind.TAG)))),
            parsePreviewBlocks("#NoSpace"),
        )
        assertEquals(
            listOf(PreviewBlock.Paragraph(listOf(plain("####### Seven")))),
            parsePreviewBlocks("####### Seven"),
        )
    }

    // ---- inline spans / nesting ----

    @Test
    fun inlineBoldItalicStrikeCodeSpans() {
        assertEquals(
            listOf(seg("bold", InlineKind.BOLD), plain(" plain "), seg("it", InlineKind.ITALIC)),
            parseInline("**bold** plain *it*"),
        )
        assertEquals(
            listOf(seg("both", InlineKind.BOLDITALIC)),
            parseInline("***both***"),
        )
        // Inline code is raw passthrough: markers inside are not parsed.
        assertEquals(
            listOf(seg("gone", InlineKind.STRIKE), plain(" and "), seg("x **y**", InlineKind.CODE)),
            parseInline("~~gone~~ and `x **y**`"),
        )
    }

    @Test
    fun inlineNestingBasics() {
        // Italic nested inside bold combines to BOLDITALIC; the surrounding
        // bold text stays BOLD.
        assertEquals(
            listOf(
                seg("bold ", InlineKind.BOLD),
                seg("it", InlineKind.BOLDITALIC),
                seg(" end", InlineKind.BOLD),
            ),
            parseInline("**bold *it* end**"),
        )
        // Quirk: combineKind only special-cases BOLD+ITALIC, so strike
        // nested in bold (or bold nested in strike) loses the inner kind
        // and renders as the outer one alone.
        assertEquals(listOf(seg("x", InlineKind.BOLD)), parseInline("**~~x~~**"))
        assertEquals(listOf(seg("x", InlineKind.STRIKE)), parseInline("~~**x**~~"))
        // Quirk: '_' italic has no word-boundary check.
        assertEquals(
            listOf(plain("a"), seg("b", InlineKind.ITALIC), plain("c")),
            parseInline("a_b_c"),
        )
        // Escaped opener is literal text; the trailing '*' never closes.
        assertEquals(listOf(plain("*not italic*")), parseInline("\\*not italic*"))
    }

    // ---- links: wikilink vs markdown ----

    @Test
    fun wikilinkForms() {
        assertEquals(
            listOf(seg("Welcome", InlineKind.WIKI, "Welcome")),
            parseInline("[[Welcome]]"),
        )
        assertEquals(
            listOf(seg("Home", InlineKind.WIKI, "Welcome")),
            parseInline("[[Welcome|Home]]"),
        )
        assertEquals(
            listOf(seg("Welcome", InlineKind.WIKI, "Welcome")),
            parseInline("[[Welcome#Section]]"),
        )
        assertEquals(
            listOf(seg("Home", InlineKind.WIKI, "Welcome")),
            parseInline("[[Welcome#Section|Home]]"),
        )
        // Quirk: with a pipe, the label is the raw text after '|' (a '#'
        // in it is kept), while the target is cut at '#' and '|'.
        assertEquals(
            listOf(seg("C#D", InlineKind.WIKI, "A")),
            parseInline("[[A#B|C#D]]"),
        )
        // Empty alias falls back to the target as display text.
        assertEquals(listOf(seg("A", InlineKind.WIKI, "A")), parseInline("[[A|]]"))
    }

    @Test
    fun markdownLinkForms() {
        assertEquals(
            listOf(seg("docs", InlineKind.LINK, "https://example.com")),
            parseInline("[docs](https://example.com)"),
        )
        // Angle-bracket destination is unwrapped.
        assertEquals(
            listOf(seg("docs", InlineKind.LINK, "https://example.com/a")),
            parseInline("[docs](<https://example.com/a>)"),
        )
        // A quoted title after a space is dropped from the destination.
        assertEquals(
            listOf(seg("docs", InlineKind.LINK, "https://e.com")),
            parseInline("[docs](https://e.com \"Title\")"),
        )
        // Quirk: the label is raw text, never re-parsed for emphasis.
        assertEquals(
            listOf(seg("**b**", InlineKind.LINK, "https://e.com")),
            parseInline("[**b**](https://e.com)"),
        )
        // Quirk: '[[' is tried before '[', so a wikilink wins and a
        // trailing "(x)" is plain text.
        assertEquals(
            listOf(seg("A", InlineKind.WIKI, "A"), plain("(x)")),
            parseInline("[[A]](x)"),
        )
    }

    @Test
    fun linkEdgesAndBareAutolinks() {
        // Empty wikilink target / empty markdown destination render plain.
        assertEquals(listOf(plain("[[#head]]")), parseInline("[[#head]]"))
        assertEquals(listOf(plain("[a]()")), parseInline("[a]()"))
        // Bare URL: trailing sentence punctuation stays plain.
        assertEquals(
            listOf(
                plain("see "),
                seg("https://example.com/x", InlineKind.LINK, "https://example.com/x"),
                plain("."),
            ),
            parseInline("see https://example.com/x."),
        )
        // Quirk: autolinks need url.length > 8, so "http://a" (8) is plain.
        assertEquals(listOf(plain("http://a")), parseInline("http://a"))
        assertEquals(
            listOf(seg("http://ab", InlineKind.LINK, "http://ab")),
            parseInline("http://ab"),
        )
    }

    @Test
    fun tagsNeedStartOrWhitespaceBeforeHash() {
        assertEquals(
            listOf(plain("hi "), seg("#idea/x", InlineKind.TAG), plain(" done")),
            parseInline("hi #idea/x done"),
        )
        // Mid-word and '('-preceded '#' never start a tag.
        assertEquals(listOf(plain("a#b and (#paren)")), parseInline("a#b and (#paren)"))
    }

    // ---- lists / tasks ----

    @Test
    fun taskListMarkers() {
        assertEquals(
            listOf(
                PreviewBlock.ListItem(0, "\u2610", false, listOf(plain("todo"))),
                PreviewBlock.ListItem(0, "\u2611", true, listOf(plain("done"))),
                PreviewBlock.ListItem(0, "\u2611", true, listOf(plain("Done2"))),
            ),
            parsePreviewBlocks("- [ ] todo\n- [x] done\n- [X] Done2"),
        )
        // Indent is leading-whitespace length / 2 (2 spaces -> level 1).
        assertEquals(
            listOf(PreviewBlock.ListItem(1, "\u2610", false, listOf(plain("nested")))),
            parsePreviewBlocks("  - [ ] nested"),
        )
    }

    @Test
    fun bulletAndOrderedMarkers() {
        assertEquals(
            listOf(
                PreviewBlock.ListItem(0, "\u2022", null, listOf(plain("plain"))),
                PreviewBlock.ListItem(0, "1.", null, listOf(plain("first"))),
                PreviewBlock.ListItem(0, "2)", null, listOf(plain("second"))),
            ),
            parsePreviewBlocks("- plain\n1. first\n2) second"),
        )
    }

    @Test
    fun bareTaskBoxWithoutTrailingSpaceIsBulletQuirk() {
        // Quirk: the task regex needs \s+ after ']', so a bare "- [ ]" is
        // a bullet whose text is "[ ]"; "- [ ] " (trailing space) is a
        // task with no segments.
        assertEquals(
            listOf(PreviewBlock.ListItem(0, "\u2022", null, listOf(plain("[ ]")))),
            parsePreviewBlocks("- [ ]"),
        )
        assertEquals(
            listOf(PreviewBlock.ListItem(0, "\u2610", false, emptyList())),
            parsePreviewBlocks("- [ ] "),
        )
    }

    // ---- quotes ----

    @Test
    fun quoteBlocks() {
        assertEquals(
            listOf(
                PreviewBlock.Quote(
                    listOf(
                        listOf(plain("quoted "), seg("b", InlineKind.BOLD)),
                        listOf(plain("second")),
                    ),
                ),
            ),
            parsePreviewBlocks("> quoted **b**\n> second"),
        )
        // Quirk: only the first '>' (and at most one following space) is
        // stripped, so a nested quote keeps "> " as literal text.
        assertEquals(
            listOf(PreviewBlock.Quote(listOf(listOf(plain("> deep"))))),
            parsePreviewBlocks(">> deep"),
        )
    }

    // ---- fenced code ----

    @Test
    fun codeFencePassthrough() {
        // Fence content is verbatim: no inline or block parsing inside.
        assertEquals(
            listOf(
                PreviewBlock.Code("val x = \"**not bold**\"\n# not heading"),
                PreviewBlock.Paragraph(listOf(plain("after"))),
            ),
            parsePreviewBlocks("```kotlin\nval x = \"**not bold**\"\n# not heading\n```\nafter"),
        )
        // A shorter run does not close a longer opening fence.
        assertEquals(
            listOf(PreviewBlock.Code("```\nstill")),
            parsePreviewBlocks("````\n```\nstill\n````"),
        )
        assertEquals(
            listOf(PreviewBlock.Code("x")),
            parsePreviewBlocks("~~~\nx\n~~~"),
        )
    }

    @Test
    fun codeFenceUnclosedConsumesRest() {
        assertEquals(
            listOf(PreviewBlock.Code("code\nmore")),
            parsePreviewBlocks("```\ncode\nmore"),
        )
    }

    // ---- unclosed markers (fail-open) ----

    @Test
    fun unclosedEmphasisRendersPlain() {
        assertEquals(listOf(plain("**unclosed")), parseInline("**unclosed"))
        assertEquals(listOf(plain("*unclosed")), parseInline("*unclosed"))
        assertEquals(listOf(plain("a ** b")), parseInline("a ** b"))
        assertEquals(listOf(plain("~~unclosed")), parseInline("~~unclosed"))
        assertEquals(listOf(plain("`unclosed")), parseInline("`unclosed"))
        assertEquals(listOf(plain("[[unclosed")), parseInline("[[unclosed"))
    }

    // ---- paragraphs, rules, tables, empty ----

    @Test
    fun paragraphJoinHrAndTableSeparator() {
        assertEquals(
            listOf(
                PreviewBlock.Paragraph(listOf(plain("line one line two"))),
                PreviewBlock.Paragraph(listOf(plain("next"))),
            ),
            parsePreviewBlocks("line one\nline two\n\nnext"),
        )
        assertEquals(listOf<PreviewBlock>(PreviewBlock.Hr), parsePreviewBlocks("---"))
        // Table separator rows are dropped (and flush the paragraph).
        assertEquals(
            listOf(
                PreviewBlock.Paragraph(listOf(plain("a"))),
                PreviewBlock.Paragraph(listOf(plain("b"))),
            ),
            parsePreviewBlocks("a\n|---|---|\nb"),
        )
    }

    @Test
    fun emptyTextHasNoBlocks() {
        assertEquals(emptyList<PreviewBlock>(), parsePreviewBlocks(""))
        assertEquals(emptyList<PreviewBlock>(), parsePreviewBlocks("\n\n"))
    }
}
