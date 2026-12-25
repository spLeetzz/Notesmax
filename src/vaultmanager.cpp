#include "vaultmanager.h"

#include "markdownhighlighter.h"

#include <QDateTime>
#include <QDir>
#include <QFile>
#include <QFileInfo>
#include <QJsonArray>
#include <QJsonDocument>
#include <QJsonObject>
#include <QCoreApplication>
#include <QCryptographicHash>
#include <QNetworkReply>
#include <QNetworkRequest>
#include <QRegularExpression>
#include <QSaveFile>
#include <QSet>
#include <QStandardPaths>
#include <QTextStream>
#include <QVariantMap>
#include <algorithm>

namespace {

constexpr int localSyncTimeoutMs = 4000;

// Page-path segment cap, parity with the sync daemon's MAX_SEGMENTS
// (sync-daemon/server.ts normalizePagePath + walk): collection + up to
// 6 folders + file. Deeper pages are excluded from the desktop scan
// exactly as the daemon walk stops descending, so both sides index the
// same page set. (C82 coordination.)
constexpr int kMaxPageSegments = 8;

QString defaultVaultDirectory(bool *migrated) {
    QString env = qEnvironmentVariable("NOTESMEX_VAULT_DIR").trimmed();
    if (env.isEmpty())
        env = qEnvironmentVariable("NOTESMAX_VAULT_DIR").trimmed();
    if (env.isEmpty())
        env = qEnvironmentVariable("OMAWRITE_VAULT_DIR").trimmed();
    if (!env.isEmpty())
        return QDir::cleanPath(env);
    QString docs = QStandardPaths::writableLocation(QStandardPaths::DocumentsLocation);
    if (docs.isEmpty())
        docs = QDir::homePath();
    const QString current = QDir(docs).filePath(QStringLiteral("notesmex"));
    const bool existed = QDir(current).exists();
    const QString resolved = VaultManager::resolveVaultDirectory(docs);
    if (migrated)
        *migrated = !existed && resolved == current;
    return resolved;
}

// Reads a page as UTF-8 text with LF endings, the same normalisation the
// editor applies on open. Returns false (and an empty text) when the file
// cannot be read; callers keep the page with a filename-derived title.
bool loadPageText(const QString &filePath, QString &text) {
    QFile file(filePath);
    if (!file.open(QIODevice::ReadOnly)) {
        text.clear();
        return false;
    }
    text = QString::fromUtf8(file.readAll());
    if (text.contains(QLatin1Char('\r'))) {
        text.replace(QStringLiteral("\r\n"), QStringLiteral("\n"));
        text.replace(QLatin1Char('\r'), QLatin1Char('\n'));
    }
    return true;
}

// The title the sidebar shows: the first "# " heading among the first dozen
// lines, else the file name without its extension.
QString titleFromText(const QString &text, const QString &fileName) {
    const QStringList lines = text.split(QLatin1Char('\n'));
    for (int i = 0; i < qMin(12, int(lines.size())); ++i) {
        const QString line = lines.at(i).trimmed();
        if (line.startsWith(QStringLiteral("# "))) {
            const QString heading = line.mid(2).trimmed();
            if (!heading.isEmpty())
                return heading;
        }
    }
    if (fileName.endsWith(QStringLiteral(".md"), Qt::CaseInsensitive))
        return fileName.left(fileName.size() - 3);
    return fileName;
}

// The text with fenced code blocks removed, fence lines included. Tags and
// links are read from this, so code samples never mint tags or graph edges;
// the full-text search still reads the raw body. A fence opens on a line
// starting (after indentation) with at least three backticks or tildes and
// closes on a line starting with at least as many of the same marker.
// Inline code spans are not stripped: a `#tag` inside backticks on a prose
// line still counts. That keeps the parser line-based and predictable.
QString stripFencedCodeBlocks(const QString &text) {
    QStringList kept;
    QChar fenceMarker;
    int fenceLength = 0;
    for (const QString &line : text.split(QLatin1Char('\n'))) {
        const QString trimmed = line.trimmed();
        const QChar first = trimmed.isEmpty() ? QChar() : trimmed.at(0);
        int run = 0;
        while (run < trimmed.size() && trimmed.at(run) == first)
            ++run;
        const bool fenceLine = (first == QLatin1Char('`') || first == QLatin1Char('~')) && run >= 3;
        if (fenceMarker.isNull()) {
            if (fenceLine) {
                fenceMarker = first;
                fenceLength = run;
                continue;
            }
            kept.append(line);
        } else if (fenceLine && first == fenceMarker && run >= fenceLength) {
            fenceMarker = QChar();
            fenceLength = 0;
        }
    }
    return kept.join(QLatin1Char('\n'));
}

// #tags in already fence-stripped text. A tag starts at a '#' that begins the
// text or follows whitespace and is followed by a letter, digit or '_', and
// continues over letters, digits and '_', '-' and '/'. Trailing '-' and '/'
// are not part of the tag. So "## Heading" mints nothing (the second '#' does
// not follow whitespace), a URL fragment "page.md#section" mints nothing, and
// a heading line's own trailing "#tag" counts like any other text. Tags are
// deduped case-insensitively, keeping the first casing seen.
QStringList extractTags(const QString &text) {
    QStringList tags;
    QStringList seenLower;
    const auto isTagStart = [](const QChar &c) {
        return c.isLetterOrNumber() || c == QLatin1Char('_');
    };
    const auto isTagChar = [&isTagStart](const QChar &c) {
        return isTagStart(c) || c == QLatin1Char('-') || c == QLatin1Char('/');
    };
    for (qsizetype i = 0; i < text.size(); ++i) {
        if (text.at(i) != QLatin1Char('#') || (i > 0 && !text.at(i - 1).isSpace()))
            continue;
        qsizetype end = i + 1;
        if (end >= text.size() || !isTagStart(text.at(end)))
            continue;
        while (end < text.size() && isTagChar(text.at(end)))
            ++end;
        while (end > i + 1 && (text.at(end - 1) == QLatin1Char('-') || text.at(end - 1) == QLatin1Char('/')))
            --end;
        const QString tag = text.mid(i + 1, end - i - 1);
        if (!tag.isEmpty() && !seenLower.contains(tag.toLower())) {
            seenLower.append(tag.toLower());
            tags.append(tag);
        }
        i = end - 1;
    }
    return tags;
}

// Raw link targets in fence-stripped text: [[Target]] and [[Target|Alias]]
// wiki links (a "#heading" suffix is dropped here, at resolution time) and
// markdown links whose destination ends in ".md". Targets keep the spelling
// from the page; resolution to vault pages happens in resolveLinkTarget.
// Deduped case-insensitively, in first-mention order.
QStringList extractLinkTargets(const QString &text) {
    QStringList targets;
    const auto addTarget = [&targets](const QString &raw) {
        const QString target = raw.trimmed();
        if (!target.isEmpty() && !targets.contains(target, Qt::CaseInsensitive))
            targets.append(target);
    };

    // Both link forms are gathered with their offsets and replayed in
    // document order, so first-mention order means what it says.
    QList<QPair<int, QString>> found;

    static const QRegularExpression wikiLink(
        QStringLiteral("\\[\\[\\s*([^\\]|#]+?)(?:#[^\\]|]*)?(?:\\|[^\\]]*)?\\]\\]"));
    for (auto it = wikiLink.globalMatch(text); it.hasNext();) {
        const QRegularExpressionMatch match = it.next();
        found.append({int(match.capturedStart(0)), match.captured(1)});
    }

    static const QRegularExpression markdownLink(
        QStringLiteral("!?\\[[^\\]]*\\]\\(\\s*(<[^>\\n]+>|[^\\s)]+)(?:\\s+[\"'][^\"']*[\"'])?\\s*\\)"));
    for (auto it = markdownLink.globalMatch(text); it.hasNext();) {
        const QRegularExpressionMatch match = it.next();
        QString destination = match.captured(1).trimmed();
        if (destination.startsWith(QLatin1Char('<')) && destination.endsWith(QLatin1Char('>')))
            destination = destination.mid(1, destination.size() - 2).trimmed();
        const int schemeAt = destination.indexOf(QStringLiteral("://"));
        if (schemeAt > 0 && !destination.startsWith(QStringLiteral("file:"), Qt::CaseInsensitive))
            continue; // A web link, whatever its path ends in.
        const int anchorAt = destination.indexOf(QLatin1Char('#'));
        const int queryAt = destination.indexOf(QLatin1Char('?'));
        int cut = destination.size();
        if (anchorAt >= 0)
            cut = qMin(cut, anchorAt);
        if (queryAt >= 0)
            cut = qMin(cut, queryAt);
        destination = destination.left(cut);
        if (destination.endsWith(QStringLiteral(".md"), Qt::CaseInsensitive))
            found.append({int(match.capturedStart(0)), destination});
    }

    std::sort(found.begin(), found.end(),
              [](const QPair<int, QString> &a, const QPair<int, QString> &b) { return a.first < b.first; });
    for (const auto &item : found)
        addTarget(item.second);
    return targets;
}

// A link target as a vault-relative candidate: trimmed, unwrapped, percent
// decoded, anchor and query dropped, leading '/' removed and "." segments
// collapsed. The ".md" suffix is kept here; matching tries both spellings.
QString cleanLinkTarget(const QString &raw) {
    QString target = raw.trimmed();
    if (target.startsWith(QLatin1Char('<')) && target.endsWith(QLatin1Char('>')))
        target = target.mid(1, target.size() - 2).trimmed();
    const int anchorAt = target.indexOf(QLatin1Char('#'));
    const int queryAt = target.indexOf(QLatin1Char('?'));
    int cut = target.size();
    if (anchorAt >= 0)
        cut = qMin(cut, anchorAt);
    if (queryAt >= 0)
        cut = qMin(cut, queryAt);
    target = target.left(cut);
    if (target.contains(QLatin1Char('%')))
        target = QUrl::fromPercentEncoding(target.toUtf8());
    while (target.startsWith(QLatin1Char('/')))
        target.remove(0, 1);
    if (target.isEmpty())
        return target;
    return QDir::cleanPath(target);
}

QString withoutMdSuffix(const QString &path) {
    return path.endsWith(QStringLiteral(".md"), Qt::CaseInsensitive)
        ? path.left(path.size() - 3)
        : path;
}

// Whether needle occurs in haystack under the same folding the editor's
// find uses (MarkdownHighlighter::findMatches): case-insensitive, and a
// plain Latin/Greek letter in the needle also matches its accented form in
// the text ("cafe" finds "café"), while an accented letter in the needle
// must match as written (Romanian comma/sedilie variants as one). Reused
// here rather than reimplemented, so vault search and editor find agree.
bool isAsciiText(const QString &text) {
    for (QChar c : text) {
        if (c.unicode() >= 0x80)
            return false;
    }
    return true;
}

bool foldedContains(const QString &haystack, const QString &needle) {
    if (needle.isEmpty())
        return false;
    // Fast path: a plain case-insensitive hit needs no folding (and a hit
    // here always satisfies findMatches' folded comparison), and folding
    // is the identity beyond case when both sides are ASCII, so a miss
    // there is final. This keeps ASCII vaults on the old allocation-free
    // scan and only pays findMatches' fold for non-ASCII misses.
    if (haystack.contains(needle, Qt::CaseInsensitive))
        return true;
    if (isAsciiText(haystack) && isAsciiText(needle))
        return false;
    return !MarkdownHighlighter::findMatches(haystack, needle).isEmpty();
}

// One line of body around the query's first hit, ellipsised when long, for
// the sidebar's search results. Empty when the query is not in the body.
// The hit is found with the editor find's folding, so a plain needle still
// snippets the line where its accented match sits; folded offsets are the
// text's own UTF-16 offsets, so the line arithmetic below is unchanged.
QString searchSnippet(const QString &body, const QString &query) {
    if (query.isEmpty())
        return {};
    const QList<int> matches = MarkdownHighlighter::findMatches(body, query);
    if (matches.isEmpty())
        return {};
    const int at = matches.first();
    int lineStart = body.lastIndexOf(QLatin1Char('\n'), at) + 1;
    int lineEnd = body.indexOf(QLatin1Char('\n'), at);
    if (lineEnd < 0)
        lineEnd = body.size();
    const QString rawLine = body.mid(lineStart, lineEnd - lineStart);
    const QString line = rawLine.trimmed();
    if (line.size() <= 160)
        return line;
    int leading = 0;
    while (leading < rawLine.size() && rawLine.at(leading).isSpace())
        ++leading;
    const int hit = qBound(0, at - lineStart - leading, line.size() - 1);
    const int from = qBound(0, hit - 60, line.size() - 160);
    return QStringLiteral("...") + line.mid(from, 160).trimmed() + QStringLiteral("...");
}

} // namespace

