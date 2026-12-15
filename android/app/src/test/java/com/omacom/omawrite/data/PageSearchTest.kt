package com.omacom.omawrite.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM tests for [PageSearch]. Ranking/scope/negation/AND vectors port the
 * desktop fixtures in `tests/omawrite_tests.cpp`
 * (`vaultSearchTagsBacklinksAndRecent`, `vaultSearchRankingMatchedInAndOperators`)
 * by construction — same paths, titles and contents, one page per hit field
 * for "quixotic" — against the semantics of `VaultManager::searchPages`
 * (`src/vaultmanager.cpp:664-866`). Folding follows packet §2.4 (simplified
 * NFD folding applied to both sides; the accented-needle divergence from
 * desktop is pinned by name).
 */
class PageSearchTest {

    private fun snapshot(
        path: String,
        title: String,
        collection: String,
        content: String,
        updatedAtMs: Long = 0,
    ) = PageSnapshot(path, title, collection, content, updatedAtMs)

    /** Desktop ranking fixture: one "quixotic" hit per field (title/tag/path/body). */
    private fun rankingPages(): List<PageSnapshot> = listOf(
        snapshot(
            "Inbox/TitlePage.md", "Quixotic Title", "Inbox",
            "# Quixotic Title\n\nalphamarker plain body\n", 4000,
        ),
        snapshot(
            "Inbox/TagPage.md", "Tag Page", "Inbox",
            "# Tag Page\n\nTagged note #quixotic excludedword\n", 3000,
        ),
        snapshot(
            "QuixoticNotes/PathPage.md", "Path Page", "QuixoticNotes",
            "# Path Page\n\nplain body words\n", 2000,
        ),
        snapshot(
            "Inbox/BodyPage.md", "Body Page", "Inbox",
            "# Body Page\n\nBody mentions quixotic and alphamarker here.\n", 1000,
        ),
    )

    private fun search(pages: List<PageSnapshot>, query: String, limit: Int = 200) =
        PageSearch.search(PageSearch.index(pages), query, limit)

    private fun paths(hits: List<SearchHit>) = hits.map { it.page.path }
    private fun matchedIn(hits: List<SearchHit>) = hits.map { it.matchedIn }
    private fun scores(hits: List<SearchHit>) = hits.map { it.score }

    // ---- Desktop ranking vectors (omawrite_tests.cpp:5374ff) ----

    @Test
    fun rankingTitleTagPathBodyWithMatchedIn() {
        val hits = search(rankingPages(), "quixotic")
        assertEquals(
            listOf(
                "Inbox/TitlePage.md",
                "Inbox/TagPage.md",
                "QuixoticNotes/PathPage.md",
                "Inbox/BodyPage.md",
            ),
            paths(hits),
        )
        assertEquals(listOf("title", "tag", "path", "body"), matchedIn(hits))
        assertEquals(listOf(40, 30, 20, 10), scores(hits))
        // Snippets: body line for body-matching terms, "" for path-only hit.
        assertEquals("# Quixotic Title", hits[0].snippet)
        assertEquals("Tagged note #quixotic excludedword", hits[1].snippet)
        assertEquals("", hits[2].snippet)
        assertEquals("Body mentions quixotic and alphamarker here.", hits[3].snippet)
    }

    @Test
    fun tagScopeOnlyTagPageHashAndCaseVariants() {
        for (query in listOf("tag:quixotic", "tag:#quixotic", "TAG:quixotic")) {
            val hits = search(rankingPages(), query)
            assertEquals(query, listOf("Inbox/TagPage.md"), paths(hits))
            assertEquals(listOf("tag"), matchedIn(hits))
            assertEquals(listOf(30), scores(hits))
        }
    }

    @Test
    fun negationExcludesOnlyCarryingPage() {
        val hits = search(rankingPages(), "quixotic -excludedword")
        assertEquals(
            listOf(
                "Inbox/TitlePage.md",
                "QuixoticNotes/PathPage.md",
                "Inbox/BodyPage.md",
            ),
            paths(hits),
        )
        assertEquals(listOf("title", "path", "body"), matchedIn(hits))
    }

    @Test
    fun multiTermAndMatchedInFromBestTerm() {
        val hits = search(rankingPages(), "quixotic alphamarker")
        assertEquals(
            listOf("Inbox/TitlePage.md", "Inbox/BodyPage.md"),
            paths(hits),
        )
        assertEquals(listOf("title", "body"), matchedIn(hits))
        // TitlePage: title 40 + body 10; BodyPage: body 10 + body 10.
        assertEquals(listOf(50, 20), scores(hits))
    }

