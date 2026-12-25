#pragma once

#include <QFileSystemWatcher>
#include <QList>
#include <QNetworkAccessManager>
#include <QObject>
#include <QPointer>
#include <QString>
#include <QStringList>
#include <QUrl>
#include <QHash>
#include <QTimer>
#include <QVariantList>

class QNetworkReply;
class QNetworkRequest;

class VaultManager : public QObject {
    Q_OBJECT
    Q_PROPERTY(QString vaultDir READ vaultDir NOTIFY vaultChanged)
    Q_PROPERTY(QVariantList collections READ collections NOTIFY vaultChanged)
    Q_PROPERTY(QVariantList tags READ tags NOTIFY vaultChanged)
    Q_PROPERTY(bool syncOnline READ syncOnline NOTIFY syncChanged)
    Q_PROPERTY(QStringList syncUrls READ syncUrls NOTIFY syncChanged)
    Q_PROPERTY(QString qrDataUri READ qrDataUri NOTIFY syncChanged)
    Q_PROPERTY(QString pairShortCode READ pairShortCode NOTIFY syncChanged)
    Q_PROPERTY(QString pairPayload READ pairPayload NOTIFY syncChanged)
    Q_PROPERTY(bool shareAiOnPair READ shareAiOnPair NOTIFY syncChanged)
    Q_PROPERTY(QVariantList pairedDevices READ pairedDevices NOTIFY syncChanged)
    Q_PROPERTY(QString syncError READ syncError NOTIFY syncChanged)

public:
    explicit VaultManager(QObject *parent = nullptr);
    ~VaultManager() override;

    // The vault directory under docsDir, carrying a pre-rename Notesmax or
    // Omawrite vault over to notesmex once. Public static so tests can cover
    // the migration without touching the user's Documents folder.
    static QString resolveVaultDirectory(const QString &docsDir);
    // Renames a legacy .notesmax-sync or .omawrite-sync metadata directory
    // to .notesmex-sync if the new one does not exist yet.
    static void migrateLegacySyncMetaDir(const QString &vaultDir);

    QString vaultDir() const { return m_vaultDir; }
    QVariantList collections() const { return m_collections; }
    // Every #tag in the vault as {tag, name, count} maps; see tags() in the
    // implementation for the exact rules. Nested tags roll up: a page tagged
    // #project/x also counts toward a virtual #project entry. Revalidates
    // the index against the files on disk, so it is not const-only cheap.
    QVariantList tags() const;
    bool syncOnline() const { return m_syncOnline; }
    QStringList syncUrls() const { return m_syncUrls; }
    QString qrDataUri() const { return m_qrDataUri; }
    QString pairShortCode() const { return m_pairShortCode; }
    QString pairPayload() const { return m_pairPayload; }
    bool shareAiOnPair() const { return m_shareAiOnPair; }
    QVariantList pairedDevices() const { return m_pairedDevices; }
    QString syncError() const { return m_syncError; }

    Q_INVOKABLE void refresh();
    Q_INVOKABLE QString createCollection(const QString &name);
    // Create a page under a folder path: a plain collection name behaves
    // as before, "Collection/Sub" creates nested parents. Each folder
    // segment is sanitized; an invalid/empty segment rejects the call.
    Q_INVOKABLE QUrl createPage(const QString &collection, const QString &name);
    // Delete the page at a vault-relative path of any depth
    // (collection[/folder...]/name.md; every segment sanitized).
    Q_INVOKABLE bool deletePage(const QString &relPath);