QString VaultManager::resolveVaultDirectory(const QString &docsDir) {
    QDir docs(docsDir);
    const QString currentName = QStringLiteral("notesmex");
    if (docs.exists(currentName))
        return docs.filePath(currentName);
    const QString legacyNames[] = {QStringLiteral("Notesmax"), QStringLiteral("Omawrite")};
    for (const QString &legacyName : legacyNames) {
        if (!docs.exists(legacyName))
            continue;
        // One-time carry-over from an old product name. If the rename is
        // refused (e.g. a mount point), keep using the legacy vault as-is
        // rather than starting an empty one.
        if (docs.rename(legacyName, currentName))
            return docs.filePath(currentName);
        return docs.filePath(legacyName);
    }
    return docs.filePath(currentName);
}

void VaultManager::migrateLegacySyncMetaDir(const QString &vaultDir) {
    QDir vault(vaultDir);
    if (!vault.exists() || vault.exists(QStringLiteral(".notesmex-sync")))
        return;
    const QString legacyNames[] = {QStringLiteral(".notesmax-sync"), QStringLiteral(".omawrite-sync")};
    for (const QString &legacyName : legacyNames) {
        if (vault.exists(legacyName)) {
            vault.rename(legacyName, QStringLiteral(".notesmex-sync"));
            return;
        }
    }
}

VaultManager::VaultManager(QObject *parent)
    : QObject(parent) {
    bool migratedVault = false;
    m_vaultDir = defaultVaultDirectory(&migratedVault);
    migrateLegacySyncMetaDir(m_vaultDir);
    m_vaultAbsPath = QDir(m_vaultDir).absolutePath();
    QString envPort = qEnvironmentVariable("NOTESMEX_SYNC_PORT").trimmed();
    if (envPort.isEmpty())
        envPort = qEnvironmentVariable("NOTESMAX_SYNC_PORT").trimmed();
    if (envPort.isEmpty())
        envPort = qEnvironmentVariable("OMAWRITE_SYNC_PORT").trimmed();
    bool ok = false;
    const int parsedPort = envPort.toInt(&ok);
    if (ok && parsedPort > 0 && parsedPort < 65536)
        m_syncPort = parsedPort;

    m_refreshCoalesceTimer.setSingleShot(true);
    m_refreshCoalesceTimer.setInterval(250);
    connect(&m_refreshCoalesceTimer, &QTimer::timeout, this, [this]() { incrementalRefresh(); });
    connect(&m_watcher, &QFileSystemWatcher::directoryChanged, this,
            [this](const QString &) { m_refreshCoalesceTimer.start(); });
    if (migratedVault)
        notifyDaemonOfVaultMoved();
    refresh();
}

VaultManager::~VaultManager() = default;

void VaultManager::setSyncDaemonPort(int port) {
    if (port > 0 && port < 65536)
        m_syncPort = port;
}

QString VaultManager::daemonBaseUrl() const {
    return QStringLiteral("http://127.0.0.1:%1").arg(m_syncPort);
}

QString VaultManager::localAdminToken() const {
    QFile f(QDir(m_vaultDir).filePath(QStringLiteral(".notesmex-sync/local-admin.token")));
    if (!f.open(QIODevice::ReadOnly))
        return {};
    return QString::fromUtf8(f.readAll()).trimmed();
}

void VaultManager::applyLocalAdminHeader(QNetworkRequest &req) const {
    const QString token = localAdminToken();
    if (!token.isEmpty())
        req.setRawHeader(QByteArrayLiteral("X-Notesmex-Admin-Token"), token.toUtf8());
}

QString VaultManager::sanitizeSegment(const QString &raw) {
    QString out = raw.trimmed();
    out.replace(QRegularExpression(QStringLiteral("[\\\\/:*?\"<>|]")), QStringLiteral("-"));
    out.replace(QRegularExpression(QStringLiteral("\\s+")), QStringLiteral(" "));
    if (out.isEmpty() || out == QStringLiteral(".") || out == QStringLiteral("..")
            || out.startsWith(QLatin1Char('.'))) {
        return {};
    }
    return out;
}

QStringList VaultManager::sanitizePathSegments(const QString &path) {
    QStringList cleaned;
    for (const QString &part : path.split(QLatin1Char('/'))) {
        const QString clean = sanitizeSegment(part);
        if (clean.isEmpty())
            return {};
        cleaned.append(clean);
    }
    return cleaned;
}

QVariantMap VaultManager::pageMapFor(const PageEntry &entry) const {
    return QVariantMap{
        {QStringLiteral("path"), entry.path},
        {QStringLiteral("collection"), entry.collection},
        {QStringLiteral("folder"), entry.folder},
        {QStringLiteral("depth"), entry.depth},
        {QStringLiteral("name"), entry.name},
        {QStringLiteral("title"), entry.title},
        {QStringLiteral("fileUrl"), entry.fileUrl},
        {QStringLiteral("updatedAtMs"), entry.updatedAtMs},
        {QStringLiteral("tags"), entry.tags},
    };
}

// Keeps the index honest between refresh() calls: a page edited outside the
// editor's save-replace (which the directory watcher already turns into a
// refresh) is re-read when its mtime or size moved, and a deleted page drops
// out. Pages created outside a watched directory still wait for refresh(),
// exactly as they do in the collections list today.
bool VaultManager::ensureIndexFresh() const {
    // Stat-throttled: at most one full revalidation per 250ms. Callers that
    // need freshness after a watcher event already coalesce by 250ms.
    const qint64 nowMs = QDateTime::currentMSecsSinceEpoch();
    if (m_lastIndexStatMs > 0 && nowMs - m_lastIndexStatMs < 250)
        return false;
    m_lastIndexStatMs = nowMs;
    bool changed = false;
    int entryIndex = 0;
    for (auto it = m_pageIndex.begin(); it != m_pageIndex.end();) {
        const QString absPath = m_vaultAbsPath + QLatin1Char('/') + it->path;
        const QFileInfo info(absPath);
        if (!info.exists()) {
            // Erasing shifts every later entry's index in m_pathIndex /
            // m_nameIndex / m_collectionNameIndex / m_backlinkIndex, so a
            // deletion falls back to a full link rebuild (existing rule).
            m_linkIndexesDirty = true;
            changed = true;
            it = m_pageIndex.erase(it);
            continue;
        }
        if (info.lastModified().toMSecsSinceEpoch() != it->updatedAtMs || info.size() != it->sizeBytes) {
            QString text;
            loadPageText(absPath, text);
            const QString stripped = stripFencedCodeBlocks(text);
            // Content-only edit of an existing path: when the link indexes
            // are built, maintain them in place for just this entry --
            // subtract its old resolved links from m_backlinkIndex,
            // re-resolve its new links against the unchanged path maps,
            // re-add -- instead of flagging a full-graph rebuild. Any
            // doubt (indexes unbuilt, stale resolvedLinks) keeps the
            // dirty flag for the next ensureLinkIndexes() rebuild.
            const bool maintainLinks =
                !m_linkIndexesDirty && it->resolvedLinks.size() == it->linkTargets.size();
            if (maintainLinks) {
                QSet<QString> seenOld;
                for (const QString &resolved : it->resolvedLinks) {
                    if (resolved.isEmpty() || resolved == it->path || seenOld.contains(resolved))
                        continue;
                    seenOld.insert(resolved);
                    const auto backIt = m_backlinkIndex.find(resolved);
                    if (backIt != m_backlinkIndex.end()) {
                        backIt.value().removeOne(entryIndex);
                        if (backIt.value().isEmpty())
                            m_backlinkIndex.erase(backIt);
                    }
                }
            }
            it->body = text;
            it->title = titleFromText(text, it->name);
            it->tags = extractTags(stripped);
            it->linkTargets = extractLinkTargets(stripped);
            if (maintainLinks) {
                it->resolvedLinks.clear();
                it->resolvedLinks.reserve(it->linkTargets.size());
                for (const QString &rawTarget : it->linkTargets)
                    it->resolvedLinks.append(resolveLinkTarget(rawTarget, &*it));
                QSet<QString> seenNew;
                for (const QString &resolved : it->resolvedLinks) {
                    if (resolved.isEmpty() || resolved == it->path || seenNew.contains(resolved))
                        continue;
                    seenNew.insert(resolved);
                    QList<int> &sources = m_backlinkIndex[resolved];
                    // Insert in index order, matching rebuildLinkIndexes()
                    // append order, so backlink listings stay stable.
                    int pos = 0;
                    while (pos < sources.size() && sources.at(pos) < entryIndex)
                        ++pos;
                    sources.insert(pos, entryIndex);
                }
            } else {
                m_linkIndexesDirty = true;
            }
            changed = true;
            it->updatedAtMs = info.lastModified().toMSecsSinceEpoch();
            it->sizeBytes = info.size();
        }
        ++it;
        ++entryIndex;
    }
    return changed;
}

VaultManager::VaultScan VaultManager::scanVault() const {
    VaultScan scan;
    if (!QDir(m_vaultAbsPath).exists())
        return scan;
    scan.dirs.append(m_vaultAbsPath);

    // Iterative depth-first walk. Dot-segments are skipped at every
    // level (covers .notesmex-sync and hidden folders/files) and
    // directory symlinks are never followed (cycle/dupe guard);
    // symlinked *files* still count as files, as entryInfoList did.
    struct Frame {
        QString absDir;
        QString relPrefix;
    };
    QList<Frame> stack{{m_vaultAbsPath, QString()}};
    while (!stack.isEmpty()) {
        const Frame frame = stack.takeLast();
        const QFileInfoList entries = QDir(frame.absDir).entryInfoList(
            QDir::AllEntries | QDir::NoDotAndDotDot | QDir::Hidden,
            QDir::Name | QDir::IgnoreCase);
        QList<Frame> subdirs;
        for (const QFileInfo &fi : entries) {
            const QString name = fi.fileName();
            if (name.startsWith(QLatin1Char('.')))
                continue;
            const QString rel = frame.relPrefix.isEmpty()
                                     ? name
                                     : frame.relPrefix + QLatin1Char('/') + name;
            if (fi.isDir()) {
                if (fi.isSymLink())
                    continue;
                scan.dirs.append(fi.absoluteFilePath());
                if (frame.relPrefix.isEmpty())
                    scan.collections.append(name);
                // Daemon-walk parity: a dir with kMaxPageSegments segments
                // can only contain over-cap pages, so do not descend into
                // it. The dir itself stays in scan.dirs (watched) either way.
                const int dirSegments = rel.count(QLatin1Char('/')) + 1;
                if (dirSegments < kMaxPageSegments)
                    subdirs.append(Frame{fi.absoluteFilePath(), rel});
            } else if (fi.isFile() && name.endsWith(QStringLiteral(".md"))) {
                // Case-sensitive ".md" only, matching the daemon walk
                // (server.ts endsWith(".md")); see kMaxPageSegments.
                const QStringList segments = rel.split(QLatin1Char('/'));
                if (segments.size() < 2 || segments.size() > kMaxPageSegments)
                    continue; // Root-level and over-cap pages are not indexed.
                ScanHit hit;
                hit.relPath = rel;
                hit.absPath = fi.absoluteFilePath();
                hit.collection = segments.first();
                hit.name = name;
                hit.folder = segments.mid(1, segments.size() - 2).join(QLatin1Char('/'));
                hit.depth = segments.size() - 2;
                hit.modifiedMs = fi.lastModified().toMSecsSinceEpoch();
                hit.sizeBytes = fi.size();
                scan.pages.append(hit);
            }
        }
        // Push reversed so siblings are visited in listing order.
        for (auto it = subdirs.rbegin(); it != subdirs.rend(); ++it)
            stack.append(*it);
    }
    return scan;
}

