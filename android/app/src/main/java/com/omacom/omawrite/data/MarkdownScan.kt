package com.omacom.omawrite.data

import java.io.ByteArrayOutputStream
import java.util.Locale

/**
 * Pure-Kotlin calques of the desktop vault scanner
 * (`src/vaultmanager.cpp`, anonymous namespace). No Android imports, so this
 * is JVM-unit-testable.
 *
 * Contract mirrors desktop call sites: [extractTags] and
 * [extractLinkTargets] take **fence-stripped** text (pass the result of
 * [stripFencedCodeBlocks]); they do not strip fences themselves. Full-text
 * search still reads the raw body — only tags/links are read from the
 * stripped text, so code samples never mint tags or links. Inline code spans
 * are not stripped: a `#tag` inside backticks on a prose line still counts
 * whenever it satisfies the preceding-character rule below (desktop parity,
 * `vaultmanager.cpp:80-86`).
 */
object MarkdownScan {

    /**
     * Text with fenced code blocks removed, fence lines included. Line-based:
     * a fence opens on a line whose trimmed form starts with a run of >= 3
     * backticks or tildes, and closes on a line starting (after trim) with at
     * least as many of the same marker. Kept lines retain their original
     * spelling, including indentation.
     */
    fun stripFencedCodeBlocks(text: String): String {
        val kept = ArrayList<String>()
        var fenceMarker = '\u0000'
        var fenceLength = 0
        var inFence = false
        for (line in text.split('\n')) {
            val trimmed = line.trim()
            val first = if (trimmed.isEmpty()) '\u0000' else trimmed[0]
            var run = 0
            while (run < trimmed.length && trimmed[run] == first) ++run
            val fenceLine = (first == '`' || first == '~') && run >= 3
            if (!inFence) {
                if (fenceLine) {
                    fenceMarker = first
                    fenceLength = run
                    inFence = true
                    continue
                }
                kept.add(line)
            } else if (fenceLine && first == fenceMarker && run >= fenceLength) {
                fenceMarker = '\u0000'
                fenceLength = 0
                inFence = false
            }
            // Inside a fence (including non-closing fence-like lines): dropped.
        }
        return kept.joinToString("\n")
    }

    /**
     * `#tags` in already fence-stripped text. A tag starts at a `#` that
     * begins the text or follows whitespace and is followed by a letter,
     * digit or `_`, and continues over letters, digits and `_`, `-` and `/`,
     * and combining marks — BMP and supplementary-plane alike, so an
     * NFD-accented or astrally-marked tag is not truncated at the mark.
     * Trailing `-` and `/` are not part of the tag. So `## Heading` mints
     * nothing (the second `#` does not follow whitespace), a URL fragment
     * `page.md#section` mints nothing, and a heading line's own trailing
     * `#tag` counts like any other text. Tags are deduped case-insensitively,
     * keeping the first casing seen. Returned tags are without the `#`.
     */
    fun extractTags(strippedText: String): List<String> {
        val tags = ArrayList<String>()
        val seenLower = HashSet<String>()
        var i = 0
        while (i < strippedText.length) {
            val c = strippedText[i]
            if (c != '#' || (i > 0 && !strippedText[i - 1].isWhitespace())) {
                ++i
                continue
            }
            var end = i + 1
            if (end >= strippedText.length || !isTagStart(strippedText[end])) {
                ++i
                continue
            }
            while (end < strippedText.length) {
                val c = strippedText[end]
                if (isTagChar(c)) {
                    ++end
                    continue
                }
                // Supplementary-plane combining mark (one surrogate pair):
                // decode it as a code point, continue only for marks.
                if (c.isHighSurrogate() && end + 1 < strippedText.length &&
                    strippedText[end + 1].isLowSurrogate()) {
                    val type = Character.getType(
                        Character.codePointAt(strippedText, end))
                    if (type == Character.NON_SPACING_MARK.toInt() ||
                        type == Character.COMBINING_SPACING_MARK.toInt() ||
                        type == Character.ENCLOSING_MARK.toInt()) {
                        end += 2
                        continue
                    }
                }
                break
            }
            while (end > i + 1 &&
                (strippedText[end - 1] == '-' || strippedText[end - 1] == '/')
            ) {
                --end
            }
            val tag = strippedText.substring(i + 1, end)
            if (tag.isNotEmpty() && seenLower.add(tag.lowercase(Locale.ROOT))) {
                tags.add(tag)
            }
            i = end
        }
        return tags
    }

    private fun isTagStart(c: Char): Boolean = c.isLetterOrDigit() || c == '_'

    private fun isTagChar(c: Char): Boolean =
        isTagStart(c) || c == '-' || c == '/' || isCombiningMark(c)

    private fun isCombiningMark(c: Char): Boolean {
        if (c.code <= 127) return false
        val type = Character.getType(c)
        return type == Character.NON_SPACING_MARK.toInt() ||
            type == Character.COMBINING_SPACING_MARK.toInt() ||
            type == Character.ENCLOSING_MARK.toInt()
    }

