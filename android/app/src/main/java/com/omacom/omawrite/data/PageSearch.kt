package com.omacom.omawrite.data

import java.text.BreakIterator
import java.text.Normalizer
import java.util.Locale

/**
 * Minimal page snapshot for local search: exactly the fields search reads.
 * The UI lane adapts `NotePage` to this (see [fromPage]); keeping search
 * off `NotePage` keeps its tests free of any Android-touching type.
 *
 * [updatedAtMs] is only the sort tie-break (desktop: score desc,
 * `updatedAtMs` desc, title asc case-insensitive); it defaults to 0 so a
 * caller without it still compiles and searches.
 */
data class PageSnapshot(
    val path: String,
    val title: String,
    val collection: String,
    val content: String,
    val updatedAtMs: Long = 0,
) {
    /** File name part of [path] (`Collection/Name.md` -> `Name.md`). */
    val fileName: String get() = path.substringAfterLast('/')

    companion object {
        fun fromPage(page: NotePage): PageSnapshot = PageSnapshot(
            path = page.path,
            title = page.title,
            collection = page.collection,
            content = page.content,
            updatedAtMs = page.updatedAtMs,
        )
    }
}

/** Field scope of a [SearchTerm]; `ANY` is the unscoped (desktop default) form. */
enum class Scope { ANY, TITLE, TAG, PATH }

/**
 * One parsed query term. [needle] is the original (unfolded, case-preserved)
 * token value; folding happens once per term inside [PageSearch.search].
 */
data class SearchTerm(
    val needle: String,
    val scope: Scope,
    val negated: Boolean,
)

/**
 * A page with its searchable fields pre-folded (see [PageSearch.fold]) and
 * its tags pre-extracted from fence-stripped content. [foldedHashTags] is
 * `"#" + tag` per tag, precomputed for the desktop tag-match rule
 * (`foldedContains(tag, needle) || foldedContains("#" + tag, needle)`).
 */
data class IndexedPage(
    val page: PageSnapshot,
    val foldedTitle: String,
    val foldedName: String,
    val foldedPath: String,
    val foldedCollection: String,
    val foldedBody: String,
    val foldedTags: List<String>,
    val foldedHashTags: List<String>,
)

/**
 * One search result. [matchedIn] is `"title"`, `"tag"`, `"path"` or `"body"`
 * (the field of the best-scoring positive term, first term winning ties), or
 * `""` for a negation-only / empty query. [snippet] is built only for
 * post-cap winners; see [PageSearch.search] for the fallback rules.
 */
data class SearchHit(
    val page: PageSnapshot,
    val score: Int,
    val matchedIn: String,
    val snippet: String,
)

/**
 * Local multi-term + scoped search over [PageSnapshot]s, calquing desktop
 * `VaultManager::searchPages` (`src/vaultmanager.cpp:664-866`). Pure logic:
 * no Android imports, so it is JVM-unit-testable.
 *
 * Grammar (whitespace tokenisation only; **no quoting** — a term can never
 * contain a space):
 *
 * | Token form | Meaning |
 * |---|---|
 * | `term` | title/name, tag, path/collection, or body match |
 * | `title:<v>` | title (or file name) only |
 * | `tag:<v>` | tag only; leading `#` on `<v>` optional |
 * | `path:<v>` | path (or collection) substring only |
 * | `-<term>` | negation; may prefix any scoped term (`-tag:draft`). Lone `-` is a literal term |
 * | `<word>:<…>` (other) | literal term, colon included |
 * | `tag:` / `title:` / `path:` (empty value) | literal term |
 *
 * Positive terms are ANDed; each term is scored by its best field (title 40,
 * tag 30, path 20, body 10) and the page score is the sum. Negated terms
 * exclude a matching page; a negation-only query matches every non-excluded
 * page with score 0. Sort: score desc, `updatedAtMs` desc, title asc
 * case-insensitive. Results are capped ([MAX_RESULTS] by default) **before**
 * snippets are built.
 *
 * Folding (`fold`, main matcher): NFC-normalize, then per-code-point
 * fold — first non-mark base of the code point's NFD kept only for
 * Latin/Greek bases (canonical marks stripped there), every other
 * code point kept as written (Cyrillic/kana/Indic/Arabic marks and
 * Hangul syllables preserved whole), then per-code-point
 * `Locale.ROOT` lowercase (context-free: Σ -> σ even word-finally,
 * ς unchanged) and stroke map (ł->l, đ->d, ø->o, ħ->h, ı->i).
 * Applied to haystack at index time and needle at query time.
 * Intentional divergence retained (P2, not P3): accented/stroke
 * needles fold too (`café` finds `cafe`); exact-accent check exists
 * only in the snippet scan. A lone combining mark folds to itself.
 * `ß` stays `ß` (no ss expansion).
 * Snippet location (`foldPreserving`/`findPreservingHit`) keeps the
 * Char-unit 1:1 fold (split-fold pin) but scans NFC-normalized
 * body/needle and maps the hit start back to the original text via
 * `normalizeWithMap`; `buildSnippet` arithmetic is unchanged.
 */