    // Full-text search over title, tags, path and body (case-insensitive
    // substring with editor-find diacritic folding; an empty query returns
    // the first 200 pages in index order). The query is split on whitespace into terms that are
    // ANDed: every positive term must match somewhere, scoring title 40 /
    // tag 30 / path 20 / body 10 per term, summed. A term may be scoped with
    // "title:<v>", "tag:<v>" (leading '#' on <v> optional) or "path:<v>",
    // and "-<term>" negates a term (including a scoped one); any other
    // "word:value" token is a literal term. Quoting is not supported. Each
    // result is a page map like the ones in collections, plus "snippet" and
    // "matchedIn" ("title", "tag", "path" or "body"). Title matches rank
    // first, then tags, paths, bodies.
    Q_INVOKABLE QVariantList searchPages(const QString &query);
    // Page maps for one tag; the tag may be given with or without a leading
    // '#', and matching is case-insensitive. Matching rolls up nested tags:
    // "project" also returns pages tagged #project/... (a prefix match on a
    // '/' segment boundary), and "project/x" likewise returns #project/x/...
    Q_INVOKABLE QVariantList pagesForTag(const QString &tag);
    // Pages that link to the given page, as page maps. The argument may be a
    // vault-relative path ("Collection/Page.md"), a file:// URL, an absolute
    // path inside the vault, or a bare page name. The page itself is excluded.
    Q_INVOKABLE QVariantList backlinksFor(const QString &path);
    // Pages the given page links to that exist in the vault, as page maps in
    // first-mention order. Links to missing pages are omitted here; use
    // outgoingLinkTargetsFor() to see those too.
    Q_INVOKABLE QVariantList outgoingLinksFor(const QString &path);
    // Every link target in the given page as {target, path, resolved} maps:
    // "path" is the resolved vault-relative path, or empty when no vault page
    // matches, in which case "resolved" is false.
    Q_INVOKABLE QVariantList outgoingLinkTargetsFor(const QString &path);
    // The vault link graph as a one-element QVariantList holding a single
    // {"nodes": [...], "edges": [...]} map. Nodes are one map per indexed
    // page: {path, fileUrl, title, collection, linksOut, linksIn}, where
    // fileUrl is QUrl::fromLocalFile(vaultDir + "/" + path) — the
    // authoritative encoded URL for the page, preferred over re-encoding
    // path segments. linksOut is the number of distinct resolved
    // non-self targets and linksIn the number of distinct pages linking
    // to it. Edges are deduplicated
    // {source, target} vault-path maps for resolved, non-self links only.
    Q_INVOKABLE QVariantList graphData() const;
    // Page maps ordered by file modification time, newest first.
    // A limit of 0 or less means 10.
    Q_INVOKABLE QVariantList recentPages(int limit);

    // Snapshot a vault page's current on-disk bytes into the shared history
    // store (.notesmex-sync/history/<sha1(path)>/), same layout the sync
    // daemon uses, so desktop autosaves are recoverable too. Best-effort:
    // failures are silent and never block the triggering write.
    Q_INVOKABLE void snapshotForHistory(const QString &relPath);
    void snapshotForFileUrl(const QUrl &url);
    // Stored versions of a page, newest first: {id, updatedAtMs, sha256, sizeBytes}.
    Q_INVOKABLE QVariantList pageHistory(const QString &relPath);
    // Restore one stored version over the page (snapshotting current bytes
    // first, so a restore is itself undoable). False when the version or
    // page path is invalid, or the write fails.
    Q_INVOKABLE bool restoreVersion(const QString &relPath, const QString &versionId);
    // First ~400 characters of a stored version, for restore previews.
    Q_INVOKABLE QString pageVersionPreview(const QString &relPath, const QString &versionId);
    // Rename a page within its folder (same parent directory, at any
    // depth; snapshotting the old path first,
    // carrying that path's history dir to the new path, rewriting
    // [[wikilinks]] that pointed at it, and notifying the sync daemon via
    // its loopback /local adopt route). False when the source is missing,
    // the name is invalid, or the target already exists.
    Q_INVOKABLE bool renamePage(const QString &relPath, const QString &newName);
    // Move a page to a new vault-relative path, across folders (and
    // collections) at any depth: same snapshot -> rename -> history-carry
    // -> daemon-notify -> wikilink-rewrite pipeline as renamePage, with
    // the target's parent dirs created. The target's ".md" suffix is
    // appended when absent, like createPage/renamePage. False when either
    // path is invalid, the source is missing, or the target already
    // exists (no overwrite; moving a page onto itself is rejected).
    Q_INVOKABLE bool movePage(const QString &fromRelPath, const QString &toRelPath);
    // Resolve a wikilink target to a vault-relative page path using the same
    // rules as the backlink index; sourceRelPath may be empty. "" when no
    // page matches. A "#heading" suffix on the target is ignored.
    Q_INVOKABLE QString resolveWikilink(const QString &target, const QString &sourceRelPath);

    Q_INVOKABLE void refreshSyncStatus();
    Q_INVOKABLE void generatePairQr();
    Q_INVOKABLE void setShareAiOnPair(bool share);
    Q_INVOKABLE void revokeDevice(const QString &deviceId);
    Q_INVOKABLE void revokeAllDevices();

    void setSyncDaemonPort(int port);

signals:
    void vaultChanged();
    void syncChanged();

private:
    // One vault page as indexed by refresh(): everything the search, tag and
    // link-graph queries need, parsed once from the file body so a query
    // never re-reads the vault. Entries are revalidated against the file's
    // mtime and size before a query answers (ensureIndexFresh).
    struct PageEntry {
        QString path; // Vault-relative, "Collection[/Folder...]/Name.md".
        QString collection; // First path segment only.
        QString folder; // Middle segments ("Sub/Deep"), "" for classic 2-segment pages.
        int depth = 0; // Path segments - 2 (0 for classic 2-segment pages).
        QString name; // File name with extension.
        QString title; // First "# " heading, else the file name without ".md".
        QString fileUrl;
        qint64 updatedAtMs = 0;
        qint64 sizeBytes = 0;
        QStringList tags; // Without '#', first-seen casing, deduped case-insensitively.
        QStringList linkTargets; // Raw [[wiki]] / markdown link targets, in order.
        mutable QStringList resolvedLinks; // Vault-relative resolution per linkTargets entry, "" when unresolved.
        QString lowerPath; // path.toLower(), precomputed for link resolution.
        QString lowerNoExt; // withoutMdSuffix(path).toLower().
        QString lowerNameNoExt; // withoutMdSuffix(name).toLower().
        QString body;
    };