    /**
     * Raw link targets in fence-stripped text: `[[Target]]` and
     * `[[Target|Alias]]` wiki links (a `#heading` suffix is dropped during
     * extraction, per the wiki pattern) and markdown links whose destination
     * ends in `.md`. Targets keep the spelling from the page; resolution to
     * vault pages happens elsewhere. Deduped case-insensitively, in
     * first-mention (document offset) order.
     *
     * Markdown destinations: `<...>` is unwrapped, a `scheme://` destination
     * is skipped as a web link except `file:`, and the destination is cut at
     * `#` or `?` before the `.md` (case-insensitive) check.
     */
    fun extractLinkTargets(strippedText: String): List<String> {
        val found = ArrayList<Pair<Int, String>>()

        for (match in WIKI_LINK.findAll(strippedText)) {
            found.add(match.range.first to match.groupValues[1])
        }
        for (match in MARKDOWN_LINK.findAll(strippedText)) {
            var destination = match.groupValues[1].trim()
            if (destination.startsWith("<") && destination.endsWith(">")) {
                destination = destination.substring(1, destination.length - 1).trim()
            }
            val schemeAt = destination.indexOf("://")
            if (schemeAt > 0 &&
                !destination.startsWith("file:", ignoreCase = true)
            ) {
                continue // A web link, whatever its path ends in.
            }
            val anchorAt = destination.indexOf('#')
            val queryAt = destination.indexOf('?')
            var cut = destination.length
            if (anchorAt >= 0) cut = minOf(cut, anchorAt)
            if (queryAt >= 0) cut = minOf(cut, queryAt)
            destination = destination.substring(0, cut)
            if (destination.endsWith(".md", ignoreCase = true)) {
                found.add(match.range.first to destination)
            }
        }

        found.sortBy { it.first }
        val targets = ArrayList<String>()
        val seenLower = HashSet<String>()
        for (item in found) {
            val target = item.second.trim()
            if (target.isNotEmpty() && seenLower.add(target.lowercase(Locale.ROOT))) {
                targets.add(target)
            }
        }
        return targets
    }

    private val WIKI_LINK = Regex("\\[\\[\\s*([^\\]|#]+?)(?:#[^\\]|]*)?(?:\\|[^\\]]*)?]]")
    private val MARKDOWN_LINK =
        Regex("!?\\[[^\\]]*]\\(\\s*(<[^>\\n]+>|[^\\s)]+)(?:\\s+[\"'][^\"']*[\"'])?\\s*\\)")

    /**
     * A link target as a vault-relative candidate: trimmed, unwrapped from
     * `<>`, anchor and query dropped, percent-decoded, leading `/` removed
     * and `.`/`..` segments collapsed (empty segments dropped too). The `.md`
     * suffix is kept; matching tries both spellings. A target that is only
     * `.` segments collapses to `""`.
     *
     * Percent-decoding is hand-rolled: `URLDecoder` is form-encoding (`+`
     * would become a space) and `android.net.Uri.decode` is stubbed in JVM
     * tests. Valid `%XX` bytes are decoded as UTF-8; anything else (including
     * a lone `%` and literal `+`) is kept as written.
     */
    fun cleanLinkTarget(raw: String): String {
        var target = raw.trim()
        if (target.startsWith("<") && target.endsWith(">")) {
            target = target.substring(1, target.length - 1).trim()
        }
        val anchorAt = target.indexOf('#')
        val queryAt = target.indexOf('?')
        var cut = target.length
        if (anchorAt >= 0) cut = minOf(cut, anchorAt)
        if (queryAt >= 0) cut = minOf(cut, queryAt)
        target = target.substring(0, cut)
        if (target.contains('%')) {
            target = percentDecodeUtf8(target)
        }
        while (target.startsWith("/")) {
            target = target.substring(1)
        }
        if (target.isEmpty()) return target
        val stack = ArrayList<String>()
        for (segment in target.split('/')) {
            when {
                segment.isEmpty() || segment == "." -> Unit
                segment == ".." -> {
                    if (stack.isNotEmpty() && stack.last() != "..") {
                        stack.removeAt(stack.size - 1)
                    } else {
                        stack.add(segment)
                    }
                }
                else -> stack.add(segment)
            }
        }
        return stack.joinToString("/")
    }

    private fun percentDecodeUtf8(text: String): String {
        val bytes = ByteArrayOutputStream(text.length)
        val literal = StringBuilder()
        fun flushLiteral() {
            if (literal.isNotEmpty()) {
                bytes.write(literal.toString().toByteArray(Charsets.UTF_8))
                literal.setLength(0)
            }
        }
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '%' && i + 2 < text.length) {
                val hi = hexValue(text[i + 1])
                val lo = hexValue(text[i + 2])
                if (hi >= 0 && lo >= 0) {
                    flushLiteral()
                    bytes.write((hi shl 4) or lo)
                    i += 3
                    continue
                }
            }
            literal.append(c)
            ++i
        }
        flushLiteral()
        return String(bytes.toByteArray(), Charsets.UTF_8)
    }

    private fun hexValue(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }

    /**
     * Desktop title rule (`titleFromText`): the first `# ` heading among the
     * first 12 lines, else the file name without a trailing `.md`
     * (case-insensitive). Note this is desktop parity only — Android's stored
     * `NotePage.title` is derived by scanning the whole content
     * (`OmawriteDb.extractTitle`) and search uses the stored title as-is;
     * do not re-derive it with this function for search.
     */
    fun extractTitle(content: String, fileName: String): String {
        for (line in content.split('\n').take(12)) {
            val trimmed = line.trim()
            if (trimmed.startsWith("# ")) {
                val heading = trimmed.substring(2).trim()
                if (heading.isNotEmpty()) return heading
            }
        }
        return if (fileName.endsWith(".md", ignoreCase = true)) {
            fileName.substring(0, fileName.length - 3)
        } else {
            fileName
        }
    }
}