object PageSearch {

    const val MAX_RESULTS: Int = 200

    /** Main-matcher fold (P2); see class KDoc. Snippet scan keeps Char-unit [foldPreserving] (split-fold pin). */
    fun fold(text: String): String {
        if (text.isEmpty()) return ""
        val normalized = Normalizer.normalize(text, Normalizer.Form.NFC)
        val out = StringBuilder(normalized.length)
        var i = 0
        while (i < normalized.length) {
            val cp = normalized.codePointAt(i)
            out.append(foldMainCodePoint(cp))
            i += Character.charCount(cp)
        }
        return out.toString()
    }

    private fun foldMainCodePoint(cp: Int): String {
        // Unpaired surrogate: pass through; valid astral pairs arrive as one cp above.
        if (cp in 0xD800..0xDFFF) return cp.toChar().toString()
        val decomposed = Normalizer.normalize(String(Character.toChars(cp)), Normalizer.Form.NFD)
        var baseCp = -1
        var j = 0
        while (j < decomposed.length && baseCp < 0) {
            val dCp = decomposed.codePointAt(j)
            val t = Character.getType(dCp)
            if (t != Character.NON_SPACING_MARK.toInt() &&
                t != Character.COMBINING_SPACING_MARK.toInt() &&
                t != Character.ENCLOSING_MARK.toInt()
            ) {
                baseCp = dCp
            } else {
                j += Character.charCount(dCp)
            }
        }
        val script = if (baseCp >= 0) Character.UnicodeScript.of(baseCp) else null
        val chosenCp =
            if (script == Character.UnicodeScript.LATIN || script == Character.UnicodeScript.GREEK) {
                baseCp
            } else {
                cp
            }
        val lowered = String(Character.toChars(chosenCp)).lowercase(Locale.ROOT)
        val out = StringBuilder(lowered.length)
        for (c in lowered) {
            out.append(
                when (c) {
                    'ł' -> 'l'
                    'đ' -> 'd'
                    'ø' -> 'o'
                    'ħ' -> 'h'
                    'ı' -> 'i'
                    else -> c
                },
            )
        }
        return out.toString()
    }

    /**
     * Parses [query] per the grammar in the class KDoc. The returned needles
     * are the original token values (unfolded, case preserved); an empty or
     * whitespace-only query yields an empty list.
     */
    fun parseQuery(query: String): List<SearchTerm> {
        val terms = ArrayList<SearchTerm>()
        for (token in query.trim().split(Regex("\\s+"))) {
            if (token.isEmpty()) continue
            var negated = false
            var raw = token
            if (raw.length > 1 && raw.startsWith("-")) {
                negated = true
                raw = raw.substring(1)
            }
            var scope = Scope.ANY
            var value: String? = null
            if (raw.startsWith("tag:", ignoreCase = true)) {
                var v = raw.substring(4)
                if (v.startsWith("#")) v = v.substring(1)
                if (v.isNotEmpty()) {
                    scope = Scope.TAG
                    value = v
                }
            } else if (raw.startsWith("path:", ignoreCase = true)) {
                val v = raw.substring(5)
                if (v.isNotEmpty()) {
                    scope = Scope.PATH
                    value = v
                }
            } else if (raw.startsWith("title:", ignoreCase = true)) {
                val v = raw.substring(6)
                if (v.isNotEmpty()) {
                    scope = Scope.TITLE
                    value = v
                }
            }
            // Unscoped (including unknown "foo:bar" and empty operators) keeps
            // the token itself, minus any negation '-'.
            val needle = if (scope == Scope.ANY) raw else value.orEmpty()
            terms.add(SearchTerm(needle, scope, negated))
        }
        return terms
    }