    void rebuildWatches();
    // One recursive vault walk shared by refresh(), incrementalRefresh()
    // and rebuildWatches(): every ".md" page (case-sensitive suffix,
    // <=8 path segments total, daemon MAX_SEGMENTS parity) below a
    // top-level collection dir (dot-segments and directory symlinks
    // skipped; root-level files ignored), the top-level collection
    // names in Name|IgnoreCase order (empty collections included), and
    // every watchable directory (root + all non-hidden dirs, any depth).
    struct ScanHit {
        QString relPath; // Vault-relative, any depth.
        QString absPath;
        QString collection; // First path segment.
        QString name; // Basename.
        QString folder; // Middle segments, "" at depth 0.
        int depth = 0;
        qint64 modifiedMs = 0;
        qint64 sizeBytes = 0;
    };
    struct VaultScan {
        QList<ScanHit> pages;
        QStringList collections;
        QStringList dirs; // Absolute paths, root first.
    };
    VaultScan scanVault() const;
    QString daemonBaseUrl() const;
    // Reads <vaultDir>/.notesmex-sync/local-admin.token fresh on every
    // call (the daemon may mint it after this process launched, and a
    // manual rotation must apply without a restart). "" when the file
    // is absent/unreadable; callers then send no header and the daemon
    // answers 401. The token is daemon-owned: never generated here,
    // never cached, never logged, never exposed to QML.
    QString localAdminToken() const;
    void applyLocalAdminHeader(QNetworkRequest &req) const;
    static QString sanitizeSegment(const QString &raw);
    // sanitizeSegment applied to every '/'-separated segment of a
    // vault-relative folder/path argument; {} when any segment fails
    // (empty, ".", "..", or dot-prefixed), so no segment can traverse.
    static QStringList sanitizePathSegments(const QString &path);
    bool ensureIndexFresh() const;
    QVariantMap pageMapFor(const PageEntry &entry) const;
    const PageEntry *findEntryForPath(const QString &path) const;
    void rebuildLinkIndexes() const;
    void ensureLinkIndexes() const;
    void incrementalRefresh();
    QString resolveLinkTarget(const QString &rawTarget, const PageEntry *source) const;
    // Fire-and-forget POST /local/page/rename {from, to, force:false} to
    // the sync daemon's loopback surface, authenticated with the
    // metaDir admin-token header like every other /local call. The
    // daemon adopts the already-moved file. A non-2xx reply is never
    // retried with force: it surfaces through syncError/syncChanged.
    void notifyDaemonOfVaultMoved();
    void notifyDaemonOfRename(const QString &fromRel, const QString &toRel);
    // Shared rename/move tail: snapshot, unlink-free rename with target
    // parent creation, history carry, daemon notify, wikilink rewrite,
    // refresh. fromRel/toRel are pre-validated vault-relative paths.
    bool renameInternal(const QString &rel, const QString &newRel);
    // Fire-and-forget POST /local/page/delete {path} after a local unlink,
    // same authenticated loopback surface. A non-2xx reply surfaces
    // through syncError/syncChanged (adopt routes have no 409 semantics).
    void notifyDaemonOfDelete(const QString &relPath);

    QString m_vaultDir;
    QString m_vaultAbsPath; // QDir(m_vaultDir).absolutePath(), cached at construction.
    QVariantList m_collections;
    mutable QList<PageEntry> m_pageIndex;
    mutable QHash<QString, int> m_pathIndex;
    mutable QHash<QString, int> m_nameIndex;
    mutable QHash<QString, QList<int>> m_backlinkIndex;
    mutable QHash<QString, int> m_collectionNameIndex;
    mutable qint64 m_lastIndexStatMs = 0;
    mutable bool m_linkIndexesDirty = true;
    QTimer m_refreshCoalesceTimer;
    QFileSystemWatcher m_watcher;

    QNetworkAccessManager m_network;
    int m_syncPort = 47821;
    bool m_syncOnline = false;
    QStringList m_syncUrls;
    QString m_qrDataUri;
    QString m_pairShortCode;
    QString m_pairPayload;
    bool m_shareAiOnPair = false;
    QVariantList m_pairedDevices;
    QString m_syncError;
};
