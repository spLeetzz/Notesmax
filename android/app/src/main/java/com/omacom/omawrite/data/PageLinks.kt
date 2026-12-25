package com.omacom.omawrite.data

import java.util.Locale

/**
 * Local backlinks / outgoing-link resolution over a snapshot of pages,
 * calquing desktop `VaultManager::resolveLinkTarget` +
 * `rebuildLinkIndexes` (`src/vaultmanager.cpp:961-1152`; packet S11
 * §1.4/§4.2). Pure logic: no Android imports (the only Android-file type
 * touched is the plain `NotePage` data class), so it is JVM-unit-testable.
 *
 * Extraction lives in [MarkdownScan] (landed B60 slice):
 * [extractTargets] is the single fence-strip + `extractLinkTargets`
 * composition used here, so a future `MarkdownScan` API change lands in
 * exactly one place in this file. Aliases (`[[Target|Alias]]`) and
 * `#heading` suffixes are stripped there; [resolve] itself mirrors
 * desktop `resolveLinkTarget`, which strips anchors/queries via
 * `cleanLinkTarget` but does not strip `|alias` (extraction already has).
 *
 * Resolution precedence for one raw target (all case-insensitive, the
 * `.md` suffix optional in every form):
 * 0. `file:`/absolute targets only: unique segment-boundary suffix match.
 *    The cleaned target (see step 1) is checked against indexed paths: a
 *    path counts when the target equals it or ends with `"/" + path`
 *    (full or no-extension form). Exactly one distinct indexed path ->
 *    that page. Zero or multiple distinct matches fall through to steps
 *    1-4 unchanged. This estimates desktop's `vaultAbs` strip (below);
 *    relative targets never enter this step.
 * 1. Vault-relative path: `Collection/Name(.md)` as written.
 * 2. Source page's collection + target as a full path
 *    (`Collection/Target`, `.`/`..` collapsed across the boundary, so
 *    `../Ideas/Beta` from `Inbox/…` resolves to `Ideas/Beta.md`).
 * 3. Bare name (target without `/`) inside the source collection.
 * 4. Same-named page anywhere (Obsidian rule) by file-name-without-`.md`;
 *    this step applies even to slashed targets, using their basename.
 *
 * Duplicate basenames: maps are first-wins in snapshot order, exactly
 * like desktop's hash indexes — with the precedence above doing the real
 * work. A bare `[[Note]]` from a page in `Inbox` picks `Inbox/Note.md`
 * over an earlier-listed `Ideas/Note.md` (step 2/3 beat step 4); only
 * when the source collection has no such page does first-in-list win.
 * For `file:`/absolute targets step 0 beats both (a unique trailing
 * `Collection/Name.md` suffix picks its collection over first-wins).
 * Steps 1-4 have no uniqueness gate (desktop's `baseUnique` rule gates
 * rename rewriting, not lookup); step-0 uniqueness only decides whether
 * the suffix shortcut applies, falling through when it does not.
 * Desktop's single unified
 * path map (full-path and no-extension keys in one map) is split here
 * into [LinkIndex.byPathLower] / [LinkIndex.byPathNoExtLower]; for
 * `.md`-only vault paths the two are observably equivalent.
 *
 * Self-links resolve normally (steps 0-4 return the page's own path) and
 * are excluded only where desktop excludes them: [outgoingFor] and the
 * backlink index drop them, [outgoingTargetsFor] keeps them resolved.
 *
 * Deliberate divergences from desktop (packet-sanctioned):
 * - No filesystem `vaultAbs` prefix handling. Desktop strips a known
 *   `vaultAbs + "/"` prefix (after `QUrl.toLocalFile()` for `file:`)
 *   and runs steps 1-4 on the remainder. The phone has no vault root,
 *   so step 0 infers the remainder instead: for `file:` targets (scheme
 *   stripped textually, no URL/host validation) and absolute targets
 *   (leading `/`), a unique segment-boundary suffix match resolves
 *   (`file:///vault/Ideas/Beta.md` -> `Ideas/Beta.md` even when
 *   `Inbox/Beta.md` is listed first, as desktop with `vaultAbs=/vault`
 *   would). Percent-decoding, `.`/`..` collapse and anchor/query cuts
 *   are inherited from `cleanLinkTarget` before matching. When the
 *   suffix is absent or ambiguous — multiple distinct indexed paths
 *   are segment suffixes, e.g. `Ideas/Page.md` and
 *   `vault/Ideas/Page.md` for `file:///vault/Ideas/Page.md` — step 0
 *   falls through to steps 1-4 on the cleaned target, which can then
 *   hit the literal `vault/...` path at step 1 or the basename
 *   first-wins at step 4, where desktop-with-known-`vaultAbs` would
 *   have stripped to `Ideas/Page.md` and hit it at step 1. Extraction
 *   already keeps web (`scheme://`, except `file:`) destinations out.
 * - Query entry points take canonical `Collection/Name.md` paths
 *   (exact, then case-insensitive, then extension-less), not desktop
 *   `findEntryForPath`'s bare-name/URL forms. Unknown path → empty.
 * - List order is snapshot input order (`listPages()` order on device:
 *   conflicts first, then `updatedAtMs` desc); desktop index order
 *   differs. Membership is identical; ordering within backlink lists is
 *   the cosmetic divergence packet §4.2 documents.
 * - Input pages are assumed to have unique exact paths (DB primary key)
 *   with `collection` consistent with `path`. If a duplicate exact path
 *   slipped in, name/path maps stay first-wins and per-source maps are
 *   last-wins for that path; nothing here relies on it.
 *
 * UI lane entry points (already wired in `OmawriteApp`):
 * `build(pages)` once per pages-list change on a background dispatcher,
 * `extractAndResolve(page, liveEditorText, index)` for the open page's
 * outgoing rows, `backlinksFor(page.path, index)` for backlink rows.
 * [backlinkPathsFor] / [outgoingPathsFor] give plain path lists when
 * the caller only needs `Collection/Name.md` strings.
 */
