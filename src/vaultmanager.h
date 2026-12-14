#pragma once

#include <QFileSystemWatcher>
#include <QList>
#include <QNetworkAccessManager>
#include <QObject>
#include <QPointer>
#include <QString>
#include <QStringList>
#include <QUrl>
#include <QVariantList>

class QNetworkReply;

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

    QString vaultDir() const { return m_vaultDir; }
    QVariantList collections() const { return m_collections; }
    // Every #tag in the vault as {tag, name, count} maps; see tags() in the
    // implementation for the exact rules. Revalidates the index against the
    // files on disk, so it is not const-only cheap.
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
    Q_INVOKABLE QUrl createPage(const QString &collection, const QString &name);
    Q_INVOKABLE bool deletePage(const QString &relPath);

    // Full-text search over title, tags and body (case-insensitive substring;
    // an empty query returns every page). Each result is a page map like the
    // ones in collections, plus "snippet" and "matchedIn" ("title", "tag",
    // "path" or "body"). Title matches rank first, then tags, paths, bodies.
    Q_INVOKABLE QVariantList searchPages(const QString &query);
    // Page maps for one tag; the tag may be given with or without a leading
    // '#', and matching is case-insensitive.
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
    // Page maps ordered by file modification time, newest first.
    // A limit of 0 or less means 10.
    Q_INVOKABLE QVariantList recentPages(int limit);

    // Snapshot a vault page's current on-disk bytes into the shared history
    // store (.notesmax-sync/history/<sha1(path)>/), same layout the sync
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
    // Resolve a wikilink target to a vault-relative page path using the same
    // rules as the backlink index; sourceRelPath may be empty. "" when no
    // page matches. A "#heading" suffix on the target is ignored.
    Q_INVOKABLE QString resolveWikilink(const QString &target, const QString &sourceRelPath);

    Q_INVOKABLE void refreshSyncStatus();
    Q_INVOKABLE void generatePairQr();
    Q_INVOKABLE void setShareAiOnPair(bool share);
    Q_INVOKABLE void revokeDevice(const QString &deviceId);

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
        QString path; // Vault-relative, "Collection/Name.md".
        QString collection;
        QString name; // File name with extension.
        QString title; // First "# " heading, else the file name without ".md".
        QString fileUrl;
        qint64 updatedAtMs = 0;
        qint64 sizeBytes = 0;
        QStringList tags; // Without '#', first-seen casing, deduped case-insensitively.
        QStringList linkTargets; // Raw [[wiki]] / markdown link targets, in order.
        QString body;
    };

    void rebuildWatches();
    QString daemonBaseUrl() const;
    static QString sanitizeSegment(const QString &raw);
    void ensureIndexFresh() const;
    QVariantMap pageMapFor(const PageEntry &entry) const;
    const PageEntry *findEntryForPath(const QString &path) const;
    QString resolveLinkTarget(const QString &rawTarget, const PageEntry *source) const;

    QString m_vaultDir;
    QVariantList m_collections;
    mutable QList<PageEntry> m_pageIndex;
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