void VaultManager::refresh() {
    QDir root(m_vaultDir);
    const bool vaultExisted = root.exists();
    if (!vaultExisted)
        root.mkpath(QStringLiteral("."));

    const VaultScan scan = scanVault();

    // Reuse unchanged entries across refresh(): keyed by path and verified
    // against mtime+size per file below, so an unchanged file keeps its
    // parsed body/title/tags/linkTargets/resolvedLinks instead of a disk
    // re-read. The collections and link maps built from the index are
    // rebuilt exactly as before, so a changed file set still takes full
    // effect. Pointers stay valid until the assignment at the end, which
    // is the only write to m_pageIndex in this function.
    QHash<QString, const PageEntry *> previousByPath;
    previousByPath.reserve(m_pageIndex.size());
    for (const PageEntry &previous : m_pageIndex) {
        if (!previousByPath.contains(previous.path))
            previousByPath.insert(previous.path, &previous);
    }

    QVariantList result;
    QList<PageEntry> index;
    int totalFiles = 0;
    int reusedFiles = 0;
    bool reuseOrderStable = true;
    for (const QString &collection : scan.collections) {
        QList<ScanHit> hits;
        for (const ScanHit &hit : scan.pages) {
            if (hit.collection == collection)
                hits.append(hit);
        }
        std::sort(hits.begin(), hits.end(), [](const ScanHit &a, const ScanHit &b) {
            return a.modifiedMs > b.modifiedMs;
        });

        QVariantList pages;
        for (const ScanHit &hit : hits) {
            const QString relPath = hit.relPath;
            ++totalFiles;
            const qint64 updatedAtMs = hit.modifiedMs;
            const auto previousIt = previousByPath.constFind(relPath);
            if (previousIt != previousByPath.constEnd()
                    && previousIt.value()->updatedAtMs == updatedAtMs
                    && previousIt.value()->sizeBytes == hit.sizeBytes) {
                ++reusedFiles;
                if (index.size() >= m_pageIndex.size()
                        || m_pageIndex.at(index.size()).path != relPath)
                    reuseOrderStable = false;
                const PageEntry reused = *previousIt.value();
                index.append(reused);
                pages.append(pageMapFor(reused));
                continue;
            }
            // One read per page feeds the title, the tag index, the link
            // graph and full-text search alike.
            PageEntry entry;
            entry.path = relPath;
            entry.collection = hit.collection;
            entry.folder = hit.folder;
            entry.depth = hit.depth;
            entry.name = hit.name;
            entry.fileUrl = QUrl::fromLocalFile(hit.absPath).toString();
            entry.updatedAtMs = updatedAtMs;
            entry.sizeBytes = hit.sizeBytes;
            entry.lowerPath = relPath.toLower();
            entry.lowerNoExt = withoutMdSuffix(relPath).toLower();
            entry.lowerNameNoExt = withoutMdSuffix(hit.name).toLower();
            QString text;
            loadPageText(hit.absPath, text);
            const QString stripped = stripFencedCodeBlocks(text);
            entry.body = text;
            entry.title = titleFromText(text, hit.name);
            entry.tags = extractTags(stripped);
            entry.linkTargets = extractLinkTargets(stripped);
            index.append(entry);
            pages.append(pageMapFor(entry));
        }

        result.append(QVariantMap{
            {QStringLiteral("name"), collection},
            {QStringLiteral("pages"), pages},
        });
    }

    if (!vaultExisted && index.isEmpty()) {
        // Brand-new vault: seed a welcome page so first launch has somewhere
        // to land. Existing-but-empty vaults are left alone.
        const QDir inbox = root.filePath(QStringLiteral("Inbox"));
        QDir().mkpath(inbox.absolutePath());
        const QString welcomePath = inbox.filePath(QStringLiteral("Welcome.md"));
        if (!QFile::exists(welcomePath)) {
            QFile welcome(welcomePath);
            if (welcome.open(QIODevice::WriteOnly | QIODevice::Text)) {
                welcome.write("# Welcome to notesmex\n\n"
                              "Your notes live as plain Markdown files inside collections.\n\n"
                              "- Press Ctrl+\\ to open the sidebar\n"
                              "- Pair your phone from Phone Sync & QR (Ctrl+Shift+Y)\n");
                welcome.close();
            }
        }
        refresh();
        return;
    }

    // All-reuse fast path: every enumerated file reused its previous entry,
    // in the same order, and the collections built from them are identical
    // to m_collections. Nothing observable changed, so keep the index (and
    // its still-valid link indexes/resolvedLinks) and stay silent: no dirty
    // flag, no collections replacement, no vaultChanged. The equality check
    // is the doubt guard -- a stale m_collections (e.g. an entry updated by
    // a query's ensureIndexFresh since the last refresh) or an appeared/
    // vanished empty collection makes result differ and falls through to
    // the full update below. Callers traced (sidebar-open refresh in
    // Main.qml, delete-flow refresh in VaultSidebar.qml) rely on the emit
    // only to pick up real changes, which always break reuse or equality;
    // context sections also refresh on active-document changes. Watches are
    // still rebuilt so a first refresh on an empty vault installs them.
    if (reusedFiles == totalFiles && totalFiles == m_pageIndex.size() && reuseOrderStable
            && result == m_collections) {
        rebuildWatches();
        return;
    }

    m_pageIndex = index;
    m_linkIndexesDirty = true;
    m_collections = result;
    rebuildWatches();
    emit vaultChanged();
}

void VaultManager::rebuildWatches() {
    const QStringList existing = m_watcher.directories();
    if (!existing.isEmpty())
        m_watcher.removePaths(existing);

    if (!QDir(m_vaultDir).exists())
        return;

    // QFileSystemWatcher is non-recursive, so watch every non-hidden
    // directory at any depth (scanVault's dirs); new subdirs install
    // their watch on the next refresh()/rebuildWatches.
    const QStringList toWatch = scanVault().dirs;
    if (!toWatch.isEmpty())
        m_watcher.addPaths(toWatch);
}

QString VaultManager::createCollection(const QString &name) {
    const QString clean = sanitizeSegment(name);
    if (clean.isEmpty())
        return {};
    QDir root(m_vaultDir);
    if (!root.mkpath(clean))
        return {};
    refresh();
    return clean;
}

QUrl VaultManager::createPage(const QString &collection, const QString &name) {
    // Arg 1 is a folder path: a plain collection name is the classic
    // one-segment case (unchanged), "Collection/Sub" nests. Every
    // segment goes through sanitizeSegment (".." and dot-segments
    // reject the whole call); the page name stays a single segment,
    // so a '/' in it becomes '-' exactly as before.
    const QStringList folderParts = sanitizePathSegments(collection);
    QString cleanName = sanitizeSegment(name);
    if (folderParts.isEmpty() || cleanName.isEmpty())
        return {};

    const QString title = cleanName.endsWith(QStringLiteral(".md"), Qt::CaseInsensitive)
        ? cleanName.left(cleanName.size() - 3)
        : cleanName;
    // Append rule is case-sensitive like the daemon's normalizePagePath:
    // "X.MD" becomes "X.MD.md", never an unindexed "X.MD" page file.
    if (!cleanName.endsWith(QStringLiteral(".md")))
        cleanName += QStringLiteral(".md");

    const QString folderRel = folderParts.join(QLatin1Char('/'));
    QDir root(m_vaultDir);
    if (!root.mkpath(folderRel))
        return {};
    const QString absPath = QDir(root.filePath(folderRel)).filePath(cleanName);
    if (!QFile::exists(absPath)) {
        QFile file(absPath);
        if (file.open(QIODevice::WriteOnly | QIODevice::Text)) {
            const QByteArray initial = QStringLiteral("# %1\n\n").arg(title).toUtf8();
            file.write(initial);
            file.close();
        }
    }
    refresh();
    return QUrl::fromLocalFile(absPath);
}

bool VaultManager::deletePage(const QString &relPath) {
    // Any depth >= 2: first segment is the collection, the rest is the
    // folder path. Every segment is sanitized (rejecting empty, "."/".."
    // and dot-prefixed segments, so traversal cannot escape the vault);
    // the last segment must carry the ".md" suffix the scanner indexes.
    const QStringList parts = sanitizePathSegments(relPath);
    if (parts.size() < 2 || !parts.last().endsWith(QStringLiteral(".md")))
        return false;
    const QString rel = parts.join(QLatin1Char('/'));
    const QString absPath = QDir(m_vaultDir).filePath(rel);
    if (!QFile::exists(absPath))
        return false;
    // Version-store before unlink (mirroring the daemon's DELETE) so the
    // delete stays undoable via History/Restore. Best-effort, like saves.
    snapshotForHistory(rel);
    const bool removed = QFile::remove(absPath);
    if (!removed)
        return false;
    // Best-effort daemon notify after the unlink: the /local adopt route
    // tombstones a path already missing on disk. Failures surface via
    // syncError/syncChanged in notifyDaemonOfDelete.
    notifyDaemonOfDelete(rel);
    refresh();
    return true;
}