    @Test
    fun multiTermAndLaterBetterTermReplacesMatchedIn() {
        // Reversed order: alphamarker scores body 10 first, quixotic's title
        // 40 then replaces matchedIn (desktop `>` comparison).
        val hits = search(rankingPages(), "alphamarker quixotic")
        assertEquals(
            listOf("Inbox/TitlePage.md", "Inbox/BodyPage.md"),
            paths(hits),
        )
        assertEquals(listOf("title", "body"), matchedIn(hits))
        assertEquals(listOf(50, 20), scores(hits))
    }

    @Test
    fun multiTermAndNoPageMatchingBothIsEmpty() {
        assertTrue(search(rankingPages(), "alphamarker excludedword").isEmpty())
        assertTrue(search(rankingPages(), "nonexistentword").isEmpty())
    }

    @Test
    fun scopedNegationExcludesTagOnlyNotBodyWord() {
        val tagged = snapshot(
            "Inbox/AlphaCommon.md", "Alpha Common", "Inbox",
            "# Alpha Common\n\ncommon #draft\n", 200,
        )
        val bodyOnly = snapshot(
            "Inbox/BetaCommon.md", "Beta Common", "Inbox",
            "# Beta Common\n\ncommon draft word in body\n", 100,
        )
        val hits = search(listOf(tagged, bodyOnly), "common -tag:draft")
        assertEquals(listOf("Inbox/BetaCommon.md"), paths(hits))
    }

    @Test
    fun negationOnlyQueryScoresZeroInUpdatedOrder() {
        val hits = search(rankingPages(), "-excludedword")
        assertEquals(
            listOf(
                "Inbox/TitlePage.md",
                "QuixoticNotes/PathPage.md",
                "Inbox/BodyPage.md",
            ),
            paths(hits),
        )
        assertEquals(listOf(0, 0, 0), scores(hits))
        assertEquals(listOf("", "", ""), matchedIn(hits))
        assertEquals(listOf("", "", ""), hits.map { it.snippet })
    }

    // ---- Scopes beyond the desktop vectors ----

    @Test
    fun titleScopeMatchesTitleAndSnippetProbesBody() {
        val hits = search(rankingPages(), "title:quixotic")
        assertEquals(listOf("Inbox/TitlePage.md"), paths(hits))
        assertEquals(listOf("title"), matchedIn(hits))
        assertEquals(listOf(40), scores(hits))
        // Scoped body probe (desktop :738-739): the heading line is the snippet.
        assertEquals("# Quixotic Title", hits.single().snippet)
    }

    @Test
    fun titleScopeMatchesFileNameWhenTitleDiffers() {
        val page = snapshot(
            "Inbox/UniqueName.md", "Different", "Inbox", "ordinary prose\n", 100,
        )
        val hits = search(listOf(page), "title:uniquename")
        assertEquals(listOf("Inbox/UniqueName.md"), paths(hits))
        assertEquals(listOf("title"), matchedIn(hits))
        assertEquals(listOf(40), scores(hits))
        // No body probe hit -> title fallback.
        assertEquals("Different", hits.single().snippet)
    }

    @Test
    fun pathScopeMatchesCollectionSubstring() {
        val hits = search(rankingPages(), "path:quixotic")
        assertEquals(listOf("QuixoticNotes/PathPage.md"), paths(hits))
        assertEquals(listOf("path"), matchedIn(hits))
        assertEquals(listOf(20), scores(hits))
        assertEquals("", hits.single().snippet)

        val inbox = search(rankingPages(), "path:inbox")
        assertEquals(
            listOf("Inbox/TitlePage.md", "Inbox/TagPage.md", "Inbox/BodyPage.md"),
            paths(inbox),
        )
        assertEquals(listOf("path", "path", "path"), matchedIn(inbox))
        assertEquals(listOf("", "", ""), inbox.map { it.snippet })
    }

    @Test
    fun scopedPathSnippetProbesBodyLine() {
        val page = snapshot(
            "ZebraCol/Plain.md", "Plain", "ZebraCol", "plain zebraline here\n", 100,
        )
        val hits = search(listOf(page), "path:zebra")
        assertEquals(listOf(20), scores(hits))
        assertEquals(listOf("path"), matchedIn(hits))
        assertEquals("plain zebraline here", hits.single().snippet)
    }

    @Test
    fun scopedTagBodyProbeSnippetIsBodyLineNotTitle() {
        val hits = search(rankingPages(), "tag:quixotic")
        assertEquals("Tagged note #quixotic excludedword", hits.single().snippet)
    }