    /**
     * Builds the search index: pre-folded title/name/path/collection/body
     * plus tags extracted from fence-stripped content (folded, with `#`
     * forms precomputed). The file name is derived from [PageSnapshot.path]
     * (its part after the last `/`), matching desktop `entry.name`.
     */
    fun index(pages: List<PageSnapshot>): List<IndexedPage> = pages.map { page ->
        val foldedTags = MarkdownScan.extractTags(
            MarkdownScan.stripFencedCodeBlocks(page.content),
        ).map { fold(it) }
        IndexedPage(
            page = page,
            foldedTitle = fold(page.title),
            foldedName = fold(page.fileName),
            foldedPath = fold(page.path),
            foldedCollection = fold(page.collection),
            foldedBody = fold(page.content),
            foldedTags = foldedTags,
            foldedHashTags = foldedTags.map { "#$it" },
        )
    }

    /**
     * Searches a prebuilt [index]. An empty/blank query returns the first
     * [limit] pages in index order with score 0 and empty
     * matchedIn/snippet (desktop parity; the UI keeps its browsing list for
     * blank queries and need not call this then). Snippets are built only
     * for the post-cap winners: the line of the first body-matching positive
     * term (scoped terms probe the body for snippet purposes only), else the
     * title if any term matched the title, else `""`. A body-matching term
     * whose snippet scan still misses (e.g. an accented needle against a
     * plain body under the exact-accent check) yields `""` and does
     * **not** fall back to the title; fold-only hits (plain needle,
     * accented body) now snippet their line via the length-preserving
     * folded scan in `buildSnippet`.
     */
    fun search(
        indexed: List<IndexedPage>,
        query: String,
        limit: Int = MAX_RESULTS,
    ): List<SearchHit> {
        val cap = limit.coerceAtLeast(0)
        if (cap == 0) return emptyList()
        if (query.isBlank()) {
            return indexed.take(cap).map { SearchHit(it.page, 0, "", "") }
        }

        val prepared = parseQuery(query).map { term ->
            PreparedTerm(term.needle, term.scope, term.negated, fold(term.needle))
        }
        val positives = prepared.filter { !it.negated }
        val negatives = prepared.filter { it.negated }

        val scored = ArrayList<Scored>()
        for (entry in indexed) {
            var excluded = false
            for (term in negatives) {
                if (evaluateTerm(entry, term, wantSnippetBody = false).matches) {
                    excluded = true
                    break
                }
            }
            if (excluded) continue

            var score = 0
            var bestScore = -1
            var matchedIn = ""
            var snippetNeedle: String? = null
            var anyTitleMatch = false
            var allMatch = true
            for (term in positives) {
                val result = evaluateTerm(entry, term, wantSnippetBody = true)
                if (!result.matches) {
                    allMatch = false
                    break
                }
                score += result.score
                if (result.score > bestScore) {
                    bestScore = result.score
                    matchedIn = result.field
                }
                anyTitleMatch = anyTitleMatch || result.titleMatch
                if (snippetNeedle == null && result.snippetBodyMatch) {
                    snippetNeedle = term.needle
                }
            }
            if (!allMatch) continue
            scored.add(Scored(entry, score, matchedIn, snippetNeedle, anyTitleMatch))
        }

        val comparator = Comparator<Scored> { a, b ->
            when {
                a.score != b.score -> b.score.compareTo(a.score)
                a.entry.page.updatedAtMs != b.entry.page.updatedAtMs ->
                    b.entry.page.updatedAtMs.compareTo(a.entry.page.updatedAtMs)
                else -> a.entry.page.title.compareTo(
                    b.entry.page.title,
                    ignoreCase = true,
                )
            }
        }
        val sorted = scored.sortedWith(comparator)

        return sorted.take(cap).map { scoredEntry ->
            val needle = scoredEntry.snippetNeedle
            val snippet = when {
                needle != null ->
                    buildSnippet(scoredEntry.entry.page.content, needle)
                scoredEntry.anyTitleMatch -> scoredEntry.entry.page.title
                else -> ""
            }
            SearchHit(
                scoredEntry.entry.page,
                scoredEntry.score,
                scoredEntry.matchedIn,
                snippet,
            )
        }
    }

    /**
     * Convenience: [index] then [search]. The UI lane should prefer building
     * the index once per pages-list change and calling [search] per
     * (debounced) query.
     */
    fun searchPages(
        pages: List<PageSnapshot>,
        query: String,
        limit: Int = MAX_RESULTS,
    ): List<SearchHit> = search(index(pages), query, limit)

    private data class PreparedTerm(
        val needle: String,
        val scope: Scope,
        val negated: Boolean,
        val foldedNeedle: String,
    )

    private data class TermResult(
        val matches: Boolean,
        val score: Int,
        val field: String,
        val titleMatch: Boolean,
        val snippetBodyMatch: Boolean,
    )