QVariantList VaultManager::searchPages(const QString &query) {
    ensureIndexFresh();
    const QString q = query.trimmed();
    QVariantList result;
    if (q.isEmpty()) {
        // Capped like the scored path below (200). The only QML caller
        // (VaultSidebar::refreshSearchResults) never calls with an empty
        // query -- it guards empties itself -- so nothing expects all pages.
        for (const PageEntry &entry : m_pageIndex) {
            if (result.size() >= 200)
                break;
            QVariantMap page = pageMapFor(entry);
            page.insert(QStringLiteral("snippet"), QString());
            page.insert(QStringLiteral("matchedIn"), QString());
            result.append(page);
        }
        return result;
    }

    // Query grammar (whitespace tokenisation only; quoting is not
    // supported, so a term can never contain a space):
    //   term          title/tag/path/body match, as before
    //   title:<v>     title (or file name) match only
    //   tag:<v>       tag match only; a leading '#' on <v> is optional
    //   path:<v>      path (or collection) substring match only
    //   -<term>       negation; may also prefix a scoped term (-tag:draft).
    //                 A lone "-" is a literal term.
    //   <word>:<...>  any other colon token is a literal term
    // Positive terms are ANDed and scored per term (title 40, tag 30,
    // path 20, body 10), negated terms exclude a matching page, and an
    // operator with an empty value stays a literal term so single-phrase
    // queries like "tag:" keep their old meaning. A query of only negations
    // therefore matches every page it does not exclude, with score 0.
    // Every comparison folds diacritics like editor find (foldedContains).
    struct SearchTerm {
        QString needle;
        enum class Scope { Any, Title, Tag, Path };
        Scope scope = Scope::Any;
        bool negated = false;
    };
    QList<SearchTerm> positiveTerms;
    QList<SearchTerm> negativeTerms;
    const QStringList tokens = q.split(QRegularExpression(QStringLiteral("\\s+")));
    for (const QString &token : tokens) {
        if (token.isEmpty())
            continue;
        SearchTerm term;
        QString raw = token;
        if (raw.size() > 1 && raw.startsWith(QLatin1Char('-'))) {
            term.negated = true;
            raw = raw.mid(1);
        }
        QString value;
        if (raw.startsWith(QStringLiteral("tag:"), Qt::CaseInsensitive)) {
            value = raw.mid(4);
            if (value.startsWith(QLatin1Char('#')))
                value = value.mid(1);
            if (!value.isEmpty())
                term.scope = SearchTerm::Scope::Tag;
        } else if (raw.startsWith(QStringLiteral("path:"), Qt::CaseInsensitive)) {
            value = raw.mid(5);
            if (!value.isEmpty())
                term.scope = SearchTerm::Scope::Path;
        } else if (raw.startsWith(QStringLiteral("title:"), Qt::CaseInsensitive)) {
            value = raw.mid(6);
            if (!value.isEmpty())
                term.scope = SearchTerm::Scope::Title;
        }
        // Unscoped (including unknown "foo:bar" and empty operators) keeps
        // the token itself, minus any negation '-'.
        term.needle = term.scope == SearchTerm::Scope::Any ? raw : value;
        (term.negated ? negativeTerms : positiveTerms).append(term);
    }

    struct TermResult {
        bool matches = false;
        int score = 0;
        QString field;
        bool titleMatch = false;
        // The needle occurs in the body even when the term's scope does not
        // count a body hit toward matching; used only for the snippet.
        bool snippetBodyMatch = false;
    };
    const auto evaluateTerm = [](const PageEntry &entry, const SearchTerm &term, bool wantSnippetBody) {
        TermResult result;
        bool titleMatch = false;
        bool tagMatch = false;
        bool pathMatch = false;
        bool bodyMatch = false;
        const bool scoped = term.scope != SearchTerm::Scope::Any;
        if (!scoped || term.scope == SearchTerm::Scope::Title)
            titleMatch = foldedContains(entry.title, term.needle)
                || foldedContains(entry.name, term.needle);
        if (!scoped || term.scope == SearchTerm::Scope::Tag) {
            for (const QString &tag : entry.tags) {
                if (foldedContains(tag, term.needle)
                        || foldedContains(QLatin1Char('#') + tag, term.needle)) {
                    tagMatch = true;
                    break;
                }
            }
        }
        if (!scoped || term.scope == SearchTerm::Scope::Path)
            pathMatch = foldedContains(entry.path, term.needle)
                || foldedContains(entry.collection, term.needle);
        if (!scoped)
            bodyMatch = foldedContains(entry.body, term.needle);
        result.titleMatch = titleMatch;
        result.snippetBodyMatch = bodyMatch
            || (wantSnippetBody && scoped && foldedContains(entry.body, term.needle));
        result.matches = titleMatch || tagMatch || pathMatch || bodyMatch;
        if (!result.matches)
            return result;
        if (titleMatch) {
            result.score = 40;
            result.field = QStringLiteral("title");
        } else if (tagMatch) {
            result.score = 30;
            result.field = QStringLiteral("tag");
        } else if (pathMatch) {
            result.score = 20;
            result.field = QStringLiteral("path");
        } else {
            result.score = 10;
            result.field = QStringLiteral("body");
        }
        return result;
    };

    struct ScoredEntry {
        const PageEntry *entry;
        int score;
        QString matchedIn;
        // First body-matching term; the snippet text is built from it only
        // for entries that survive the 200-result cap below.
        QString snippetTerm;
        bool anyTitleMatch = false;
    };
    QList<ScoredEntry> scored;
    for (const PageEntry &entry : m_pageIndex) {
        bool excluded = false;
        for (const SearchTerm &term : negativeTerms) {
            if (evaluateTerm(entry, term, false).matches) {
                excluded = true;
                break;
            }
        }
        if (excluded)
            continue;

        int score = 0;
        int bestScore = -1;
        QString matchedIn;
        QString snippetTerm;
        bool haveSnippetTerm = false;
        bool anyTitleMatch = false;
        bool allMatch = true;
        for (const SearchTerm &term : positiveTerms) {
            const TermResult termResult = evaluateTerm(entry, term, true);
            if (!termResult.matches) {
                allMatch = false;
                break;
            }
            score += termResult.score;
            if (termResult.score > bestScore) {
                bestScore = termResult.score;
                matchedIn = termResult.field;
            }
            anyTitleMatch = anyTitleMatch || termResult.titleMatch;
            if (!haveSnippetTerm && termResult.snippetBodyMatch) {
                snippetTerm = term.needle;
                haveSnippetTerm = true;
            }
        }
        if (!allMatch)
            continue;
        scored.append(ScoredEntry{&entry, score, matchedIn, snippetTerm, anyTitleMatch});
    }
    std::sort(scored.begin(), scored.end(), [](const ScoredEntry &a, const ScoredEntry &b) {
        if (a.score != b.score)
            return a.score > b.score;
        if (a.entry->updatedAtMs != b.entry->updatedAtMs)
            return a.entry->updatedAtMs > b.entry->updatedAtMs;
        return a.entry->title.compare(b.entry->title, Qt::CaseInsensitive) < 0;
    });
    for (const ScoredEntry &scoredEntry : scored) {
        if (result.size() >= 200)
            break;
        // Snippets only for post-cap winners. No body term keeps the old
        // title fallback; a body term whose snippet comes back empty does
        // not (snippetTerm records that a body term matched).
        QString snippet;
        if (!scoredEntry.snippetTerm.isEmpty())
            snippet = searchSnippet(scoredEntry.entry->body, scoredEntry.snippetTerm);
        else if (scoredEntry.anyTitleMatch)
            snippet = scoredEntry.entry->title;
        QVariantMap page = pageMapFor(*scoredEntry.entry);
        page.insert(QStringLiteral("snippet"), snippet);
        page.insert(QStringLiteral("matchedIn"), scoredEntry.matchedIn);
        result.append(page);
    }
    return result;
}

QVariantList VaultManager::tags() const {
    ensureIndexFresh();
    // Lowercase keys with the first-seen casing kept for display; counts
    // track pages per tag, not mentions. Hash-accumulated: the old linear
    // display-name scan was O(pages x tags^2).
    QHash<QString, QPair<QString, int>> byLower;
    for (const PageEntry &entry : m_pageIndex) {
        // Nested tags roll up into their parents: #project/x counts toward
        // #project (and #a/b/c toward #a/b and #a). Each page counts once
        // per name, so #project plus #project/x on one page still counts 1
        // toward #project. Parents share the lowered map key with a real
        // tag of the same name, merging counts and keeping first casing.
        QSet<QString> countedThisPage;
        const auto addCountedName = [&countedThisPage, &byLower](const QString &name) {
            const QString key = name.toLower();
            if (countedThisPage.contains(key))
                return;
            countedThisPage.insert(key);
            auto it = byLower.find(key);
            if (it == byLower.end())
                byLower.insert(key, {name, 1});
            else
                it.value().second += 1;
        };
        for (const QString &tag : entry.tags) {
            // The tag itself, spelled as extracted, plus each ancestor cut
            // at a '/' boundary. Cutting the original string (rather than
            // rejoining segments) keeps spellings like "a//b" intact; a
            // '//' boundary contributes no ancestor of its own.
            addCountedName(tag);
            for (qsizetype slash = tag.indexOf(QLatin1Char('/')); slash > 0;
                 slash = tag.indexOf(QLatin1Char('/'), slash + 1)) {
                if (tag.at(slash - 1) == QLatin1Char('/'))
                    continue;
                addCountedName(tag.left(slash));
            }
        }
    }
    QList<QPair<QString, int>> pairs;
    for (auto it = byLower.constBegin(); it != byLower.constEnd(); ++it)
        pairs.append(it.value());
    std::sort(pairs.begin(), pairs.end(), [](const QPair<QString, int> &a, const QPair<QString, int> &b) {
        if (a.second != b.second)
            return a.second > b.second;
        return a.first.compare(b.first, Qt::CaseInsensitive) < 0;
    });
    QVariantList result;
    for (const auto &pair : pairs) {
        result.append(QVariantMap{
            {QStringLiteral("tag"), QLatin1Char('#') + pair.first},
            {QStringLiteral("name"), pair.first},
            {QStringLiteral("count"), pair.second},
        });
    }
    return result;
}

QVariantList VaultManager::pagesForTag(const QString &tag) {
    ensureIndexFresh();
    QString wanted = tag.trimmed();
    if (wanted.startsWith(QLatin1Char('#')))
        wanted = wanted.mid(1);
    while (wanted.endsWith(QLatin1Char('/')))
        wanted = wanted.left(wanted.size() - 1);
    wanted = wanted.toLower();
    QVariantList result;
    if (wanted.isEmpty())
        return result;
    const QString wantedPrefix = wanted + QLatin1Char('/');
    for (const PageEntry &entry : m_pageIndex) {
        bool hasTag = false;
        for (const QString &candidate : entry.tags) {
            // Exact leaf tags match as before; a parent name also matches
            // nested tags below it, on a '/' segment boundary only, so
            // "project" finds #project/x but "proj" finds neither.
            const QString lowered = candidate.toLower();
            if (lowered == wanted || lowered.startsWith(wantedPrefix)) {
                hasTag = true;
                break;
            }
        }
        if (hasTag)
            result.append(pageMapFor(entry));
    }
    return result;
}

// Resolves one raw link target to a vault-relative page path, or an empty
// string when no page matches. Matching is case-insensitive and tries, in
// order: the target as a vault-relative path, the source page's collection
// plus the target, then a same-named page anywhere in the vault (the
// Obsidian wiki-link rule). The ".md" suffix is optional in every form, and
// a target naming a page by its title-shaped file name resolves like a path.
QString VaultManager::resolveLinkTarget(const QString &rawTarget, const PageEntry *source) const {
    QString raw = rawTarget.trimmed();
    if (raw.startsWith(QStringLiteral("file:"), Qt::CaseInsensitive)) {
        const QUrl url(raw);
        if (url.isLocalFile())
            raw = url.toLocalFile();
    }
    const QString &vaultAbs = m_vaultAbsPath;
    if (QFileInfo(raw).isAbsolute() && raw.startsWith(vaultAbs + QLatin1Char('/'), Qt::CaseInsensitive))
        raw = raw.mid(vaultAbs.size() + 1);
    QString target = cleanLinkTarget(raw);
    if (target.isEmpty())
        return {};
    const QString targetLower = target.toLower();
    const QString targetNoExt = withoutMdSuffix(target).toLower();
    const QString targetBase = withoutMdSuffix(QFileInfo(target).fileName()).toLower();

    const auto matchesLowered = [&targetLower, &targetNoExt](const PageEntry &entry) {
        return entry.lowerPath == targetLower || entry.lowerPath == targetNoExt + QStringLiteral(".md")
               || entry.lowerNoExt == targetNoExt;
    };
    if (!m_linkIndexesDirty) {
        if (const auto it = m_pathIndex.constFind(targetLower); it != m_pathIndex.constEnd())
            return m_pageIndex.at(it.value()).path;
        if (const auto it = m_pathIndex.constFind(targetNoExt + QStringLiteral(".md"));
            it != m_pathIndex.constEnd())
            return m_pageIndex.at(it.value()).path;
        if (const auto it = m_pathIndex.constFind(targetNoExt); it != m_pathIndex.constEnd())
            return m_pageIndex.at(it.value()).path;
    } else {
        for (const PageEntry &entry : m_pageIndex) {
            if (matchesLowered(entry))
                return entry.path;
        }
    }
    if (source && !source->collection.isEmpty()) {
        const QString inCollectionLower = withoutMdSuffix(
            QDir::cleanPath(source->collection + QLatin1Char('/') + target)).toLower();
        if (!m_linkIndexesDirty) {
            if (const auto it = m_pathIndex.constFind(inCollectionLower);
                it != m_pathIndex.constEnd())
                return m_pageIndex.at(it.value()).path;
            if (!target.contains(QLatin1Char('/'))) {
                const QString key = source->collection.toLower() + QLatin1Char('/') + targetBase;
                if (const auto it = m_collectionNameIndex.constFind(key);
                    it != m_collectionNameIndex.constEnd())
                    return m_pageIndex.at(it.value()).path;
            }
        } else {
            for (const PageEntry &entry : m_pageIndex) {
                if (entry.collection.compare(source->collection, Qt::CaseInsensitive) == 0
                        && entry.lowerNoExt == inCollectionLower)
                    return entry.path;
            }
            // The collection-relative candidate missed as a full path; a bare
            // name in the source's own collection still wins over other folders.
            if (!target.contains(QLatin1Char('/'))) {
                for (const PageEntry &entry : m_pageIndex) {
                    if (entry.collection.compare(source->collection, Qt::CaseInsensitive) == 0
                            && entry.lowerNameNoExt == targetBase)
                        return entry.path;
                }
            }
        }
    }
    if (!m_linkIndexesDirty) {
        if (const auto it = m_nameIndex.constFind(targetBase); it != m_nameIndex.constEnd())
            return m_pageIndex.at(it.value()).path;
    } else {
        for (const PageEntry &entry : m_pageIndex) {
            if (entry.lowerNameNoExt == targetBase)
                return entry.path;
        }
    }
    return {};
}