    // ---- Grammar edges ----

    @Test
    fun parseQueryGrammarTable() {
        assertEquals(emptyList<SearchTerm>(), PageSearch.parseQuery(""))
        assertEquals(emptyList<SearchTerm>(), PageSearch.parseQuery("   "))
        assertEquals(
            listOf(SearchTerm("cafe", Scope.ANY, false)),
            PageSearch.parseQuery("cafe"),
        )
        assertEquals(
            listOf(SearchTerm("draft", Scope.ANY, true)),
            PageSearch.parseQuery("-draft"),
        )
        // Lone '-' is a literal term.
        assertEquals(
            listOf(SearchTerm("-", Scope.ANY, false)),
            PageSearch.parseQuery("-"),
        )
        // Empty operators stay literal, colon included.
        assertEquals(
            listOf(SearchTerm("tag:", Scope.ANY, false)),
            PageSearch.parseQuery("tag:"),
        )
        assertEquals(
            listOf(SearchTerm("title:", Scope.ANY, false)),
            PageSearch.parseQuery("title:"),
        )
        assertEquals(
            listOf(SearchTerm("path:", Scope.ANY, false)),
            PageSearch.parseQuery("path:"),
        )
        // "tag:#" -> '#' stripped leaves empty value -> literal token.
        assertEquals(
            listOf(SearchTerm("tag:#", Scope.ANY, false)),
            PageSearch.parseQuery("tag:#"),
        )
        // Unknown word:value stays literal.
        assertEquals(
            listOf(SearchTerm("foo:bar", Scope.ANY, false)),
            PageSearch.parseQuery("foo:bar"),
        )
        // Scope prefixes are case-insensitive; needle case is preserved.
        assertEquals(
            listOf(SearchTerm("Ideas", Scope.TAG, false)),
            PageSearch.parseQuery("TAG:Ideas"),
        )
        assertEquals(
            listOf(SearchTerm("Here", Scope.TAG, false)),
            PageSearch.parseQuery("tag:#Here"),
        )
        assertEquals(
            listOf(SearchTerm("draft", Scope.TAG, true)),
            PageSearch.parseQuery("-tag:draft"),
        )
        assertEquals(
            listOf(SearchTerm("Foo", Scope.TITLE, true)),
            PageSearch.parseQuery("-TITLE:Foo"),
        )
        assertEquals(
            listOf(
                SearchTerm("Foo", Scope.TITLE, false),
                SearchTerm("Bar", Scope.PATH, false),
            ),
            PageSearch.parseQuery("title:Foo path:Bar"),
        )
        assertEquals(
            listOf(SearchTerm("Inbox", Scope.PATH, true)),
            PageSearch.parseQuery("-path:Inbox"),
        )
        assertEquals(
            listOf(
                SearchTerm("spaced", Scope.ANY, false),
                SearchTerm("out", Scope.ANY, false),
            ),
            PageSearch.parseQuery("  spaced   out  "),
        )
    }

    @Test
    fun loneDashIsLiteralBodyTerm() {
        val dash = snapshot("Inbox/Dash.md", "Dash", "Inbox", "a - b dash\n", 200)
        val plain = snapshot("Inbox/Plain.md", "Plain", "Inbox", "no dash here\n", 100)
        val hits = search(listOf(dash, plain), "-")
        assertEquals(listOf("Inbox/Dash.md"), paths(hits))
        assertEquals(listOf("body"), matchedIn(hits))
        assertEquals("a - b dash", hits.single().snippet)
    }

    @Test
    fun emptyTagOperatorIsLiteralTerm() {
        val literal = snapshot(
            "Inbox/Literal.md", "Literal", "Inbox", "the tag: marker\n", 200,
        )
        val tagged = snapshot(
            "Inbox/Tagged.md", "Tagged", "Inbox", "# Tagged\n\nbody #someone\n", 100,
        )
        val hits = search(listOf(literal, tagged), "tag:")
        assertEquals(listOf("Inbox/Literal.md"), paths(hits))
        assertEquals("the tag: marker", hits.single().snippet)
    }

    @Test
    fun unknownColonTokenIsLiteralTerm() {
        val literal = snapshot(
            "Inbox/Literal.md", "Literal", "Inbox", "say foo:bar now\n", 200,
        )
        val spaced = snapshot(
            "Inbox/Spaced.md", "Spaced", "Inbox", "foo bar separate\n", 100,
        )
        val hits = search(listOf(literal, spaced), "foo:bar")
        assertEquals(listOf("Inbox/Literal.md"), paths(hits))
    }