    private data class Scored(
        val entry: IndexedPage,
        val score: Int,
        val matchedIn: String,
        val snippetNeedle: String?,
        val anyTitleMatch: Boolean,
    )

    private fun containsFolded(haystack: String, foldedNeedle: String): Boolean =
        foldedNeedle.isNotEmpty() && haystack.contains(foldedNeedle)

    private fun evaluateTerm(
        entry: IndexedPage,
        term: PreparedTerm,
        wantSnippetBody: Boolean,
    ): TermResult {
        val needle = term.foldedNeedle
        if (needle.isEmpty()) return TermResult(false, 0, "", false, false)
        val scoped = term.scope != Scope.ANY
        val titleMatch = (!scoped || term.scope == Scope.TITLE) &&
            (containsFolded(entry.foldedTitle, needle) ||
                containsFolded(entry.foldedName, needle))
        val tagMatch = (!scoped || term.scope == Scope.TAG) &&
            (entry.foldedTags.any { containsFolded(it, needle) } ||
                entry.foldedHashTags.any { containsFolded(it, needle) })
        val pathMatch = (!scoped || term.scope == Scope.PATH) &&
            (containsFolded(entry.foldedPath, needle) ||
                containsFolded(entry.foldedCollection, needle))
        val bodyMatch = !scoped && containsFolded(entry.foldedBody, needle)
        // A scoped term's body hit never counts toward matching, but feeds
        // snippet selection when wanted (desktop `:738-739` parity).
        val snippetBodyMatch = bodyMatch ||
            (wantSnippetBody && scoped && containsFolded(entry.foldedBody, needle))
        val matches = titleMatch || tagMatch || pathMatch || bodyMatch
        if (!matches) {
            return TermResult(false, 0, "", titleMatch, snippetBodyMatch)
        }
        val (score, field) = when {
            titleMatch -> 40 to "title"
            tagMatch -> 30 to "tag"
            pathMatch -> 20 to "path"
            else -> 10 to "body"
        }
        return TermResult(true, score, field, titleMatch, snippetBodyMatch)
    }

    /**
     * Length-preserving fold mirroring desktop `searchFolded`
     * (`markdownhighlighter.cpp:479-500`): each UTF-16 unit maps to
     * exactly one unit — the first non-mark base of its NFD form for
     * Latin/Greek bases, else the case-folded original — then
     * lowercased and put through the stroke map. Output length equals
     * input length, so offsets in the folded text index the original
     * directly (unlike [fold], whose mark stripping shrinks strings).
     * Surrogate halves are kept as-is; supplementary-pair casing is
     * rescued by the literal fallback in [buildSnippet].
     */
    private fun foldPreserving(text: String): String {
        val out = StringBuilder(text.length)
        for (c in text) out.append(foldPreservingChar(c))
        return out.toString()
    }

    /**
     * NFC by construction + per-Char-unit original ranges; null map =
     * already NFC (identity). Merge probe bounds segmentation error
     * to a miss.
     */
    private fun normalizeWithMap(text: String): Pair<String, List<Pair<Int, Int>>?> {
        val whole = Normalizer.normalize(text, Normalizer.Form.NFC)
        if (whole == text) return text to null
        val bounds = ArrayList<Int>()
        val iter = BreakIterator.getCharacterInstance(Locale.ROOT)
        iter.setText(text)
        var b = iter.first()
        while (b != BreakIterator.DONE) {
            bounds.add(b)
            b = iter.next()
        }
        val out = StringBuilder(text.length)
        val map = ArrayList<Pair<Int, Int>>(text.length)
        var s = 0
        while (s < bounds.size - 1) {
            var e = s + 1
            var seg = text.substring(bounds[s], bounds[e])
            var norm = Normalizer.normalize(seg, Normalizer.Form.NFC)
            while (e < bounds.size - 1) {
                val nextSeg = text.substring(bounds[e], bounds[e + 1])
                val joined = Normalizer.normalize(seg + nextSeg, Normalizer.Form.NFC)
                if (joined == norm + Normalizer.normalize(nextSeg, Normalizer.Form.NFC)) break
                seg += nextSeg
                norm = joined
                e++
            }
            out.append(norm)
            if (norm == seg) {
                for (p in bounds[s] until bounds[e]) map.add(p to p + 1)
            } else {
                for (i in norm.indices) map.add(bounds[s] to bounds[e])
            }
            s = e
        }
        return out.toString() to map
    }