const VaultManager::PageEntry *VaultManager::findEntryForPath(const QString &path) const {
    QString cleaned = path.trimmed();
    if (cleaned.startsWith(QStringLiteral("file:"), Qt::CaseInsensitive)) {
        const QUrl url(cleaned);
        if (url.isLocalFile())
            cleaned = url.toLocalFile();
    }
    if (cleaned.isEmpty())
        return nullptr;
    // An absolute path inside the vault names the page by its relative path;
    // anything else is treated as a vault-relative path or bare page name.
    const QString &vaultAbs = m_vaultAbsPath;
    QString relative = cleaned;
    if (QFileInfo(cleaned).isAbsolute() && cleaned.startsWith(vaultAbs + QLatin1Char('/'), Qt::CaseInsensitive))
        relative = cleaned.mid(vaultAbs.size() + 1);
    relative = cleanLinkTarget(relative);
    const QString relativeNoExt = withoutMdSuffix(relative).toLower();

    // Hash fast path (indexes built first, as the link queries do): exact
    // path, then no-extension path. A hit is verified against the
    // precomputed lowered fields before returning; any doubt falls
    // through to the linear scan (now allocation-free via lowerNoExt),
    // then the bare-name hash, keeping the old scan-before-name
    // precedence. The linear scan also stays as the fallback for
    // pathological duplicates the first-wins hash cannot represent.
    ensureLinkIndexes();
    const auto entryAt = [this](int idx) -> const PageEntry * {
        return (idx >= 0 && idx < m_pageIndex.size()) ? &m_pageIndex.at(idx) : nullptr;
    };
    const auto pathHit = m_pathIndex.constFind(relative.toLower());
    if (pathHit != m_pathIndex.constEnd()) {
        if (const PageEntry *entry = entryAt(pathHit.value());
            entry && entry->path.compare(relative, Qt::CaseInsensitive) == 0)
            return entry;
    }
    const auto noExtHit = m_pathIndex.constFind(relativeNoExt);
    if (noExtHit != m_pathIndex.constEnd()) {
        if (const PageEntry *entry = entryAt(noExtHit.value());
            entry && entry->lowerNoExt == relativeNoExt)
            return entry;
    }
    for (const PageEntry &entry : m_pageIndex) {
        if (entry.path.compare(relative, Qt::CaseInsensitive) == 0
                || entry.lowerNoExt == relativeNoExt)
            return &entry;
    }
    // Bare-name lookup, after the path scan exactly as the old
    // resolveLinkTarget fallback below ordered it.
    const QString nameKey = withoutMdSuffix(QFileInfo(relative).fileName()).toLower();
    const auto nameHit = m_nameIndex.constFind(nameKey);
    if (nameHit != m_nameIndex.constEnd()) {
        if (const PageEntry *entry = entryAt(nameHit.value());
            entry && entry->lowerNameNoExt == nameKey)
            return entry;
    }
    const QString resolved = resolveLinkTarget(cleaned, nullptr);
    if (!resolved.isEmpty()) {
        const auto resolvedHit = m_pathIndex.constFind(resolved.toLower());
        if (resolvedHit != m_pathIndex.constEnd()) {
            if (const PageEntry *entry = entryAt(resolvedHit.value());
                entry && entry->path == resolved)
                return entry;
        }
        for (const PageEntry &entry : m_pageIndex) {
            if (entry.path == resolved)
                return &entry;
        }
    }
    return nullptr;
}

void VaultManager::rebuildLinkIndexes() const {
    m_pathIndex.clear();
    m_nameIndex.clear();
    for (int i = 0; i < m_pageIndex.size(); ++i) {
        const PageEntry &entry = m_pageIndex.at(i);
        if (!m_pathIndex.contains(entry.lowerPath))
            m_pathIndex.insert(entry.lowerPath, i);
        if (!m_pathIndex.contains(entry.lowerNoExt))
            m_pathIndex.insert(entry.lowerNoExt, i);
        if (!entry.lowerNameNoExt.isEmpty() && !m_nameIndex.contains(entry.lowerNameNoExt))
            m_nameIndex.insert(entry.lowerNameNoExt, i);
    }
    m_collectionNameIndex.clear();
    for (int i = 0; i < m_pageIndex.size(); ++i) {
        const PageEntry &entry = m_pageIndex.at(i);
        const QString key = entry.collection.toLower() + QLatin1Char('/') + entry.lowerNameNoExt;
        if (!m_collectionNameIndex.contains(key))
            m_collectionNameIndex.insert(key, i);
    }
    // Maps are usable from here on: clear the dirty flag BEFORE resolving
    // so resolveLinkTarget takes its hash branches during the rebuild too.
    m_linkIndexesDirty = false;
    // Resolve every link once against the path maps above; queries after
    // this are map lookups instead of O(pages x links x pages) scans.
    for (int i = 0; i < m_pageIndex.size(); ++i) {
        PageEntry &entry = m_pageIndex[i];
        entry.resolvedLinks.clear();
        entry.resolvedLinks.reserve(entry.linkTargets.size());
        for (const QString &raw : entry.linkTargets)
            entry.resolvedLinks.append(resolveLinkTarget(raw, &entry));
    }
    m_backlinkIndex.clear();
    for (int i = 0; i < m_pageIndex.size(); ++i) {
        const PageEntry &entry = m_pageIndex.at(i);
        QSet<QString> seen;
        for (const QString &resolved : entry.resolvedLinks) {
            if (resolved.isEmpty() || resolved == entry.path || seen.contains(resolved))
                continue;
            seen.insert(resolved);
            m_backlinkIndex[resolved].append(i);
        }
    }
    m_linkIndexesDirty = false;
}

void VaultManager::ensureLinkIndexes() const {
    if (m_linkIndexesDirty)
        rebuildLinkIndexes();
}

void VaultManager::incrementalRefresh() {
    // Fast path: the file set is unchanged, so only revalidate entries whose
    // files moved (mtime/size) instead of re-reading the whole vault.
    QDir root(m_vaultDir);
    if (!root.exists()) {
        refresh();
        return;
    }
    QSet<QString> knownPaths;
    QSet<QString> knownCollections;
    for (const PageEntry &entry : m_pageIndex) {
        knownPaths.insert(entry.path);
        knownCollections.insert(entry.collection);
    }
    QSet<QString> diskPaths;
    QSet<QString> diskCollections;
    const VaultScan scan = scanVault();
    for (const ScanHit &hit : scan.pages)
        diskPaths.insert(hit.relPath);
    for (const QString &collection : scan.collections)
        diskCollections.insert(collection);
    if (knownPaths != diskPaths || knownCollections != diskCollections) {
        refresh();
        return;
    }
    // ensureIndexFresh maintains the link indexes in place for content
    // edits and sets the dirty flag itself when it cannot (deletions), so
    // a changed entry no longer forces a full-graph rebuild here.
    // No change reported and the file set is unchanged (checked above):
    // m_collections already matches the index, so stay silent instead of
    // rebuilding it and emitting a spurious vaultChanged. Watcher ticks
    // for history/temp files land here.
    if (!ensureIndexFresh())
        return;
    QList<const PageEntry *> entries;
    for (const PageEntry &entry : m_pageIndex)
        entries.append(&entry);
    std::sort(entries.begin(), entries.end(), [](const PageEntry *a, const PageEntry *b) {
        if (a->collection != b->collection)
            return a->collection.compare(b->collection, Qt::CaseInsensitive) < 0;
        return a->updatedAtMs > b->updatedAtMs;
    });
    QVariantList result;
    QString currentCollection;
    QVariantList pages;
    const auto flushCollection = [&]() {
        if (currentCollection.isEmpty())
            return;
        result.append(QVariantMap{
            {QStringLiteral("name"), currentCollection},
            {QStringLiteral("pages"), pages},
        });
        pages.clear();
    };
    for (const PageEntry *entry : entries) {
        if (entry->collection != currentCollection) {
            flushCollection();
            currentCollection = entry->collection;
        }
        pages.append(pageMapFor(*entry));
    }
    flushCollection();
    m_collections = result;
    emit vaultChanged();
}

QVariantList VaultManager::backlinksFor(const QString &path) {
    ensureIndexFresh();
    ensureLinkIndexes();
    const PageEntry *target = findEntryForPath(path);
    QVariantList result;
    if (!target)
        return result;
    const int selfIndex = m_pageIndex.isEmpty() ? -1 : int(target - m_pageIndex.constData());
    const auto it = m_backlinkIndex.constFind(target->path);
    if (it == m_backlinkIndex.constEnd())
        return result;
    for (int idx : it.value()) {
        if (idx == selfIndex)
            continue;
        result.append(pageMapFor(m_pageIndex.at(idx)));
    }
    return result;
}

QVariantList VaultManager::outgoingLinksFor(const QString &path) {
    ensureIndexFresh();
    ensureLinkIndexes();
    const PageEntry *source = findEntryForPath(path);
    QVariantList result;
    if (!source)
        return result;
    QStringList seen;
    for (const QString &resolved : source->resolvedLinks) {
        if (resolved.isEmpty() || resolved == source->path || seen.contains(resolved))
            continue;
        seen.append(resolved);
        if (const PageEntry *entry = findEntryForPath(resolved))
            result.append(pageMapFor(*entry));
    }
    return result;
}

QVariantList VaultManager::outgoingLinkTargetsFor(const QString &path) {
    ensureIndexFresh();
    ensureLinkIndexes();
    const PageEntry *source = findEntryForPath(path);
    QVariantList result;
    if (!source)
        return result;
    for (int i = 0; i < source->linkTargets.size(); ++i) {
        const QString resolved = i < source->resolvedLinks.size()
                                   ? source->resolvedLinks.at(i)
                                   : resolveLinkTarget(source->linkTargets.at(i), source);
        result.append(QVariantMap{
            {QStringLiteral("target"), source->linkTargets.at(i)},
            {QStringLiteral("path"), resolved},
            {QStringLiteral("resolved"), !resolved.isEmpty()},
        });
    }
    return result;
}

// One-element list holding {"nodes": [...], "edges": [...]}; see the header.
// Nodes follow index order and cover every indexed page. linksOut counts
// distinct resolved non-self targets (matching the edges emitted from the
// node), linksIn reuses the backlink index size, which already counts
// distinct source pages and excludes self-links.
QVariantList VaultManager::graphData() const {
    ensureIndexFresh();
    ensureLinkIndexes();

    QSet<QString> knownPaths;
    for (const PageEntry &entry : m_pageIndex)
        knownPaths.insert(entry.path);

    QVariantList nodes;
    QVariantList edges;
    for (const PageEntry &entry : m_pageIndex) {
        QSet<QString> seenTargets;
        for (const QString &resolved : entry.resolvedLinks) {
            if (resolved.isEmpty() || resolved == entry.path || !knownPaths.contains(resolved)
                    || seenTargets.contains(resolved))
                continue;
            seenTargets.insert(resolved);
            edges.append(QVariantMap{
                {QStringLiteral("source"), entry.path},
                {QStringLiteral("target"), resolved},
            });
        }
        const auto backlinks = m_backlinkIndex.constFind(entry.path);
        nodes.append(QVariantMap{
            {QStringLiteral("path"), entry.path},
            {QStringLiteral("fileUrl"), QUrl::fromLocalFile(m_vaultDir + QLatin1Char('/') + entry.path).toString()},
            {QStringLiteral("title"), entry.title},
            {QStringLiteral("collection"), entry.collection},
            {QStringLiteral("linksOut"), int(seenTargets.size())},
            {QStringLiteral("linksIn"), backlinks == m_backlinkIndex.constEnd() ? 0 : int(backlinks.value().size())},
        });
    }
    QVariantList result;
    result.append(QVariantMap{
        {QStringLiteral("nodes"), nodes},
        {QStringLiteral("edges"), edges},
    });
    return result;
}