object PageLinks {

    /**
     * One extracted target and where it resolved. [resolvedPath] is the
     * canonical `Collection/Name.md` of the matched page, or null when
     * unresolved. Self-links are kept here with their own path resolved
     * (desktop `outgoingLinkTargetsFor` parity); filtering happens in
     * [outgoingFor] / the backlink index.
     */
    data class ResolvedLink(
        val target: String,
        val resolvedPath: String?,
    ) {
        val resolved: Boolean get() = resolvedPath != null
    }

    /**
     * Immutable snapshot index over one `pages` list. [pages] keeps
     * input order (backlink lists follow it); the four `by…` maps are
     * first-wins in that order. [rawTargetsBySource] caches each page's
     * extracted targets so structural updates can re-resolve every page
     * with map lookups instead of re-scanning every page's content.
     * [backlinkSources] maps a target path to its distinct, non-self
     * source pages in [pages] order; absent key means no backlinks.
     */
    class LinkIndex(
        val pages: List<NotePage>,
        val byPathLower: Map<String, NotePage>,
        val byPathNoExtLower: Map<String, NotePage>,
        val byNameNoExtLower: Map<String, NotePage>,
        val byCollectionNameLower: Map<String, NotePage>,
        val rawTargetsBySource: Map<String, List<String>>,
        val resolvedBySource: Map<String, List<ResolvedLink>>,
        val backlinkSources: Map<String, List<NotePage>>,
    )

    /** Raw targets in [content]: fence-stripped, deduped case-insensitively, first-mention order. */
    fun extractTargets(content: String): List<String> =
        MarkdownScan.extractLinkTargets(MarkdownScan.stripFencedCodeBlocks(content))

    /** Full build: extract every page's links, then resolve/index them all. */
    fun build(pages: List<NotePage>): LinkIndex {
        val rawBySource = LinkedHashMap<String, List<String>>()
        for (page in pages) {
            rawBySource[page.path] = extractTargets(page.content)
        }
        return assemble(pages, rawBySource)
    }

