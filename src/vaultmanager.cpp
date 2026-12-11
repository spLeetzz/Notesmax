#include "vaultmanager.h"

#include <QDateTime>
#include <QDir>
#include <QFile>
#include <QFileInfo>
#include <QJsonArray>
#include <QJsonDocument>
#include <QJsonObject>
#include <QNetworkReply>
#include <QNetworkRequest>
#include <QRegularExpression>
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

QString VaultManager::extractTitle(const QString &fileName, const QString &filePath) {
    QFile f(filePath);
    if (f.open(QIODevice::ReadOnly | QIODevice::Text)) {
        QTextStream in(&f);
        for (int lineCount = 0; lineCount < 12 && !in.atEnd(); ++lineCount) {
            const QString line = in.readLine().trimmed();
            if (line.startsWith(QStringLiteral("# "))) {
                const QString heading = line.mid(2).trimmed();
                if (!heading.isEmpty())
                    return heading;
            }
        }
    }
    if (fileName.endsWith(QStringLiteral(".md"), Qt::CaseInsensitive))
        return fileName.left(fileName.size() - 3);
    return fileName;
}

void VaultManager::refresh() {
    QDir root(m_vaultDir);
    if (!root.exists())
        root.mkpath(QStringLiteral("."));

    const QFileInfoList subdirs = root.entryInfoList(
        QDir::Dirs | QDir::NoDotAndDotDot, QDir::Name | QDir::IgnoreCase);

    QVariantList result;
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
            pages.append(QVariantMap{
                {QStringLiteral("path"), relPath},
                {QStringLiteral("collection"), dirInfo.fileName()},
                {QStringLiteral("name"), fi.fileName()},
                {QStringLiteral("title"), extractTitle(fi.fileName(), fi.absoluteFilePath())},
                {QStringLiteral("fileUrl"), QUrl::fromLocalFile(fi.absoluteFilePath()).toString()},
                {QStringLiteral("updatedAtMs"), fi.lastModified().toMSecsSinceEpoch()},
            });
        }

        result.append(QVariantMap{
            {QStringLiteral("name"), dirInfo.fileName()},
            {QStringLiteral("pages"), pages},
        });
    }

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
        m_shareAiOnPair = obj.value(QStringLiteral("shareAiOnPair")).toBool(true);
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