QVariantList VaultManager::recentPages(int limit) {
    ensureIndexFresh();
    QList<const PageEntry *> entries;
    for (const PageEntry &entry : m_pageIndex)
        entries.append(&entry);
    const int wanted = limit > 0 ? limit : 10;
    const auto byRecent = [](const PageEntry *a, const PageEntry *b) {
        if (a->updatedAtMs != b->updatedAtMs)
            return a->updatedAtMs > b->updatedAtMs;
        return a->title.compare(b->title, Qt::CaseInsensitive) < 0;
    };
    if (entries.size() > wanted)
        std::partial_sort(entries.begin(), entries.begin() + wanted, entries.end(), byRecent);
    else
        std::sort(entries.begin(), entries.end(), byRecent);
    QVariantList result;
    for (const PageEntry *entry : entries) {
        if (result.size() >= wanted)
            break;
        result.append(pageMapFor(*entry));
    }
    return result;
}

namespace {

QString cleanVaultRelPath(const QString &relPath) {
    const QString cleaned = QDir::cleanPath(relPath.trimmed());
    if (cleaned.isEmpty() || cleaned.startsWith(QStringLiteral("../"))
        || cleaned.startsWith(QLatin1Char('/')) || cleaned == QStringLiteral("."))
        return {};
    return cleaned;
}

QString historyDirName(const QString &relPath) {
    return QString::fromLatin1(QCryptographicHash::hash(relPath.toUtf8(), QCryptographicHash::Sha1).toHex());
}

QRegularExpression versionFileRe()
{
    static const QRegularExpression re(QStringLiteral("^(\\d+)-([0-9a-f]{64})\\.md$"));
    return re;
}

void prunePageHistory(const QDir &dir) {
    // Retention mirrors the sync daemon's pruneHistory (sync-daemon/server.ts)
    // exactly, constants included, so both sides thin the shared history dir
    // the same way: newest 10 always (subject to the absolute max age below);
    // then a version is kept only if it is >=60s older than the last kept
    // newer one within 24h of the newest version, or >=24h older than it
    // beyond that; hard cap 200/page. Independently of thinning, versions
    // older than HISTORY_MAX_AGE_MS (30 days, by their embedded timestamp)
    // are always dropped, newest-10 exemption or not, so the check runs
    // first and there is no small-dir early return.
    constexpr int keepNewest = 10;
    constexpr qint64 recentWindowMs = 24 * 60 * 60 * 1000LL;
    constexpr qint64 recentMinGapMs = 60 * 1000LL;
    constexpr qint64 oldMinGapMs = 24 * 60 * 60 * 1000LL;
    constexpr int versionLimit = 200;
    constexpr qint64 historyMaxAgeMs = 30LL * 24 * 60 * 60 * 1000; // HISTORY_MAX_AGE_MS
    struct VersionEntry {
        qint64 updatedAtMs;
        qint64 fileMtimeMs;
        QString name;
    };
    QList<VersionEntry> versions;
    for (const QString &name : dir.entryList({QStringLiteral("*.md")}, QDir::Files)) {
        const QRegularExpressionMatch match = versionFileRe().match(name);
        if (!match.hasMatch())
            continue;
        const QFileInfo info(dir.filePath(name));
        versions.append({match.captured(1).toLongLong(),
                         info.lastModified().isValid() ? info.lastModified().toMSecsSinceEpoch() : 0,
                         name});
    }
    if (versions.isEmpty())
        return;
    std::sort(versions.begin(), versions.end(), [](const VersionEntry &a, const VersionEntry &b) {
        if (a.updatedAtMs != b.updatedAtMs)
            return a.updatedAtMs > b.updatedAtMs;
        if (a.fileMtimeMs != b.fileMtimeMs)
            return a.fileMtimeMs > b.fileMtimeMs;
        return a.name > b.name;
    });
    const qint64 newestMs = versions.first().updatedAtMs;
    const qint64 maxAgeCutoffMs = QDateTime::currentMSecsSinceEpoch() - historyMaxAgeMs;
    QSet<QString> keepNames;
    qint64 lastKeptMs = 0;
    bool haveKept = false;
    for (const VersionEntry &version : versions) {
        // Sorted newest first, so every later version is at least as old:
        // past the absolute max age nothing further is kept.
        if (version.updatedAtMs < maxAgeCutoffMs)
            break;
        if (keepNames.size() >= versionLimit)
            break;
        if (keepNames.size() < keepNewest || !haveKept) {
            keepNames.insert(version.name);
            lastKeptMs = version.updatedAtMs;
            haveKept = true;
            continue;
        }
        const qint64 minGapMs = newestMs - version.updatedAtMs <= recentWindowMs ? recentMinGapMs : oldMinGapMs;
        if (lastKeptMs - version.updatedAtMs >= minGapMs) {
            keepNames.insert(version.name);
            lastKeptMs = version.updatedAtMs;
        }
    }
    for (const VersionEntry &version : versions) {
        if (!keepNames.contains(version.name))
            QFile::remove(dir.filePath(version.name));
    }
}

// Carry one page's history dir to its new path's, mirroring the daemon's
// rename merge: rename the dir when the target has none; when both exist,
// move the non-colliding files (a colliding filename is identical content,
// timestamp+sha256) and drop the source dir. Best-effort, then pruned with
// the unified retention above.
void carryPageHistory(const QString &vaultDir, const QString &fromRel, const QString &toRel) {
    const QDir historyRoot = QDir(vaultDir).filePath(QStringLiteral(".notesmex-sync/history"));
    const QString fromName = historyDirName(fromRel);
    const QString toName = historyDirName(toRel);
    if (fromName == toName || !QDir(historyRoot.filePath(fromName)).exists())
        return;
    if (!QDir(historyRoot.filePath(toName)).exists()) {
        QDir root = historyRoot;
        if (root.rename(fromName, toName))
            prunePageHistory(QDir(historyRoot.filePath(toName)));
        return;
    }
    QDir fromDir(historyRoot.filePath(fromName));
    const QDir toDir(historyRoot.filePath(toName));
    for (const QString &name : fromDir.entryList(QDir::Files | QDir::NoDotAndDotDot)) {
        const QString dest = toDir.filePath(name);
        if (!QFile::exists(dest))
            QFile::rename(fromDir.filePath(name), dest);
    }
    fromDir.removeRecursively();
    prunePageHistory(toDir);
}

} // namespace

void VaultManager::snapshotForHistory(const QString &relPath) {
    const QString rel = cleanVaultRelPath(relPath);
    if (rel.isEmpty())
        return;
    const QString absPath = QDir(m_vaultDir).filePath(rel);
    const QFileInfo info(absPath);
    if (!info.isFile())
        return;
    QFile file(absPath);
    if (!file.open(QIODevice::ReadOnly))
        return;
    const QByteArray bytes = file.readAll();
    file.close();

    const QString sha = QString::fromLatin1(
        QCryptographicHash::hash(bytes, QCryptographicHash::Sha256).toHex());
    const QDir histDir = QDir(m_vaultDir).filePath(
        QStringLiteral(".notesmex-sync/history/") + historyDirName(rel));
    QDir().mkpath(histDir.absolutePath());
    const QString fileName = QStringLiteral("%1-%2.md")
                                 .arg(info.lastModified().toMSecsSinceEpoch()).arg(sha);
    const QString dest = histDir.filePath(fileName);
    if (QFile::exists(dest))
        return;
    const QString tmp = dest + QStringLiteral(".tmp-")
                        + QString::number(QCoreApplication::applicationPid());
    QFile out(tmp);
    if (!out.open(QIODevice::WriteOnly))
        return;
    out.write(bytes);
    out.close();
    QFile::rename(tmp, dest);
    prunePageHistory(histDir);
}

void VaultManager::snapshotForFileUrl(const QUrl &url) {
    if (!url.isLocalFile())
        return;
    const QString absPath = QDir::cleanPath(url.toLocalFile());
    const QString vaultAbs = QDir(m_vaultDir).absolutePath();
    if (!absPath.startsWith(vaultAbs + QLatin1Char('/'), Qt::CaseInsensitive))
        return;
    snapshotForHistory(absPath.mid(vaultAbs.size() + 1));
}

QVariantList VaultManager::pageHistory(const QString &relPath) {
    QVariantList result;
    const QString rel = cleanVaultRelPath(relPath);
    if (rel.isEmpty())
        return result;
    const QDir histDir = QDir(m_vaultDir).filePath(
        QStringLiteral(".notesmex-sync/history/") + historyDirName(rel));
    QList<QVariantMap> entries;
    for (const QString &name : histDir.entryList({QStringLiteral("*.md")}, QDir::Files)) {
        const QRegularExpressionMatch match = versionFileRe().match(name);
        if (!match.hasMatch())
            continue;
        const QFileInfo info(histDir.filePath(name));
        entries.append({
            {QStringLiteral("id"), name.left(name.size() - 3)},
            {QStringLiteral("updatedAtMs"), match.captured(1).toLongLong()},
            {QStringLiteral("sha256"), match.captured(2)},
            {QStringLiteral("sizeBytes"), info.size()},
        });
    }
    std::sort(entries.begin(), entries.end(), [](const QVariantMap &a, const QVariantMap &b) {
        return a.value(QStringLiteral("updatedAtMs")).toLongLong()
               > b.value(QStringLiteral("updatedAtMs")).toLongLong();
    });
    for (const QVariantMap &entry : entries)
        result.append(entry);
    return result;
}

bool VaultManager::restoreVersion(const QString &relPath, const QString &versionId) {
    static const QRegularExpression idRe(QStringLiteral("^\\d+-[0-9a-f]{64}$"));
    if (!idRe.match(versionId).hasMatch())
        return false;
    const QString rel = cleanVaultRelPath(relPath);
    if (rel.isEmpty())
        return false;
    const QDir histDir = QDir(m_vaultDir).filePath(
        QStringLiteral(".notesmex-sync/history/") + historyDirName(rel));
    QFile versionFile(histDir.filePath(versionId + QStringLiteral(".md")));
    if (!versionFile.open(QIODevice::ReadOnly))
        return false;
    const QByteArray bytes = versionFile.readAll();
    versionFile.close();

    snapshotForHistory(rel);

    const QString absPath = QDir(m_vaultDir).filePath(rel);
    QDir().mkpath(QFileInfo(absPath).absolutePath());
    QSaveFile out(absPath);
    if (!out.open(QIODevice::WriteOnly))
        return false;
    out.write(bytes);
    if (!out.commit())
        return false;
    refresh();
    return true;
}

QString VaultManager::pageVersionPreview(const QString &relPath, const QString &versionId) {
    static const QRegularExpression idRe(QStringLiteral("^\\d+-[0-9a-f]{64}$"));
    if (!idRe.match(versionId).hasMatch())
        return {};
    const QString rel = cleanVaultRelPath(relPath);
    if (rel.isEmpty())
        return {};
    const QDir histDir = QDir(m_vaultDir).filePath(
        QStringLiteral(".notesmex-sync/history/") + historyDirName(rel));
    QFile file(histDir.filePath(versionId + QStringLiteral(".md")));
    if (!file.open(QIODevice::ReadOnly))
        return {};
    return QString::fromUtf8(file.readAll()).left(400);
}