    private fun foldPreservingChar(c: Char): Char {
        // NFD is the identity on ASCII and no stroke letter is ASCII,
        // so the result is just the case-folded char.
        if (c.code < 0x80) return caseFoldChar(c)
        if (c.code in 0xD800..0xDFFF) return c
        val decomposed = Normalizer.normalize(c.toString(), Normalizer.Form.NFD)
        var base: Char? = null
        for (d in decomposed) {
            val type = Character.getType(d.code)
            if (type != Character.NON_SPACING_MARK.toInt() &&
                type != Character.COMBINING_SPACING_MARK.toInt() &&
                type != Character.ENCLOSING_MARK.toInt()
            ) {
                base = d
                break
            }
        }
        val baseChar = base
        val chosen = if (baseChar != null) {
            val script = Character.UnicodeScript.of(baseChar.code)
            if (script == Character.UnicodeScript.LATIN ||
                script == Character.UnicodeScript.GREEK
            ) {
                baseChar
            } else {
                c
            }
        } else {
            c
        }
        val lowered = caseFoldChar(chosen)
        return when (lowered) {
            'ł' -> 'l'
            'đ' -> 'd'
            'ø' -> 'o'
            'ħ' -> 'h'
            'ı' -> 'i'
            else -> lowered
        }
    }

    /** Single-char case-fold (`Locale.ROOT` lowercase, first char if it expands). */
    private fun caseFoldChar(c: Char): Char =
        c.toString().lowercase(Locale.ROOT).firstOrNull() ?: c

    /** Romanian cedilla forms unified to comma-below (ş→ș, ţ→ț). */
    private fun commaBelowChar(c: Char): Char = when (c) {
        '\u015F' -> '\u0219'
        '\u0163' -> '\u021B'
        else -> c
    }

    /**
     * First original index of [needle] in [body] under [foldPreserving]
     * over NFC text, or -1; accented/stroke needle letters must match
     * as written in the normalized body (case-folded, ş/ț unified),
     * mirroring desktop `buildSearchPattern`/`findMatches`; plain
     * letters also match their accented forms.
     */
    private fun findPreservingHit(body: String, needle: String): Int {
        val (normalizedBody, map) = normalizeWithMap(body)
        val normalizedNeedle = Normalizer.normalize(needle, Normalizer.Form.NFC)
        val foldedNeedle = foldPreserving(normalizedNeedle)
        val exact = ArrayList<Pair<Int, Char>>()
        for (i in normalizedNeedle.indices) {
            val caseFolded = caseFoldChar(normalizedNeedle[i])
            if (foldedNeedle[i] != caseFolded) {
                exact.add(i to commaBelowChar(caseFolded))
            }
        }
        val foldedBody = foldPreserving(normalizedBody)
        var from = 0
        while (true) {
            val at = foldedBody.indexOf(foldedNeedle, from)
            if (at < 0) return -1
            var accentsMatch = true
            for ((index, want) in exact) {
                if (commaBelowChar(caseFoldChar(normalizedBody[at + index])) != want) {
                    accentsMatch = false
                    break
                }
            }
            if (accentsMatch) return if (map == null) at else map[at].first
            from = at + 1
        }
    }

    /**
     * One line of body around the needle's first hit in the **original**
     * content, ellipsised when long: <= 160 chars verbatim (trimmed),
     * else `"..."` + a 160-char window starting 60 chars before the hit
     * (clamped) + `"..."`. The hit is found by a left-to-right scan of
     * the NFC-normalized folded body for the folded needle (see
     * [normalizeWithMap] / [findPreservingHit]), mapped back to an
     * original offset, so cross-form fold-only hits snippet the
     * original line. Only when that scan finds
     * nothing does it fall back to a literal case-insensitive scan,
     * which rescues exotic fold mismatches the preserving fold does
     * not model (e.g. final-sigma or supplementary-pair casing) while
     * preserving the previous behaviour there.
     */
    private fun buildSnippet(body: String, needle: String): String {
        if (needle.isEmpty() || body.isEmpty()) return ""
        var at = findPreservingHit(body, needle)
        if (at < 0) at = body.indexOf(needle, ignoreCase = true)
        if (at < 0) return ""
        val lineStart = body.lastIndexOf('\n', at) + 1
        var lineEnd = body.indexOf('\n', at)
        if (lineEnd < 0) lineEnd = body.length
        val rawLine = body.substring(lineStart, lineEnd)
        val line = rawLine.trim()
        if (line.length <= 160) return line
        var leading = 0
        while (leading < rawLine.length && rawLine[leading].isWhitespace()) ++leading
        val hit = (at - lineStart - leading).coerceIn(0, line.length - 1)
        val from = (hit - 60).coerceIn(0, line.length - 160)
        return "..." + line.substring(from, from + 160).trim() + "..."
    }
}