    // ---- Ordering, cap, empty query ----

    @Test
    fun tieBreakUpdatedAtDescThenTitleAscCaseInsensitive() {
        val banana = snapshot(
            "Inbox/Banana.md", "banana", "Inbox", "# Banana\n\ncommonword here\n", 100,
        )
        val apple = snapshot(
            "Inbox/Apple.md", "Apple", "Inbox", "# Apple\n\ncommonword here\n", 100,
        )
        val cherry = snapshot(
            "Inbox/Cherry.md", "cherry", "Inbox", "# Cherry\n\ncommonword here\n", 200,
        )
        // Input order is deliberately not the expected order.
        val hits = search(listOf(banana, cherry, apple), "commonword")
        assertEquals(listOf(10, 10, 10), scores(hits))
        assertEquals(
            listOf("Inbox/Cherry.md", "Inbox/Apple.md", "Inbox/Banana.md"),
            paths(hits),
        )
    }

    @Test
    fun cap200RetainsHighestScoredThenNewest() {
        val titlePage = snapshot(
            "Inbox/TitleCap.md", "Capword Heading", "Inbox", "capword body\n", 0,
        )
        val bodyPages = (1..204).map { i ->
            snapshot("Inbox/Page$i.md", "Page $i", "Inbox", "capword body\n", i.toLong())
        }
        val hits = search(listOf(titlePage) + bodyPages, "capword")
        assertEquals(200, hits.size)
        // Title hit (40) first despite oldest; then newest body hits down to 6.
        assertEquals("Inbox/TitleCap.md", hits.first().page.path)
        assertEquals(40, hits.first().score)
        assertEquals("Inbox/Page204.md", hits[1].page.path)
        assertEquals("Inbox/Page6.md", hits.last().page.path)
        assertTrue(paths(hits).none { it == "Inbox/Page5.md" })

        val allBody = search(bodyPages, "capword")
        assertEquals(200, allBody.size)
        assertEquals("Inbox/Page204.md", allBody.first().page.path)
        assertEquals("Inbox/Page5.md", allBody.last().page.path)

        val limited = search(bodyPages, "capword", limit = 3)
        assertEquals(
            listOf("Inbox/Page204.md", "Inbox/Page203.md", "Inbox/Page202.md"),
            paths(limited),
        )
    }

    @Test
    fun emptyQueryReturnsIndexOrderScoreZero() {
        val hits = search(rankingPages(), "")
        assertEquals(
            listOf(
                "Inbox/TitlePage.md",
                "Inbox/TagPage.md",
                "QuixoticNotes/PathPage.md",
                "Inbox/BodyPage.md",
            ),
            paths(hits),
        )
        assertEquals(listOf(0, 0, 0, 0), scores(hits))
        assertEquals(listOf("", "", "", ""), matchedIn(hits))
        assertEquals(listOf("", "", "", ""), hits.map { it.snippet })
        assertEquals(paths(hits), paths(search(rankingPages(), "   ")))
    }

    @Test
    fun emptyQueryCappedAt200InIndexOrder() {
        val pages = (0..204).map { i ->
            snapshot("Inbox/Page$i.md", "Page $i", "Inbox", "body $i\n", i.toLong())
        }
        val hits = search(pages, "")
        assertEquals(200, hits.size)
        assertEquals("Inbox/Page0.md", hits.first().page.path)
        assertEquals("Inbox/Page199.md", hits.last().page.path)
    }

    // ---- Desktop tag-search vectors (vaultSearchTagsBacklinksAndRecent) ----

    private fun ideasPages(): List<PageSnapshot> = listOf(
        snapshot(
            "Inbox/Alpha.md", "Alpha", "Inbox",
            "# Alpha\n\n#ideas #project/x\nBody mentions [[Beta]] and unicornword.\n",
            2000,
        ),
        snapshot(
            "Ideas/Beta.md", "Beta", "Ideas",
            "# Beta\n\nLinks back [[Alpha]]\nAnother #ideas note\n",
            1000,
        ),
        snapshot(
            "Inbox/Gamma.md", "Gamma", "Inbox", "# Gamma\n\nplain body\n", 3000,
        ),
    )

    @Test
    fun ideasSearchTagBeatsPathAndBody() {
        val hits = search(ideasPages(), "ideas")
        assertEquals(listOf("Inbox/Alpha.md", "Ideas/Beta.md"), paths(hits))
        assertEquals(listOf("tag", "tag"), matchedIn(hits))
        assertEquals(listOf(30, 30), scores(hits))
        assertEquals("#ideas #project/x", hits[0].snippet)
        assertEquals("Another #ideas note", hits[1].snippet)
    }