bool VaultManager::renamePage(const QString &relPath, const QString &newName) {
    const QString rel = cleanVaultRelPath(relPath);
    const QString clean = sanitizeSegment(newName);
    if (rel.isEmpty() || clean.isEmpty())
        return false;
    const QStringList parts = rel.split(QLatin1Char('/'));
    if (parts.size() < 2)
        return false;
    const QString fileName = clean.endsWith(QStringLiteral(".md"))
                                 ? clean : clean + QStringLiteral(".md");
    // Same-parent rename at any depth: swap only the basename.
    const QString newRel = rel.left(rel.lastIndexOf(QLatin1Char('/'))) + QLatin1Char('/') + fileName;
    return renameInternal(rel, newRel);
}

bool VaultManager::movePage(const QString &fromRelPath, const QString &toRelPath) {
    // Packet N4: sanitize every segment of both paths; no same-collection
    // restriction in the packet (the daemon rename core is path-generic),
    // so collection and folder may both change. The source must name an
    // indexed page (".md" required, as in deletePage); the target follows
    // the creation-side rule and gains ".md" when absent.
    QStringList fromParts = sanitizePathSegments(fromRelPath);
    QStringList toParts = sanitizePathSegments(toRelPath);
    if (fromParts.size() < 2 || toParts.size() < 2)
        return false;
    if (!fromParts.last().endsWith(QStringLiteral(".md")))
        return false;
    if (!toParts.last().endsWith(QStringLiteral(".md")))
        toParts[toParts.size() - 1] += QStringLiteral(".md");
    const QString fromRel = fromParts.join(QLatin1Char('/'));
    const QString toRel = toParts.join(QLatin1Char('/'));
    if (fromRel == toRel)
        return false; // Target exists (it is the source); no self-move.
    return renameInternal(fromRel, toRel);
}

bool VaultManager::renameInternal(const QString &rel, const QString &newRel) {
    const QStringList parts = rel.split(QLatin1Char('/'));
    if (newRel == rel)
        return true;
    const QString absOld = QDir(m_vaultDir).filePath(rel);
    const QString absNew = QDir(m_vaultDir).filePath(newRel);
    if (!QFileInfo::exists(absOld) || QFileInfo::exists(absNew))
        return false;

    snapshotForHistory(rel);
    // Cross-folder moves may target a parent that does not exist yet;
    // same-parent renames already have theirs, so this is a no-op there.
    QDir().mkpath(QFileInfo(absNew).absolutePath());
    if (!QFile::rename(absOld, absNew))
        return false;

    // History follows the page locally regardless of the daemon call below;
    // the daemon carries its own copy of the same shared dir when it can.
    carryPageHistory(m_vaultDir, rel, newRel);
    notifyDaemonOfRename(rel, newRel);

    // Rewrite links that pointed at the old name across the vault:
    // [[wikilinks]] in bare, vault-path, ".md" and "#heading"/"|alias"
    // forms, and markdown links [text](dest.md). Matching is
    // case-insensitive on the basename. A bare basename is rewritten
    // only when it named this page unambiguously (no other page shares
    // it -- the [[Name]] rule this extends); a directory-prefixed
    // target only when it resolves to the old vault path (vault-relative,
    // or "./"/"../" relative to the linking page's collection), so a
    // same-named page in another folder keeps its links. Rewrites swap
    // just the basename, preserving any directory prefix, the ".md"
    // suffix as written, and any anchor/query/alias/title.
    const QString oldNoExt = withoutMdSuffix(rel);
    const QString newNoExt = withoutMdSuffix(newRel);
    const QString oldBase = withoutMdSuffix(QFileInfo(rel).fileName());
    const QString newBase = withoutMdSuffix(QFileInfo(newRel).fileName());
    ensureIndexFresh();
    bool baseUnique = true;
    for (const PageEntry &entry : m_pageIndex) {
        if (entry.path != rel
                && withoutMdSuffix(entry.name).compare(oldBase, Qt::CaseInsensitive) == 0)
            baseUnique = false;
    }
    const QString oldNoExtLower = oldNoExt.toLower();

    // The rewritten target when it points at the renamed page, else the
    // target unchanged.
    const auto rewriteTarget = [this, &oldNoExtLower, &oldBase, &newBase, &newNoExt, baseUnique](
                                   const QString &target, const QString &sourceCollection,
                                   bool requireMdSuffix) -> QString {
        // Split any "?query"/"#anchor" tail off first; it rides along.
        int cut = target.size();
        const int hashAt = target.indexOf(QLatin1Char('#'));
        if (hashAt >= 0)
            cut = qMin(cut, hashAt);
        const int queryAt = target.indexOf(QLatin1Char('?'));
        if (queryAt >= 0)
            cut = qMin(cut, queryAt);
        const QString core = target.left(cut);
        const QString tail = target.mid(cut);
        if (core.isEmpty()
                || (requireMdSuffix && !core.endsWith(QStringLiteral(".md"), Qt::CaseInsensitive)))
            return target;

        // Match against a cleaned copy (percent-decoded, leading '/'
        // and "." segments collapsed, a file:/absolute vault path made
        // relative); the as-written prefix below is what gets preserved.
        QString forMatch = core;
        if (forMatch.startsWith(QStringLiteral("file:"), Qt::CaseInsensitive)) {
            const QUrl url(forMatch);
            if (url.isLocalFile())
                forMatch = url.toLocalFile();
        }
        if (QFileInfo(forMatch).isAbsolute()
                && forMatch.startsWith(m_vaultAbsPath + QLatin1Char('/'), Qt::CaseInsensitive))
            forMatch = forMatch.mid(m_vaultAbsPath.size() + 1);
        const QString cleanedNoExt = withoutMdSuffix(cleanLinkTarget(forMatch));
        const bool matchedFullPath =
            !cleanedNoExt.isEmpty() && cleanedNoExt.toLower() == oldNoExtLower;
        bool pointedAtOld = matchedFullPath;
        if (!pointedAtOld
                && (core.startsWith(QStringLiteral("./")) || core.startsWith(QStringLiteral("../")))) {
            // Relative to the linking page's collection, like the
            // markdown file it sits in.
            const QString resolved = QDir::cleanPath(sourceCollection + QLatin1Char('/') + cleanedNoExt);
            pointedAtOld = resolved.toLower() == oldNoExtLower;
        } else if (!pointedAtOld && !cleanedNoExt.contains(QLatin1Char('/'))) {
            pointedAtOld = baseUnique && cleanedNoExt.compare(oldBase, Qt::CaseInsensitive) == 0;
        }
        if (!pointedAtOld)
            return target;

        const int slashAt = core.lastIndexOf(QLatin1Char('/'));
        const QString prefix = slashAt >= 0 ? core.left(slashAt + 1) : QString();
        const QString base = core.mid(slashAt + 1);
        const QString ext = base.endsWith(QStringLiteral(".md"), Qt::CaseInsensitive) ? base.right(3)
                                                                                        : QString();
        // A directory-qualified link that matched the old full path takes
        // the new full path (packet N4 oldNoExt -> newNoExt): preserving
        // the as-written prefix would strand it in the old folder after
        // a cross-folder move. Same-parent renames are unaffected (the
        // two forms coincide there). file:/absolute forms keep the
        // prefix-preserve rule so their scheme/path spelling survives.
        if (matchedFullPath && slashAt >= 0
                && !core.startsWith(QStringLiteral("file:"), Qt::CaseInsensitive)
                && !QFileInfo(core).isAbsolute())
            return newNoExt + ext + tail;
        return prefix + newBase + ext + tail;
    };

    const auto rewritePlainText = [&rewriteTarget](const QString &bodyIn,
                                                   const QString &sourceCollection) -> QString {
        QString rewritten = bodyIn;
        // Wikilinks first, then markdown links; each pass rebuilds the
        // text match by match so unmatched links stay byte-identical.
        static const QRegularExpression wikiLinkRe(
            QStringLiteral("(\\[\\[\\s*)([^\\]|#]+?)(\\s*)(#[^\\]|]*)?(\\|[^\\]]*)?(\\]\\])"));
        {
            QString out;
            int last = 0;
            auto matches = wikiLinkRe.globalMatch(rewritten);
            while (matches.hasNext()) {
                const QRegularExpressionMatch match = matches.next();
                out += rewritten.mid(last, match.capturedStart() - last);
                const QString rawTarget = match.captured(2);
                const QString trimmed = rawTarget.trimmed();
                const QString replaced = rewriteTarget(trimmed, sourceCollection, false);
                if (replaced == trimmed) {
                    out += match.captured(0);
                } else {
                    int lead = 0;
                    while (lead < rawTarget.size() && rawTarget.at(lead).isSpace())
                        ++lead;
                    int trail = rawTarget.size();
                    while (trail > lead && rawTarget.at(trail - 1).isSpace())
                        --trail;
                    out += match.captured(1) + rawTarget.left(lead) + replaced + rawTarget.mid(trail)
                           + match.captured(3) + match.captured(4) + match.captured(5)
                           + match.captured(6);
                }
                last = match.capturedEnd();
            }
            out += rewritten.mid(last);
            rewritten = out;
        }
        static const QRegularExpression markdownLinkRe(
            QStringLiteral("(!?\\[[^\\]]*\\]\\(\\s*)(<[^>\\n]+>|[^\\s)]+)(\\s+(?:\"[^\"]*\"|'[^']*')\\s*|\\s*)(\\))"));
        {
            QString out;
            int last = 0;
            auto matches = markdownLinkRe.globalMatch(rewritten);
            while (matches.hasNext()) {
                const QRegularExpressionMatch match = matches.next();
                out += rewritten.mid(last, match.capturedStart() - last);
                const QString dest = match.captured(2);
                const bool angled = dest.startsWith(QLatin1Char('<')) && dest.endsWith(QLatin1Char('>'));
                const QString inner = angled ? dest.mid(1, dest.size() - 2) : dest;
                const QString replaced = rewriteTarget(inner.trimmed(), sourceCollection, true);
                if (replaced == inner.trimmed()) {
                    out += match.captured(0);
                } else {
                    out += match.captured(1)
                           + (angled ? QStringLiteral("<") + replaced + QStringLiteral(">") : replaced)
                           + match.captured(3) + match.captured(4);
                }
                last = match.capturedEnd();
            }
            out += rewritten.mid(last);
            rewritten = out;
        }
        return rewritten;
    };

    // Fence-aware driver: the indexer reads tags/links from
    // fence-stripped text (stripFencedCodeBlocks), so a [[Old]] or
    // [x](Old.md) quoted inside a fenced code block is a code sample,
    // not a link, and must survive the rename byte-for-byte. Split the
    // body at fence lines using exactly stripFencedCodeBlocks' rules
    // (the trimmed line's leading run of >=3 '`' or '~' opens a fence;
    // it closes on the same marker with a run at least as long; an
    // unclosed fence runs to EOF) and run the rewrite passes only
    // over the segments outside fences. Fence segments (delimiters,
    // info strings and interiors) are copied verbatim.
    const auto rewriteBody = [&rewritePlainText](const QString &bodyIn,
                                                 const QString &sourceCollection) -> QString {
        QString out;
        qsizetype segStart = 0; // start of the current outside-fence segment
        qsizetype fenceStart = 0; // start of the current fence segment (valid while inFence)
        QChar fenceMarker;
        int fenceLength = 0;
        qsizetype lineStart = 0;
        while (lineStart <= bodyIn.size()) {
            const qsizetype nl = bodyIn.indexOf(QLatin1Char('\n'), lineStart);
            const qsizetype lineEnd = nl < 0 ? bodyIn.size() : nl;
            const QString trimmed = bodyIn.mid(lineStart, lineEnd - lineStart).trimmed();
            const QChar first = trimmed.isEmpty() ? QChar() : trimmed.at(0);
            int run = 0;
            while (run < trimmed.size() && trimmed.at(run) == first)
                ++run;
            const bool fenceLine = (first == QLatin1Char('`') || first == QLatin1Char('~')) && run >= 3;
            if (fenceMarker.isNull()) {
                if (fenceLine) {
                    out += rewritePlainText(bodyIn.mid(segStart, lineStart - segStart), sourceCollection);
                    fenceMarker = first;
                    fenceLength = run;
                    fenceStart = lineStart;
                }
            } else if (fenceLine && first == fenceMarker && run >= fenceLength) {
                const qsizetype next = nl < 0 ? bodyIn.size() : nl + 1;
                out += bodyIn.mid(fenceStart, next - fenceStart);
                fenceMarker = QChar();
                fenceLength = 0;
                segStart = next;
            }
            if (nl < 0)
                break;
            lineStart = nl + 1;
        }
        if (!fenceMarker.isNull())
            out += bodyIn.mid(fenceStart);
        else
            out += rewritePlainText(bodyIn.mid(segStart), sourceCollection);
        return out;
    };

    const QList<PageEntry> entries = m_pageIndex;
    QSet<QString> processed;
    const auto processFile = [&](const QString &entryRel, const QString &sourceCollection) {
        processed.insert(entryRel);
        const QString absPath = QDir(m_vaultDir).filePath(entryRel);
        QFile file(absPath);
        if (!file.open(QIODevice::ReadOnly))
            return;
        const QString body = QString::fromUtf8(file.readAll());
        file.close();
        const QString rewritten = rewriteBody(body, sourceCollection);
        if (rewritten == body)
            return;
        snapshotForHistory(entryRel);
        QSaveFile out(absPath);
        if (out.open(QIODevice::WriteOnly)) {
            out.write(rewritten.toUtf8());
            out.commit();
        }
    };
    for (const PageEntry &entry : entries) {
        const QString entryRel = entry.path == rel ? newRel : entry.path;
        processFile(entryRel, entry.collection);
    }
    // ensureIndexFresh above may have erased the renamed page's entry
    // (its old path no longer exists), dropping its self-links from the
    // loop; process the renamed file itself when that happened.
    if (!processed.contains(newRel))
        processFile(newRel, parts.first());
    refresh();
    return true;
}

