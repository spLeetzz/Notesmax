#include "vaultmanager.h"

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
#include <QStandardPaths>
#include <QTextStream>
#include <QVariantMap>
#include <algorithm>

namespace {

constexpr int localSyncTimeoutMs = 4000;

QString defaultVaultDirectory() {
    QString env = qEnvironmentVariable("NOTESMAX_VAULT_DIR").trimmed();
    if (env.isEmpty())
        env = qEnvironmentVariable("OMAWRITE_VAULT_DIR").trimmed();
    if (!env.isEmpty())
        return QDir::cleanPath(env);
    QString docs = QStandardPaths::writableLocation(QStandardPaths::DocumentsLocation);
    if (docs.isEmpty())
        docs = QDir::homePath();
    const QString current = QDir(docs).filePath(QStringLiteral("Notesmax"));
    const QString legacy = QDir(docs).filePath(QStringLiteral("Omawrite"));
    if (!QDir(current).exists() && QDir(legacy).exists()) {
        // One-time carry-over from the old Omawrite vault name.
        return QDir(docs).rename(QStringLiteral("Omawrite"), QStringLiteral("Notesmax")) ? current : legacy;
    }
    return current;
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

// One line of body around the query's first hit, ellipsised when long, for
// the sidebar's search results. Empty when the query is not in the body.
QString searchSnippet(const QString &body, const QString &query) {
    const int at = body.indexOf(query, 0, Qt::CaseInsensitive);
    if (at < 0)
        return {};
    int lineStart = body.lastIndexOf(QLatin1Char('\n'), at) + 1;
    int lineEnd = body.indexOf(QLatin1Char('\n'), at);
    if (lineEnd < 0)
        lineEnd = body.size();
    QString line = body.mid(lineStart, lineEnd - lineStart).trimmed();
    if (line.size() <= 160)
        return line;
    const int hit = line.indexOf(query, 0, Qt::CaseInsensitive);
    const int from = qBound(0, hit - 60, line.size() - 160);
    return QStringLiteral("...") + line.mid(from, 160).trimmed() + QStringLiteral("...");
}

} // namespace

VaultManager::VaultManager(QObject *parent)
    : QObject(parent)
    , m_vaultDir(defaultVaultDirectory()) {
    QString envPort = qEnvironmentVariable("NOTESMAX_SYNC_PORT").trimmed();
    if (envPort.isEmpty())
        envPort = qEnvironmentVariable("OMAWRITE_SYNC_PORT").trimmed();
    bool ok = false;
    const int parsedPort = envPort.toInt(&ok);
    if (ok && parsedPort > 0 && parsedPort < 65536)
        m_syncPort = parsedPort;

    connect(&m_watcher, &QFileSystemWatcher::directoryChanged, this, &VaultManager::refresh);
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

QVariantMap VaultManager::pageMapFor(const PageEntry &entry) const {
    return QVariantMap{
        {QStringLiteral("path"), entry.path},
        {QStringLiteral("collection"), entry.collection},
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
void VaultManager::ensureIndexFresh() const {
    for (auto it = m_pageIndex.begin(); it != m_pageIndex.end();) {
        const QString absPath = QDir(m_vaultDir).filePath(it->path);
        const QFileInfo info(absPath);
        if (!info.exists()) {
            it = m_pageIndex.erase(it);
            continue;
        }
        if (info.lastModified().toMSecsSinceEpoch() != it->updatedAtMs || info.size() != it->sizeBytes) {
            QString text;
            loadPageText(absPath, text);
            const QString stripped = stripFencedCodeBlocks(text);
            it->body = text;
            it->title = titleFromText(text, it->name);
            it->tags = extractTags(stripped);
            it->linkTargets = extractLinkTargets(stripped);
            it->updatedAtMs = info.lastModified().toMSecsSinceEpoch();
            it->sizeBytes = info.size();
        }
        ++it;
    }
}

void VaultManager::refresh() {
    QDir root(m_vaultDir);
    if (!root.exists())
        root.mkpath(QStringLiteral("."));

    const QFileInfoList subdirs = root.entryInfoList(
        QDir::Dirs | QDir::NoDotAndDotDot, QDir::Name | QDir::IgnoreCase);

    QVariantList result;
    QList<PageEntry> index;
    for (const QFileInfo &dirInfo : subdirs) {
        if (dirInfo.fileName().startsWith(QLatin1Char('.')))
            continue;

        QDir colDir(dirInfo.absoluteFilePath());
        QFileInfoList files = colDir.entryInfoList(
            {QStringLiteral("*.md")}, QDir::Files | QDir::NoDotAndDotDot);
        std::sort(files.begin(), files.end(), [](const QFileInfo &a, const QFileInfo &b) {
            return a.lastModified() > b.lastModified();
        });

        QVariantList pages;
        for (const QFileInfo &fi : files) {
            if (fi.fileName().startsWith(QLatin1Char('.')))
                continue;
            const QString relPath = dirInfo.fileName() + QLatin1Char('/') + fi.fileName();
            // One read per page feeds the title, the tag index, the link
            // graph and full-text search alike.
            PageEntry entry;
            entry.path = relPath;
            entry.collection = dirInfo.fileName();
            entry.name = fi.fileName();
            entry.fileUrl = QUrl::fromLocalFile(fi.absoluteFilePath()).toString();
            entry.updatedAtMs = fi.lastModified().toMSecsSinceEpoch();
            entry.sizeBytes = fi.size();
            QString text;
            loadPageText(fi.absoluteFilePath(), text);
            const QString stripped = stripFencedCodeBlocks(text);
            entry.body = text;
            entry.title = titleFromText(text, fi.fileName());
            entry.tags = extractTags(stripped);
            entry.linkTargets = extractLinkTargets(stripped);
            index.append(entry);
            pages.append(pageMapFor(entry));
        }

        result.append(QVariantMap{
            {QStringLiteral("name"), dirInfo.fileName()},
            {QStringLiteral("pages"), pages},
        });
    }

    m_pageIndex = index;
    m_collections = result;
    rebuildWatches();
    emit vaultChanged();
}

void VaultManager::rebuildWatches() {
    const QStringList existing = m_watcher.directories();
    if (!existing.isEmpty())
        m_watcher.removePaths(existing);

    QDir root(m_vaultDir);
    if (!root.exists())
        return;

    QStringList toWatch;
    toWatch.append(root.absolutePath());
    for (const QFileInfo &dirInfo : root.entryInfoList(QDir::Dirs | QDir::NoDotAndDotDot)) {
        if (!dirInfo.fileName().startsWith(QLatin1Char('.')))
            toWatch.append(dirInfo.absoluteFilePath());
    }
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
    const QString cleanCol = sanitizeSegment(collection);
    QString cleanName = sanitizeSegment(name);
    if (cleanCol.isEmpty() || cleanName.isEmpty())
        return {};

    const QString title = cleanName.endsWith(QStringLiteral(".md"), Qt::CaseInsensitive)
        ? cleanName.left(cleanName.size() - 3)
        : cleanName;
    if (!cleanName.endsWith(QStringLiteral(".md"), Qt::CaseInsensitive))
        cleanName += QStringLiteral(".md");

    QDir root(m_vaultDir);
    if (!root.mkpath(cleanCol))
        return {};
    const QString absPath = QDir(root.filePath(cleanCol)).filePath(cleanName);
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
    const QStringList parts = relPath.split(QLatin1Char('/'));
    if (parts.size() != 2)
        return false;
    const QString cleanCol = sanitizeSegment(parts.at(0));
    const QString cleanFile = sanitizeSegment(parts.at(1));
    if (cleanCol.isEmpty() || cleanFile.isEmpty())
        return false;
    const QString absPath = QDir(QDir(m_vaultDir).filePath(cleanCol)).filePath(cleanFile);
    if (!QFile::exists(absPath))
        return false;
    const bool removed = QFile::remove(absPath);
    if (removed)
        refresh();
    return removed;
}

QVariantList VaultManager::searchPages(const QString &query) {
    ensureIndexFresh();
    const QString q = query.trimmed();
    QVariantList result;
    if (q.isEmpty()) {
        for (const PageEntry &entry : m_pageIndex) {
            QVariantMap page = pageMapFor(entry);
            page.insert(QStringLiteral("snippet"), QString());
            page.insert(QStringLiteral("matchedIn"), QString());
            result.append(page);
        }
        return result;
    }

    struct ScoredEntry {
        const PageEntry *entry;
        int score;
        QString matchedIn;
        QString snippet;
    };
    QList<ScoredEntry> scored;
    for (const PageEntry &entry : m_pageIndex) {
        const bool titleMatch = entry.title.contains(q, Qt::CaseInsensitive)
            || entry.name.contains(q, Qt::CaseInsensitive);
        bool tagMatch = false;
        for (const QString &tag : entry.tags) {
            if (tag.contains(q, Qt::CaseInsensitive)
                    || (QLatin1Char('#') + tag).contains(q, Qt::CaseInsensitive)) {
                tagMatch = true;
                break;
            }
        }
        const bool pathMatch = entry.path.contains(q, Qt::CaseInsensitive)
            || entry.collection.contains(q, Qt::CaseInsensitive);
        const bool bodyMatch = entry.body.contains(q, Qt::CaseInsensitive);
        if (!titleMatch && !tagMatch && !pathMatch && !bodyMatch)
            continue;
        ScoredEntry scoredEntry{&entry, 0, QString(), QString()};
        if (titleMatch) {
            scoredEntry.score = 40;
            scoredEntry.matchedIn = QStringLiteral("title");
        } else if (tagMatch) {
            scoredEntry.score = 30;
            scoredEntry.matchedIn = QStringLiteral("tag");
        } else if (pathMatch) {
            scoredEntry.score = 20;
            scoredEntry.matchedIn = QStringLiteral("path");
        } else {
            scoredEntry.score = 10;
            scoredEntry.matchedIn = QStringLiteral("body");
        }
        scoredEntry.snippet = bodyMatch ? searchSnippet(entry.body, q)
            : (titleMatch ? entry.title : QString());
        scored.append(scoredEntry);
    }
    std::sort(scored.begin(), scored.end(), [](const ScoredEntry &a, const ScoredEntry &b) {
        if (a.score != b.score)
            return a.score > b.score;
        if (a.entry->updatedAtMs != b.entry->updatedAtMs)
            return a.entry->updatedAtMs > b.entry->updatedAtMs;
        return a.entry->title.compare(b.entry->title, Qt::CaseInsensitive) < 0;
    });
    for (const ScoredEntry &scoredEntry : scored) {
        QVariantMap page = pageMapFor(*scoredEntry.entry);
        page.insert(QStringLiteral("snippet"), scoredEntry.snippet);
        page.insert(QStringLiteral("matchedIn"), scoredEntry.matchedIn);
        result.append(page);
    }
    return result;
}

QVariantList VaultManager::tags() const {
    ensureIndexFresh();
    // Lowercase keys with the first-seen casing kept for display; counts
    // track pages per tag, not mentions.
    QStringList displayNames;
    QList<int> counts;
    for (const PageEntry &entry : m_pageIndex) {
        for (const QString &tag : entry.tags) {
            int at = -1;
            for (int i = 0; i < displayNames.size(); ++i) {
                if (displayNames.at(i).compare(tag, Qt::CaseInsensitive) == 0) {
                    at = i;
                    break;
                }
            }
            if (at < 0) {
                displayNames.append(tag);
                counts.append(1);
            } else {
                counts[at] += 1;
            }
        }
    }
    QList<QPair<QString, int>> pairs;
    for (int i = 0; i < displayNames.size(); ++i)
        pairs.append({displayNames.at(i), counts.at(i)});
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
    wanted = wanted.toLower();
    QVariantList result;
    if (wanted.isEmpty())
        return result;
    for (const PageEntry &entry : m_pageIndex) {
        bool hasTag = false;
        for (const QString &candidate : entry.tags) {
            if (candidate.toLower() == wanted) {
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
    const QString vaultAbs = QDir(m_vaultDir).absolutePath();
    if (QFileInfo(raw).isAbsolute() && raw.startsWith(vaultAbs + QLatin1Char('/'), Qt::CaseInsensitive))
        raw = raw.mid(vaultAbs.size() + 1);
    QString target = cleanLinkTarget(raw);
    if (target.isEmpty())
        return {};
    const QString targetNoExt = withoutMdSuffix(target).toLower();
    const QString targetBase = withoutMdSuffix(QFileInfo(target).fileName()).toLower();

    const auto matchesPath = [&target, &targetNoExt](const QString &candidate) {
        const QString lowered = candidate.toLower();
        return lowered == target.toLower() || lowered == targetNoExt + QStringLiteral(".md")
            || withoutMdSuffix(candidate).toLower() == targetNoExt;
    };
    for (const PageEntry &entry : m_pageIndex) {
        if (matchesPath(entry.path))
            return entry.path;
    }
    if (source && !source->collection.isEmpty()) {
        const QString inCollection = QDir::cleanPath(source->collection + QLatin1Char('/') + target);
        for (const PageEntry &entry : m_pageIndex) {
            if (matchesPath(entry.path)
                    && withoutMdSuffix(entry.path).toLower() == withoutMdSuffix(inCollection).toLower())
                return entry.path;
        }
        // The collection-relative candidate missed as a full path; a bare
        // name in the source's own collection still wins over other folders.
        if (!target.contains(QLatin1Char('/'))) {
            for (const PageEntry &entry : m_pageIndex) {
                if (entry.collection.compare(source->collection, Qt::CaseInsensitive) == 0
                        && withoutMdSuffix(entry.name).toLower() == targetBase)
                    return entry.path;
            }
        }
    }
    for (const PageEntry &entry : m_pageIndex) {
        if (withoutMdSuffix(entry.name).toLower() == targetBase)
            return entry.path;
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
    const QString vaultAbs = QDir(m_vaultDir).absolutePath();
    QString relative = cleaned;
    if (QFileInfo(cleaned).isAbsolute() && cleaned.startsWith(vaultAbs + QLatin1Char('/'), Qt::CaseInsensitive))
        relative = cleaned.mid(vaultAbs.size() + 1);
    relative = cleanLinkTarget(relative);
    const QString relativeNoExt = withoutMdSuffix(relative).toLower();
    for (const PageEntry &entry : m_pageIndex) {
        if (entry.path.compare(relative, Qt::CaseInsensitive) == 0
                || withoutMdSuffix(entry.path).toLower() == relativeNoExt)
            return &entry;
    }
    const QString resolved = resolveLinkTarget(cleaned, nullptr);
    if (!resolved.isEmpty()) {
        for (const PageEntry &entry : m_pageIndex) {
            if (entry.path == resolved)
                return &entry;
        }
    }
    return nullptr;
}

QVariantList VaultManager::backlinksFor(const QString &path) {
    ensureIndexFresh();
    const PageEntry *target = findEntryForPath(path);
    QVariantList result;
    if (!target)
        return result;
    const QString targetPath = target->path;
    for (const PageEntry &entry : m_pageIndex) {
        if (entry.path == targetPath)
            continue;
        for (const QString &raw : entry.linkTargets) {
            if (resolveLinkTarget(raw, &entry) == targetPath) {
                result.append(pageMapFor(entry));
                break;
            }
        }
    }
    return result;
}

QVariantList VaultManager::outgoingLinksFor(const QString &path) {
    ensureIndexFresh();
    const PageEntry *source = findEntryForPath(path);
    QVariantList result;
    if (!source)
        return result;
    QStringList seen;
    for (const QString &raw : source->linkTargets) {
        const QString resolved = resolveLinkTarget(raw, source);
        if (resolved.isEmpty() || resolved == source->path || seen.contains(resolved))
            continue;
        seen.append(resolved);
        for (const PageEntry &entry : m_pageIndex) {
            if (entry.path == resolved) {
                result.append(pageMapFor(entry));
                break;
            }
        }
    }
    return result;
}

QVariantList VaultManager::outgoingLinkTargetsFor(const QString &path) {
    ensureIndexFresh();
    const PageEntry *source = findEntryForPath(path);
    QVariantList result;
    if (!source)
        return result;
    for (const QString &raw : source->linkTargets) {
        const QString resolved = resolveLinkTarget(raw, source);
        result.append(QVariantMap{
            {QStringLiteral("target"), raw},
            {QStringLiteral("path"), resolved},
            {QStringLiteral("resolved"), !resolved.isEmpty()},
        });
    }
    return result;
}

QVariantList VaultManager::recentPages(int limit) {
    ensureIndexFresh();
    QList<const PageEntry *> entries;
    for (const PageEntry &entry : m_pageIndex)
        entries.append(&entry);
    std::sort(entries.begin(), entries.end(), [](const PageEntry *a, const PageEntry *b) {
        if (a->updatedAtMs != b->updatedAtMs)
            return a->updatedAtMs > b->updatedAtMs;
        return a->title.compare(b->title, Qt::CaseInsensitive) < 0;
    });
    const int wanted = limit > 0 ? limit : 10;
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

void prunePageHistory(const QDir &dir, int keep = 50) {
    const QStringList names = dir.entryList({QStringLiteral("*.md")}, QDir::Files);
    QList<QPair<qint64, QString>> versions;
    for (const QString &name : names) {
        const QRegularExpressionMatch match = versionFileRe().match(name);
        if (!match.hasMatch())
            continue;
        versions.append({match.captured(1).toLongLong(), name});
    }
    std::sort(versions.begin(), versions.end(), [](const auto &a, const auto &b) {
        if (a.first != b.first)
            return a.first > b.first;
        return a.second > b.second;
    });
    for (int i = keep; i < versions.size(); ++i)
        QFile::remove(dir.filePath(versions.at(i).second));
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
        QStringLiteral(".notesmax-sync/history/") + historyDirName(rel));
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
        QStringLiteral(".notesmax-sync/history/") + historyDirName(rel));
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
        QStringLiteral(".notesmax-sync/history/") + historyDirName(rel));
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

QString VaultManager::resolveWikilink(const QString &target, const QString &sourceRelPath) {
    QString clean = target.trimmed();
    const int hash = clean.indexOf(QLatin1Char('#'));
    if (hash > 0)
        clean = clean.left(hash);
    const PageEntry *source = sourceRelPath.isEmpty() ? nullptr : findEntryForPath(sourceRelPath);
    return resolveLinkTarget(clean, source);
}

void VaultManager::refreshSyncStatus() {
    QNetworkRequest req(QUrl(daemonBaseUrl() + QStringLiteral("/local/status")));
    req.setTransferTimeout(localSyncTimeoutMs);
    QNetworkReply *reply = m_network.get(req);
    connect(reply, &QNetworkReply::finished, this, [this, reply]() {
        const QByteArray body = reply->readAll();
        const auto err = reply->error();
        reply->deleteLater();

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
    req.setTransferTimeout(localSyncTimeoutMs);
    req.setHeader(QNetworkRequest::ContentTypeHeader, QStringLiteral("application/json"));
    QNetworkReply *reply = m_network.post(req, QByteArray("{}"));
    connect(reply, &QNetworkReply::finished, this, [this, reply]() {
        const QByteArray body = reply->readAll();
        const auto err = reply->error();
        reply->deleteLater();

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
    req.setTransferTimeout(localSyncTimeoutMs);
    req.setHeader(QNetworkRequest::ContentTypeHeader, QStringLiteral("application/json"));
    const QJsonObject payload{{QStringLiteral("shareAiOnPair"), share}};
    QNetworkReply *reply = m_network.post(req, QJsonDocument(payload).toJson(QJsonDocument::Compact));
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
    req.setTransferTimeout(localSyncTimeoutMs);
    QNetworkReply *reply = m_network.deleteResource(req);
    connect(reply, &QNetworkReply::finished, this, [this, reply]() {
        reply->deleteLater();
        refreshSyncStatus();
    });
}
