#pragma once

#include <QFileSystemWatcher>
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

    Q_INVOKABLE void refreshSyncStatus();
    Q_INVOKABLE void generatePairQr();
    Q_INVOKABLE void setShareAiOnPair(bool share);
    Q_INVOKABLE void revokeDevice(const QString &deviceId);

    void setSyncDaemonPort(int port);

signals:
    void vaultChanged();
    void syncChanged();

private:
    void rebuildWatches();
    QString daemonBaseUrl() const;
    static QString sanitizeSegment(const QString &raw);
    static QString extractTitle(const QString &fileName, const QString &filePath);

    QString m_vaultDir;
    QVariantList m_collections;
    QFileSystemWatcher m_watcher;

    QNetworkAccessManager m_network;
    int m_syncPort = 47821;
    bool m_syncOnline = false;
    QStringList m_syncUrls;
    QString m_qrDataUri;
    QString m_pairShortCode;
    QString m_pairPayload;
    bool m_shareAiOnPair = true;
    QVariantList m_pairedDevices;
    QString m_syncError;
};