QString VaultManager::resolveWikilink(const QString &target, const QString &sourceRelPath) {
    QString clean = target.trimmed();
    const int hash = clean.indexOf(QLatin1Char('#'));
    if (hash > 0)
        clean = clean.left(hash);
    const PageEntry *source = sourceRelPath.isEmpty() ? nullptr : findEntryForPath(sourceRelPath);
    return resolveLinkTarget(clean, source);
}

void VaultManager::notifyDaemonOfVaultMoved() {
    // The vault was just renamed to notesmex. An already-running daemon
    // pinned to the old path must adopt the new directory; if no daemon is
    // listening the request fails silently and its next request re-resolves.
    QNetworkRequest req(QUrl(daemonBaseUrl() + QStringLiteral("/local/vault-moved")));
    applyLocalAdminHeader(req);
    req.setTransferTimeout(localSyncTimeoutMs);
    req.setHeader(QNetworkRequest::ContentTypeHeader, QStringLiteral("application/json"));
    QNetworkReply *reply = m_network.post(req, QByteArrayLiteral("{}"));
    connect(reply, &QNetworkReply::finished, this, [this, reply]() {
        const int status = reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt();
        reply->deleteLater();
        if (status >= 200 && status < 300)
            refreshSyncStatus();
    });
}

void VaultManager::notifyDaemonOfRename(const QString &fromRel, const QString &toRel) {
    // Loopback /local adopt route, authenticated like the other /local
    // calls. Fired after the local rename + history carry, so the daemon
    // sees from-missing/to-exists and adopts it.
    QNetworkRequest req(QUrl(daemonBaseUrl() + QStringLiteral("/local/page/rename")));
    applyLocalAdminHeader(req);
    req.setTransferTimeout(localSyncTimeoutMs);
    req.setHeader(QNetworkRequest::ContentTypeHeader, QStringLiteral("application/json"));
    const QJsonObject payload{
        {QStringLiteral("from"), fromRel},
        {QStringLiteral("to"), toRel},
        {QStringLiteral("force"), false},
    };
    QNetworkReply *reply = m_network.post(req, QJsonDocument(payload).toJson(QJsonDocument::Compact));
    connect(reply, &QNetworkReply::finished, this, [this, reply, toRel]() {
        const int status = reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt();
        reply->deleteLater();
        if (status >= 200 && status < 300)
            return;
        // Never retry a 409 with force: the local rename already landed, so
        // surface the conflict instead of overwriting the daemon's target.
        if (status == 409) {
            m_syncError = QStringLiteral("Sync daemon reported a rename conflict for '%1'; not forced, "
                                         "the phone copy may differ.").arg(toRel);
        } else if (status > 0) {
            m_syncError = QStringLiteral("Sync daemon rejected the rename to '%1' (HTTP %2); "
                                         "the phone may still show the old name.").arg(toRel).arg(status);
        } else {
            m_syncError = QStringLiteral("Sync daemon could not be reached to rename '%1'; "
                                         "the phone may still show the old name.").arg(toRel);
        }
        emit syncChanged();
    });
}

void VaultManager::notifyDaemonOfDelete(const QString &relPath) {
    // Loopback /local adopt route, authenticated like the other /local
    // calls. Fired after the local snapshot + unlink, so the daemon sees
    // the path missing on disk and tombstones it.
    QNetworkRequest req(QUrl(daemonBaseUrl() + QStringLiteral("/local/page/delete")));
    applyLocalAdminHeader(req);
    req.setTransferTimeout(localSyncTimeoutMs);
    req.setHeader(QNetworkRequest::ContentTypeHeader, QStringLiteral("application/json"));
    const QJsonObject payload{
        {QStringLiteral("path"), relPath},
    };
    QNetworkReply *reply = m_network.post(req, QJsonDocument(payload).toJson(QJsonDocument::Compact));
    connect(reply, &QNetworkReply::finished, this, [this, reply, relPath]() {
        const int status = reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt();
        reply->deleteLater();
        if (status >= 200 && status < 300)
            return;
        // Adopt routes have no 409 semantics: any non-2xx is surfaced.
        if (status > 0) {
            m_syncError = QStringLiteral("Sync daemon rejected the delete of '%1' (HTTP %2); "
                                         "the phone may still show the deleted page.").arg(relPath).arg(status);
        } else {
            m_syncError = QStringLiteral("Sync daemon could not be reached to delete '%1'; "
                                         "the phone may still show the deleted page.").arg(relPath);
        }
        emit syncChanged();
    });
}

void VaultManager::refreshSyncStatus() {
    QNetworkRequest req(QUrl(daemonBaseUrl() + QStringLiteral("/local/status")));
    applyLocalAdminHeader(req);
    req.setTransferTimeout(localSyncTimeoutMs);
    QNetworkReply *reply = m_network.get(req);
    connect(reply, &QNetworkReply::finished, this, [this, reply]() {
        const QByteArray body = reply->readAll();
        const auto err = reply->error();
        const int status = reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt();
        reply->deleteLater();

        if (status == 401) {
            m_syncOnline = false;
            m_syncError = QStringLiteral("Sync daemon rejected local credentials (HTTP 401); "
                                         "update/restart both apps.");
            emit syncChanged();
            return;
        }
        if (err != QNetworkReply::NoError) {
            m_syncOnline = false;
            m_syncError = QStringLiteral("Sync daemon is not running on port %1.").arg(m_syncPort);
            emit syncChanged();
            return;
        }

        const QJsonObject obj = QJsonDocument::fromJson(body).object();
        m_syncOnline = obj.value(QStringLiteral("ok")).toBool();
        m_shareAiOnPair = obj.value(QStringLiteral("shareAiOnPair")).toBool(false);
        m_syncError.clear();

        m_syncUrls.clear();
        for (const QJsonValue &v : obj.value(QStringLiteral("urls")).toArray())
            m_syncUrls.append(v.toString());

        m_pairedDevices.clear();
        for (const QJsonValue &v : obj.value(QStringLiteral("pairedDevices")).toArray()) {
            const QJsonObject d = v.toObject();
            m_pairedDevices.append(QVariantMap{
                {QStringLiteral("id"), d.value(QStringLiteral("id")).toString()},
                {QStringLiteral("name"), d.value(QStringLiteral("name")).toString()},
                {QStringLiteral("createdAtMs"), d.value(QStringLiteral("createdAtMs")).toDouble()},
                {QStringLiteral("lastSeenMs"), d.value(QStringLiteral("lastSeenMs")).toDouble()},
            });
        }
        emit syncChanged();
    });
}

void VaultManager::generatePairQr() {
    QNetworkRequest req(QUrl(daemonBaseUrl() + QStringLiteral("/local/pair-qr")));
    applyLocalAdminHeader(req);
    req.setTransferTimeout(localSyncTimeoutMs);
    req.setHeader(QNetworkRequest::ContentTypeHeader, QStringLiteral("application/json"));
    QNetworkReply *reply = m_network.post(req, QByteArray("{}"));
    connect(reply, &QNetworkReply::finished, this, [this, reply]() {
        const QByteArray body = reply->readAll();
        const auto err = reply->error();
        const int status = reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt();
        reply->deleteLater();

        if (status == 401) {
            m_syncOnline = false;
            m_syncError = QStringLiteral("Sync daemon rejected local credentials (HTTP 401); "
                                         "update/restart both apps.");
            emit syncChanged();
            return;
        }
        if (err != QNetworkReply::NoError) {
            m_syncOnline = false;
            m_syncError = QStringLiteral("Sync daemon offline. Run bin/install-sync-service to start it.");
            emit syncChanged();
            return;
        }

        const QJsonObject obj = QJsonDocument::fromJson(body).object();
        m_syncOnline = true;
        m_syncError.clear();
        m_pairShortCode = obj.value(QStringLiteral("shortCode")).toString();
        m_pairPayload = obj.value(QStringLiteral("payload")).toString();
        const QString b64 = obj.value(QStringLiteral("qrPngBase64")).toString();
        m_qrDataUri = b64.isEmpty()
            ? QString()
            : QStringLiteral("data:image/png;base64,") + b64;
        m_syncUrls.clear();
        for (const QJsonValue &v : obj.value(QStringLiteral("urls")).toArray())
            m_syncUrls.append(v.toString());
        emit syncChanged();
    });
}

void VaultManager::setShareAiOnPair(bool share) {
    QNetworkRequest req(QUrl(daemonBaseUrl() + QStringLiteral("/local/settings")));
    applyLocalAdminHeader(req);
    req.setTransferTimeout(localSyncTimeoutMs);
    req.setHeader(QNetworkRequest::ContentTypeHeader, QStringLiteral("application/json"));
    const QJsonObject payload{{QStringLiteral("shareAiOnPair"), share}};
    QNetworkReply *reply = m_network.post(req, QJsonDocument(payload).toJson(QJsonDocument::Compact));
    connect(reply, &QNetworkReply::finished, this, [this, reply]() {
        reply->deleteLater();
        refreshSyncStatus();
    });
}

void VaultManager::revokeAllDevices() {
    QNetworkRequest req(QUrl(daemonBaseUrl() + QStringLiteral("/local/devices/revoke-all")));
    applyLocalAdminHeader(req);
    req.setTransferTimeout(localSyncTimeoutMs);
    req.setHeader(QNetworkRequest::ContentTypeHeader, QStringLiteral("application/json"));
    QNetworkReply *reply = m_network.post(req, QByteArrayLiteral("{}"));
    connect(reply, &QNetworkReply::finished, this, [this, reply]() {
        reply->deleteLater();
        refreshSyncStatus();
    });
}

void VaultManager::revokeDevice(const QString &deviceId) {
    if (deviceId.trimmed().isEmpty())
        return;
    QNetworkRequest req(QUrl(daemonBaseUrl() + QStringLiteral("/local/devices/")
                             + QString::fromUtf8(QUrl::toPercentEncoding(deviceId))));
    applyLocalAdminHeader(req);
    req.setTransferTimeout(localSyncTimeoutMs);
    QNetworkReply *reply = m_network.deleteResource(req);
    connect(reply, &QNetworkReply::finished, this, [this, reply]() {
        reply->deleteLater();
        refreshSyncStatus();
    });
}