    @Test
    fun bodyHitSnippetContainsTerm() {
        val hits = search(ideasPages(), "unicornword")
        assertEquals(listOf("Inbox/Alpha.md"), paths(hits))
        assertEquals(listOf("body"), matchedIn(hits))
        assertEquals(
            "Body mentions [[Beta]] and unicornword.",
            hits.single().snippet,
        )
    }

    @Test
    fun tagScopeSubstringFindsNestedTagAndHashNeedleMatches() {
        // tag: does not roll up on desktop either; substring on the extracted
        // tag string makes tag:project find #project/x.
        val nested = search(ideasPages(), "tag:project")
        assertEquals(listOf("Inbox/Alpha.md"), paths(nested))
        assertEquals(listOf("tag"), matchedIn(nested))
        assertEquals("#ideas #project/x", nested.single().snippet)

        // ANY "#ideas": the #-prefixed tag form matches (30 beats body 10).
        val hashed = search(ideasPages(), "#ideas")
        assertEquals(listOf("Inbox/Alpha.md", "Ideas/Beta.md"), paths(hashed))
        assertEquals(listOf("tag", "tag"), matchedIn(hashed))
    }

    @Test
    fun fencedTagMintsNoTagButRawBodyStillSearchable() {
        val code = snapshot(
            "Inbox/Code.md", "Code", "Inbox", "```\n#ghosttag\n```\nprose\n", 100,
        )
        val plain = snapshot("Inbox/Plain.md", "Plain", "Inbox", "ordinary\n", 200)
        assertEquals(
            emptyList<String>(),
            PageSearch.index(listOf(code)).single().foldedTags,
        )
        assertTrue(search(listOf(code, plain), "tag:ghosttag").isEmpty())
        val hits = search(listOf(code, plain), "ghosttag")
        assertEquals(listOf("Inbox/Code.md"), paths(hits))
        assertEquals(listOf("body"), matchedIn(hits))
        assertEquals("#ghosttag", hits.single().snippet)
    }

    // ---- Index construction ----

    @Test
    fun indexPreFoldsFieldsAndTags() {
        val page = snapshot(
            "Inbox/My Page.md", "Café Title", "Inbox",
            "# Café Title\n\n#Café-Tag and #Plain\n", 42,
        )
        val indexed = PageSearch.index(listOf(page)).single()
        assertEquals("cafe title", indexed.foldedTitle)
        assertEquals("my page.md", indexed.foldedName)
        assertEquals("inbox/my page.md", indexed.foldedPath)
        assertEquals("inbox", indexed.foldedCollection)
        assertEquals(listOf("cafe-tag", "plain"), indexed.foldedTags)
        assertEquals(listOf("#cafe-tag", "#plain"), indexed.foldedHashTags)
    }

    @Test
    fun searchPagesConvenienceMatchesIndexedSearch() {
        val viaPages = PageSearch.searchPages(rankingPages(), "quixotic")
        val viaIndex = search(rankingPages(), "quixotic")
        assertEquals(paths(viaIndex), paths(viaPages))
        assertEquals(scores(viaIndex), scores(viaPages))
        assertEquals(matchedIn(viaIndex), matchedIn(viaPages))
    }

    // ---- Folding (packet §2.4 simplified semantics) ----

    @Test
    fun foldDirectVectors() {
        assertEquals("cafe", PageSearch.fold("CAFÉ"))
        assertEquals("lodz", PageSearch.fold("Łódź"))
        assertEquals("oresund", PageSearch.fold("Øresund"))
        assertEquals("dakovo", PageSearch.fold("Đakovo"))
        assertEquals("hal", PageSearch.fold("Ħal"))
        assertEquals("ispanak", PageSearch.fold("ıspanak"))
        // Romanian cedilla (şţ) and comma-below (șț) forms converge.
        assertEquals("st", PageSearch.fold("şţ"))
        assertEquals("st", PageSearch.fold("șț"))
        // Greek tonos stripped.
        assertEquals("αλφα", PageSearch.fold("άλφα"))
        // Documented residual gap: ß does not decompose under NFD.
        assertEquals("straße", PageSearch.fold("Straße"))
        assertEquals("", PageSearch.fold(""))
    }