    /**
     * Resolves one raw target against [index] using the precedence in
     * the class KDoc. [source] supplies only its collection (steps 2-3);
     * pass null for source-less resolution (steps 0, 1 and 4 only), e.g.
     * desktop `resolveWikilink(target, "")`.
     */
    fun resolve(rawTarget: String, source: NotePage?, index: LinkIndex): String? =
        resolveAgainst(
            rawTarget,
            source?.collection,
            index.byPathLower,
            index.byPathNoExtLower,
            index.byCollectionNameLower,
            index.byNameNoExtLower,
        )

    /**
     * Extracts [liveContent] (the open editor's current text, not the
     * snapshot's saved content) and resolves each target against
     * [index] with [source] as the linking page. Includes unresolved
     * targets (`resolvedPath == null`) and self-links, in extraction
     * (first-mention) order.
     */
    fun extractAndResolve(
        source: NotePage,
        liveContent: String,
        index: LinkIndex,
    ): List<ResolvedLink> =
        extractTargets(liveContent).map { raw ->
            ResolvedLink(raw, resolve(raw, source, index))
        }

    /**
     * Source pages linking to [path]: distinct, non-self, in snapshot
     * ([LinkIndex.pages]) order. [path] may be exact, differently-cased,
     * or extension-less; unknown paths yield an empty list.
     */
    fun backlinksFor(path: String, index: LinkIndex): List<NotePage> {
        val canonical = canonicalPath(path, index) ?: return emptyList()
        return index.backlinkSources[canonical]?.toList() ?: emptyList()
    }

    /** [backlinksFor] as plain source paths, same order. */
    fun backlinkPathsFor(path: String, index: LinkIndex): List<String> =
        backlinksFor(path, index).map { it.path }

    /**
     * Every raw target of the page at [path] with its resolution
     * (unresolved → `resolvedPath == null`, self-links resolved to the
     * page itself), in first-mention order. Unknown path → empty.
     */
    fun outgoingTargetsFor(path: String, index: LinkIndex): List<ResolvedLink> {
        val canonical = canonicalPath(path, index) ?: return emptyList()
        return index.resolvedBySource[canonical]?.toList() ?: emptyList()
    }

    /**
     * Distinct resolved, non-self targets of the page at [path], in
     * first-mention order. Unresolved targets are omitted here (see
     * [outgoingTargetsFor] for those). Unknown path → empty.
     */
    fun outgoingFor(path: String, index: LinkIndex): List<NotePage> {
        val canonical = canonicalPath(path, index) ?: return emptyList()
        val seen = HashSet<String>()
        val out = ArrayList<NotePage>()
        for (link in index.resolvedBySource[canonical].orEmpty()) {
            val resolved = link.resolvedPath ?: continue
            if (resolved == canonical || !seen.add(resolved)) continue
            index.byPathLower[resolved.lowercase(Locale.ROOT)]?.let { out.add(it) }
        }
        return out
    }

    /** [outgoingFor] as plain target paths, same order. */
    fun outgoingPathsFor(path: String, index: LinkIndex): List<String> =
        outgoingFor(path, index).map { it.path }