    @Test
    fun plainNeedleFindsAccentedBodySnippetLine() {
        val page = snapshot("Inbox/Menu.md", "Menu", "Inbox", "au café noir\n", 100)
        val hits = search(listOf(page), "cafe")
        assertEquals(listOf("Inbox/Menu.md"), paths(hits))
        assertEquals(listOf("body"), matchedIn(hits))
        // Fold-only hit: the length-preserving folded scan finds the
        // accented line, whose offsets index the original text.
        assertEquals("au café noir", hits.single().snippet)
    }

    @Test
    fun plainNeedleSnippetsFirstFoldedHitLineBeforeLiteralHit() {
        val page = snapshot(
            "Inbox/Menu.md", "Menu", "Inbox",
            "au café noir\nplain cafe here\n", 100,
        )
        val hits = search(listOf(page), "cafe")
        assertEquals(listOf("Inbox/Menu.md"), paths(hits))
        assertEquals(listOf("body"), matchedIn(hits))
        // The folded scan is primary: the first folded (accented) hit's
        // line wins over a later literal occurrence.
        assertEquals("au café noir", hits.single().snippet)
    }

    @Test
    fun accentedNeedleAlsoFolds_divergenceFromDesktop() {
        // Desktop requires an accented needle letter to match as written;
        // Android folds both sides, so "café" also finds plain "cafe".
        val page = snapshot("Inbox/Plain.md", "Plain", "Inbox", "cafe plain\n", 100)
        val hits = search(listOf(page), "café")
        assertEquals(listOf("Inbox/Plain.md"), paths(hits))
        assertEquals(listOf("body"), matchedIn(hits))
        assertEquals("", hits.single().snippet)
    }

    @Test
    fun specialLetterFoldFindsLStrokeWord() {
        val page = snapshot(
            "Inbox/City.md", "City Guide", "Inbox", "Łódź city guide\n", 100,
        )
        val hits = search(listOf(page), "lodz")
        assertEquals(listOf("Inbox/City.md"), paths(hits))
        assertEquals(listOf("body"), matchedIn(hits))
    }

    @Test
    fun sharpSGapDocumented() {
        val page = snapshot("Inbox/Street.md", "Street", "Inbox", "die Straße\n", 100)
        // ß stays ß under NFD folding: "ss" does not find it (known gap),
        // the ß spelling itself does.
        assertTrue(search(listOf(page), "strasse").isEmpty())
        assertEquals(
            listOf("Inbox/Street.md"),
            paths(search(listOf(page), "straße")),
        )
    }

    // ---- Snippets ----

    @Test
    fun snippetBodyLineTrimmedVerbatimWhenShort() {
        val page = snapshot(
            "Inbox/Spaced.md", "Spaced", "Inbox",
            "first\n   spaced needleword line   \n", 100,
        )
        val hits = search(listOf(page), "needleword")
        assertEquals("spaced needleword line", hits.single().snippet)
    }

    @Test
    fun snippetLongLineWindowedAroundHit() {
        val line = "x".repeat(100) + "needleword" + "y".repeat(100)
        val page = snapshot("Inbox/Long.md", "Long", "Inbox", line + "\n", 100)
        val hits = search(listOf(page), "needleword")
        // Line is 210 chars, hit at 100: window starts at 100-60=40, so
        // 60 x's + needleword + 90 y's = the 160-char window.
        val expected = "..." + "x".repeat(60) + "needleword" + "y".repeat(90) + "..."
        assertEquals(expected, hits.single().snippet)
        assertEquals(166, hits.single().snippet.length)
    }

    @Test
    fun snippetLongLineLeadingWhitespaceAdjusted() {
        val line = "    " + "x".repeat(100) + "needleword" + "y".repeat(100)
        val page = snapshot("Inbox/Long.md", "Long", "Inbox", line + "\n", 100)
        val hits = search(listOf(page), "needleword")
        val expected = "..." + "x".repeat(60) + "needleword" + "y".repeat(90) + "..."
        assertEquals(expected, hits.single().snippet)
    }

    @Test
    fun snippetLongLineNearEndClampWindowsTail() {
        // Line is 200 chars, hit at 180: hit-60=120 clamps to the 40
        // upper bound (line length - 160), so the window is the last
        // 160 chars: 140 x's + needleword + 10 y's.
        val line = "x".repeat(180) + "needleword" + "y".repeat(10)
        val page = snapshot("Inbox/Long.md", "Long", "Inbox", line + "\n", 100)
        val hits = search(listOf(page), "needleword")
        val expected = "..." + "x".repeat(140) + "needleword" + "y".repeat(10) + "..."
        assertEquals(expected, hits.single().snippet)
        assertEquals(166, hits.single().snippet.length)
    }