    /**
     * Incremental update for one changed page; the receiver index is
     * not mutated.
     *
     * Content-only change (same exact path and collection already in
     * the index — the editor-save case): only this page is re-extracted
     * and re-resolved, its old distinct targets are subtracted from the
     * backlink index and its new ones inserted at snapshot-order
     * position, mirroring desktop `ensureIndexFresh` in-place
     * maintenance (`vaultmanager.cpp:388-435`). The path maps keep the
     * same keys; only a map value pointing at this page is refreshed to
     * the new snapshot. Other pages cannot be affected: their content
     * and the path set are unchanged.
     *
     * Structural change (path absent, or same path with a different
     * collection): the changed page is appended (or replaced in place)
     * and every page is re-resolved — a new page can steal existing
     * resolutions (e.g. `Inbox/Note.md` arriving makes `[[Note]]` from
     * an Inbox page resolve there instead of bare-anywhere). Extraction
     * is still reused for unchanged pages from
     * [LinkIndex.rawTargetsBySource], so this costs map lookups, not a
     * full content re-scan; desktop falls back to a full rebuild here
     * (and on deletions), and so does [removePage].
     */
    fun updatePage(index: LinkIndex, changed: NotePage): LinkIndex {
        val position = index.pages.indexOfFirst { it.path == changed.path }
        if (position < 0) {
            val newRaw = LinkedHashMap(index.rawTargetsBySource)
            newRaw[changed.path] = extractTargets(changed.content)
            return assemble(index.pages + changed, newRaw)
        }
        if (index.pages[position].collection != changed.collection) {
            val newPages = index.pages.toMutableList().also { it[position] = changed }
            val newRaw = LinkedHashMap(index.rawTargetsBySource)
            newRaw[changed.path] = extractTargets(changed.content)
            return assemble(newPages, newRaw)
        }

        val newRawTargets = extractTargets(changed.content)
        val newResolved = newRawTargets.map { raw ->
            ResolvedLink(raw, resolve(raw, changed, index))
        }
        val newPages = index.pages.toMutableList().also { it[position] = changed }

        val positionByPath = HashMap<String, Int>()
        newPages.forEachIndexed { i, page ->
            if (!positionByPath.containsKey(page.path)) positionByPath[page.path] = i
        }
        val newBacklinks = LinkedHashMap<String, MutableList<NotePage>>()
        for ((target, sources) in index.backlinkSources) {
            newBacklinks[target] = sources.toMutableList()
        }
        for (target in distinctNonSelfResolvedPaths(
            index.resolvedBySource[changed.path].orEmpty(),
            changed.path,
        )) {
            val sources = newBacklinks[target] ?: continue
            val at = sources.indexOfFirst { it.path == changed.path }
            if (at >= 0) sources.removeAt(at)
            if (sources.isEmpty()) newBacklinks.remove(target)
        }
        for (target in distinctNonSelfResolvedPaths(newResolved, changed.path)) {
            val sources = newBacklinks.getOrPut(target) { ArrayList<NotePage>() }
            var at = sources.size
            for (i in sources.indices) {
                val otherPosition = positionByPath[sources[i].path]
                if (otherPosition != null && otherPosition > position) {
                    at = i
                    break
                }
            }
            sources.add(at, changed)
        }
        val backlinkSources = LinkedHashMap<String, List<NotePage>>()
        for ((target, sources) in newBacklinks) {
            backlinkSources[target] = sources.toList()
        }

        val newRawBySource = LinkedHashMap(index.rawTargetsBySource).also {
            it[changed.path] = newRawTargets
        }
        val newResolvedBySource = LinkedHashMap(index.resolvedBySource).also {
            it[changed.path] = newResolved
        }
        return LinkIndex(
            pages = newPages,
            byPathLower = withPageReplaced(index.byPathLower, changed),
            byPathNoExtLower = withPageReplaced(index.byPathNoExtLower, changed),
            byNameNoExtLower = withPageReplaced(index.byNameNoExtLower, changed),
            byCollectionNameLower = withPageReplaced(index.byCollectionNameLower, changed),
            rawTargetsBySource = newRawBySource,
            resolvedBySource = newResolvedBySource,
            backlinkSources = backlinkSources,
        )
    }

    /**
     * Removes the page at exact [path] and re-resolves the rest from
     * cached raw targets (see [updatePage] on why structural changes
     * re-resolve everything: removing `Inbox/Note.md` can send `[[Note]]`
     * back to the bare-anywhere winner). Unknown path returns [index]
     * unchanged (same instance).
     */
    fun removePage(index: LinkIndex, path: String): LinkIndex {
        if (index.pages.none { it.path == path }) return index
        val newPages = index.pages.filter { it.path != path }
        val newRaw = LinkedHashMap(index.rawTargetsBySource)
        newRaw.remove(path)
        return assemble(newPages, newRaw)
    }