    @Test
    fun snippetLongLineFirstSixtyClampWindowsHead() {
        // Line is 200 chars, hit at 10: hit-60=-50 clamps to 0, so the
        // window is the first 160 chars: 10 x's + needleword + 140 y's.
        val line = "x".repeat(10) + "needleword" + "y".repeat(180)
        val page = snapshot("Inbox/Long.md", "Long", "Inbox", line + "\n", 100)
        val hits = search(listOf(page), "needleword")
        val expected = "..." + "x".repeat(10) + "needleword" + "y".repeat(140) + "..."
        assertEquals(expected, hits.single().snippet)
        assertEquals(166, hits.single().snippet.length)
    }

    @Test
    fun snippetTitleFallbackWhenNoBodyHit() {
        val page = snapshot(
            "Inbox/Zebra.md", "Zebra Crossing", "Inbox", "nothing relevant\n", 100,
        )
        val anyHit = search(listOf(page), "zebra")
        assertEquals(listOf(40), scores(anyHit))
        assertEquals("Zebra Crossing", anyHit.single().snippet)
        assertEquals(
            "Zebra Crossing",
            search(listOf(page), "title:zebra").single().snippet,
        )
    }

    @Test
    fun foldOnlyBodyHitSuppressesTitleFallback() {
        // Title matches literally, body matches only folded: a snippet term
        // exists, so the body line snippets (via the length-preserving
        // folded scan) instead of falling back to the title.
        val page = snapshot(
            "Inbox/Society.md", "Cafe Society", "Inbox", "café au lait\n", 100,
        )
        val hits = search(listOf(page), "cafe")
        assertEquals(listOf(40), scores(hits))
        assertEquals(listOf("title"), matchedIn(hits))
        assertEquals("café au lait", hits.single().snippet)
    }

    // ---- ANDNFD P1+P2 pins (ANDNFDTESTPINS): all non-ASCII as \u escapes ----

    @Test
    fun nfdTrailingMarkSnippetsForComposedNeedle() {
        // S4: NFD body, composed needle. Exact recheck runs on the
        // normalized body; normalized offsets map back to the NFD line.
        val page = snapshot("Inbox/Noir.md", "Noir", "Inbox", "cafe\u0301 noir\n", 100)
        val hits = search(listOf(page), "caf\u00E9")
        assertEquals(listOf("Inbox/Noir.md"), paths(hits))
        assertEquals(listOf("body"), matchedIn(hits))
        assertEquals("cafe\u0301 noir", hits.single().snippet)
    }

    @Test
    fun nfdOnlyLineSnippetsForPlainNeedle() {
        // S9a: only the NFD line folds to the plain needle.
        val page = snapshot("Inbox/Leaves.md", "Leaves", "Inbox", "zzz\nt\u0326ara\n", 100)
        val hits = search(listOf(page), "tara")
        assertEquals(listOf("Inbox/Leaves.md"), paths(hits))
        assertEquals(listOf("body"), matchedIn(hits))
        assertEquals("t\u0326ara", hits.single().snippet)
    }

    @Test
    fun accentedNeedleExactRejectAdvancesToNfdLine() {
        // S9b (corrected): the plain first line fails the exact-accent
        // recheck; the scan advances and the hit maps to the 2nd (NFD)
        // line. This is the map[at]-vs-map[from] lock.
        val page = snapshot("Inbox/Leaves.md", "Leaves", "Inbox", "tara\nt\u0326ara\n", 100)
        val hits = search(listOf(page), "\u021Bara")
        assertEquals(listOf("Inbox/Leaves.md"), paths(hits))
        assertEquals(listOf("body"), matchedIn(hits))
        assertEquals("t\u0326ara", hits.single().snippet)
    }

    @Test
    fun finalSigmaMainFoldIsContextFree() {
        // M19/A2 (P2): per-code-point lowercase folds Sigma to medial
        // sigma even word-finally; final sigma stays final sigma.
        assertEquals("\u03BF\u03C3", PageSearch.fold("\u039F\u03A3"))
        assertEquals("\u03C3", PageSearch.fold("\u03A3"))
        assertEquals("\u03BF\u03C2", PageSearch.fold("\u03BF\u03C2"))
        val page = snapshot("Inbox/Sigma.md", "Sigma", "Inbox", "\u039F\u03A3 word\n", 100)
        val medial = search(listOf(page), "\u03BF\u03C3")
        assertEquals(listOf("Inbox/Sigma.md"), paths(medial))
        assertEquals(listOf("body"), matchedIn(medial))
        assertTrue(search(listOf(page), "\u03BF\u03C2").isEmpty())
    }