    /**
     * Incremental update of a built [index] against a fresh [pages] list:
     * removed paths are dropped, changed pages updated via [updatePage]
     * (content-only changes re-extract just that page), and new pages added
     * via [updatePage]. Unchanged pages keep their cached raw targets, so
     * a single-page edit never re-scans the rest of the vault's content.
     */
    fun applyDiff(index: LinkIndex, pages: List<NotePage>): LinkIndex {
        val incomingByPath = HashMap<String, NotePage>(pages.size * 2)
        for (page in pages) incomingByPath[page.path] = page
        val existingByPath = HashMap<String, NotePage>(index.pages.size * 2)
        for (page in index.pages) existingByPath[page.path] = page
        var out = index
        for (page in index.pages) {
            if (!incomingByPath.containsKey(page.path)) out = removePage(out, page.path)
        }
        for (page in pages) {
            val existing = existingByPath[page.path]
            if (existing == null || existing != page) out = updatePage(out, page)
        }
        return out
    }

    private fun assemble(
        pages: List<NotePage>,
        rawBySource: Map<String, List<String>>,
    ): LinkIndex {
        val byPathLower = LinkedHashMap<String, NotePage>()
        val byPathNoExtLower = LinkedHashMap<String, NotePage>()
        val byNameNoExtLower = LinkedHashMap<String, NotePage>()
        val byCollectionNameLower = LinkedHashMap<String, NotePage>()
        val root = Locale.ROOT
        for (page in pages) {
            putIfAbsent(byPathLower, page.path.lowercase(root), page)
            putIfAbsent(
                byPathNoExtLower,
                withoutMdSuffix(page.path).lowercase(root),
                page,
            )
            val nameNoExtLower = withoutMdSuffix(fileNameOf(page.path)).lowercase(root)
            if (nameNoExtLower.isNotEmpty()) {
                putIfAbsent(byNameNoExtLower, nameNoExtLower, page)
            }
            putIfAbsent(
                byCollectionNameLower,
                page.collection.lowercase(root) + "/" + nameNoExtLower,
                page,
            )
        }

        val storedRaw = LinkedHashMap<String, List<String>>()
        val resolvedBySource = LinkedHashMap<String, List<ResolvedLink>>()
        for (page in pages) {
            val raws = rawBySource[page.path].orEmpty()
            storedRaw[page.path] = raws
            resolvedBySource[page.path] = raws.map { raw ->
                ResolvedLink(
                    raw,
                    resolveAgainst(
                        raw,
                        page.collection,
                        byPathLower,
                        byPathNoExtLower,
                        byCollectionNameLower,
                        byNameNoExtLower,
                    ),
                )
            }
        }

        val backlinkMutable = LinkedHashMap<String, MutableList<NotePage>>()
        for (page in pages) {
            for (target in distinctNonSelfResolvedPaths(
                resolvedBySource[page.path].orEmpty(),
                page.path,
            )) {
                backlinkMutable.getOrPut(target) { ArrayList<NotePage>() }.add(page)
            }
        }
        val backlinkSources = LinkedHashMap<String, List<NotePage>>()
        for ((target, sources) in backlinkMutable) {
            backlinkSources[target] = sources.toList()
        }

        return LinkIndex(
            pages = pages.toList(),
            byPathLower = byPathLower,
            byPathNoExtLower = byPathNoExtLower,
            byNameNoExtLower = byNameNoExtLower,
            byCollectionNameLower = byCollectionNameLower,
            rawTargetsBySource = storedRaw,
            resolvedBySource = resolvedBySource,
            backlinkSources = backlinkSources,
        )
    }