    @Test
    fun astralSnippetFrozenToTodayBehaviour() {
        // S10 characterization (frozen): the main fold hits the astral
        // letter case-folded, but the Char-unit snippet scan misses by
        // construction and the literal fallback does not rescue it, so
        // the snippet is "" today and after P1+P2. Do not "fix" to the
        // line without re-freezing from an observed JVM run.
        val page = snapshot(
            "Inbox/Astral.md", "Astral", "Inbox", "\uD801\uDC00 word\n", 100,
        )
        val hits = search(listOf(page), "\uD801\uDC28")
        assertEquals(listOf("Inbox/Astral.md"), paths(hits))
        assertEquals(listOf("body"), matchedIn(hits))
        assertEquals("", hits.single().snippet)
    }

    @Test
    fun nfdLongLineWindowUsesOriginalOffsets() {
        // W1: the 160-char window is taken from the original 205-unit
        // line (60 x + word + 95 y), not the 204-unit normalized line.
        val line = "x".repeat(100) + "t\u0326ara" + "y".repeat(100)
        val page = snapshot("Inbox/Long.md", "Long", "Inbox", line + "\n", 100)
        val hits = search(listOf(page), "tara")
        val expected = "..." + "x".repeat(60) + "t\u0326ara" + "y".repeat(95) + "..."
        assertEquals(expected, hits.single().snippet)
        assertEquals(166, hits.single().snippet.length)
    }

    @Test
    fun longLineWindowAfterContractionUsesOriginalOffsets() {
        // W2 (non-regression): contraction before the hit must not shift
        // the window; a fold()-offset mutant yields 61 x + 89 y.
        val line = "t\u0326ara " + "x".repeat(100) + "needleword" + "y".repeat(100)
        val page = snapshot("Inbox/Long.md", "Long", "Inbox", line + "\n", 100)
        val hits = search(listOf(page), "needleword")
        val expected = "..." + "x".repeat(60) + "needleword" + "y".repeat(90) + "..."
        assertEquals(expected, hits.single().snippet)
        assertEquals(166, hits.single().snippet.length)
    }

    @Test
    fun identityNfcBodySnippetsAstralWithMark() {
        // E1: already-NFC astral body takes the identity map path and
        // snippets the original line.
        val page = snapshot(
            "Inbox/Astral.md", "Astral", "Inbox", "\uD801\uDC00\u0301 tail\n", 100,
        )
        val hits = search(listOf(page), "\uD801\uDC00")
        assertEquals(listOf("Inbox/Astral.md"), paths(hits))
        assertEquals(listOf("body"), matchedIn(hits))
        assertEquals("\uD801\uDC00\u0301 tail", hits.single().snippet)
    }

    @Test
    fun expansionBodySnippetsOriginalCharForDecomposedNeedle() {
        // S6 (expansion direction): the single-char body NFC-expands to
        // two units; the hit maps back to the original char line.
        // Today (pre-P1) the snippet is "".
        val page = snapshot("Inbox/Expansion.md", "Expansion", "Inbox", "\u0958\n", 100)
        val hits = search(listOf(page), "\u0915\u093C")
        assertEquals(listOf("Inbox/Expansion.md"), paths(hits))
        assertEquals(listOf("body"), matchedIn(hits))
        assertEquals("\u0958", hits.single().snippet)
    }

    @Test
    fun snippetAlwaysDerivedFromOriginalBody() {
        // E5 sweep: every snippet is empty or an original-line substring.
        val pairs = listOf(
            "t\u0326ara\n" to "tara",
            "t\u0326ara\n" to "\u021Bara",
            "\u021Bara\n" to "t\u0326ara",
            "cafe\u0301 noir\n" to "cafe",
            "cafe\u0301 noir\n" to "caf\u00E9",
            "tara\nt\u0326ara\n" to "\u021Bara",
            "\u0958\n" to "\u0915\u093C",
            ("x".repeat(100) + "t\u0326ara" + "y".repeat(100) + "\n") to "tara",
            (("t\u0326ara " + "x".repeat(100) + "needleword" + "y".repeat(100)) + "\n") to "needleword",
        )
        for ((body, query) in pairs) {
            val page = snapshot("Inbox/Sweep.md", "Sweep", "Inbox", body, 100)
            val hits = search(listOf(page), query)
            assertTrue(hits.isNotEmpty())
            val snippet = hits.single().snippet
            val core = snippet.removePrefix("...").removeSuffix("...")
            assertTrue(snippet.isEmpty() || body.lines().any { it.trim().contains(core) })
        }
    }
}