    private fun resolveAgainst(
        rawTarget: String,
        sourceCollection: String?,
        byPathLower: Map<String, NotePage>,
        byPathNoExtLower: Map<String, NotePage>,
        byCollectionNameLower: Map<String, NotePage>,
        byNameNoExtLower: Map<String, NotePage>,
    ): String? {
        var raw = rawTarget.trim()
        val isFileScheme = raw.startsWith("file:", ignoreCase = true)
        if (isFileScheme) {
            raw = raw.substring("file:".length)
        }
        // Step-0 gate, captured before cleaning strips any leading `/`.
        val isAbsolutePath = raw.startsWith("/")
        val target = MarkdownScan.cleanLinkTarget(raw)
        if (target.isEmpty()) return null
        val root = Locale.ROOT
        val targetLower = target.lowercase(root)
        val targetNoExtLower = withoutMdSuffix(target).lowercase(root)
        val targetBaseLower = withoutMdSuffix(fileNameOf(target)).lowercase(root)

        // Step 0 (`file:`/absolute only): a unique segment-boundary suffix
        // match stands in for desktop's known-`vaultAbs` strip. Absent or
        // ambiguous suffixes fall through to steps 1-4 unchanged.
        if (isFileScheme || isAbsolutePath) {
            uniqueSuffixPath(targetLower, targetNoExtLower, byPathLower)?.let { return it.path }
        }

        byPathLower[targetLower]?.let { return it.path }
        byPathLower[targetNoExtLower + ".md"]?.let { return it.path }
        byPathNoExtLower[targetNoExtLower]?.let { return it.path }

        if (!sourceCollection.isNullOrEmpty()) {
            val inCollectionLower = withoutMdSuffix(
                MarkdownScan.cleanLinkTarget(sourceCollection + "/" + target),
            ).lowercase(root)
            byPathNoExtLower[inCollectionLower]?.let { return it.path }
            if (!target.contains('/')) {
                val key = sourceCollection.lowercase(root) + "/" + targetBaseLower
                byCollectionNameLower[key]?.let { return it.path }
            }
        }

        byNameNoExtLower[targetBaseLower]?.let { return it.path }
        return null
    }

    /**
     * Step-0 suffix match over the cleaned target. Both haystacks carry a
     * leading `/`, so an indexed path matches by equality or by
     * `"/" + path` at a segment boundary, in full or no-extension form
     * (the `.md`-optional rule). Candidates are the distinct indexed
     * paths in [byPathLower] (first-wins, snapshot order); a page
     * matching in both forms counts once. Returns the sole candidate's
     * page, or null when there are none or several distinct candidates
     * (the caller then falls through to the existing precedence).
     */
    private fun uniqueSuffixPath(
        targetLower: String,
        targetNoExtLower: String,
        byPathLower: Map<String, NotePage>,
    ): NotePage? {
        val haystackLower = "/$targetLower"
        val haystackNoExtLower = "/$targetNoExtLower"
        var unique: NotePage? = null
        for ((pathLower, page) in byPathLower) {
            val matches = haystackLower.endsWith("/$pathLower") ||
                haystackNoExtLower.endsWith("/${withoutMdSuffix(pathLower)}")
            if (!matches) continue
            if (unique != null && unique.path != page.path) return null
            unique = page
        }
        return unique
    }

    private fun canonicalPath(path: String, index: LinkIndex): String? {
        index.pages.firstOrNull { it.path == path }?.let { return it.path }
        val root = Locale.ROOT
        index.byPathLower[path.lowercase(root)]?.let { return it.path }
        index.byPathNoExtLower[withoutMdSuffix(path).lowercase(root)]?.let { return it.path }
        return null
    }

    private fun distinctNonSelfResolvedPaths(
        links: List<ResolvedLink>,
        selfPath: String,
    ): List<String> {
        val seen = HashSet<String>()
        val out = ArrayList<String>()
        for (link in links) {
            val resolved = link.resolvedPath ?: continue
            if (resolved != selfPath && seen.add(resolved)) out.add(resolved)
        }
        return out
    }

    private fun withPageReplaced(
        map: Map<String, NotePage>,
        changed: NotePage,
    ): Map<String, NotePage> {
        val copy = LinkedHashMap<String, NotePage>()
        for ((key, value) in map) {
            copy[key] = if (value.path == changed.path) changed else value
        }
        return copy
    }

    private fun putIfAbsent(
        map: MutableMap<String, NotePage>,
        key: String,
        value: NotePage,
    ) {
        if (!map.containsKey(key)) map[key] = value
    }

    private fun fileNameOf(path: String): String = path.substringAfterLast('/')

    private fun withoutMdSuffix(path: String): String =
        if (path.endsWith(".md", ignoreCase = true)) {
            path.substring(0, path.length - 3)
        } else {
            path
        }
}
