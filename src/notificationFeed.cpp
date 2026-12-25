#include "notificationFeed.h"

#include <QCoreApplication>
#include <QDir>
#include <QFile>
#include <QJsonArray>
#include <QJsonDocument>
#include <QJsonObject>
#include <QJsonParseError>
#include <QNetworkReply>
#include <QNetworkRequest>
#include <QQmlEngine>
#include <QUrl>
#include <QUrlQuery>

namespace {

constexpr int kRequestTimeoutMs = 5000;

void registerNotificationFeedType() {
    qmlRegisterType<NotificationFeed>("notesmex.link", 1, 0, "NotificationFeed");
}

} // namespace

Q_COREAPP_STARTUP_FUNCTION(registerNotificationFeedType)

NotificationFeed::NotificationFeed(QObject *parent)
    : QObject(parent) {}

void NotificationFeed::setDeviceId(const QString &id) {
    const QString cleaned = id.trimmed();
    if (cleaned == m_deviceId)
        return;
    m_deviceId = cleaned;
    emit deviceIdChanged();
}

void NotificationFeed::setDaemonPort(int port) {
    if (port <= 0 || port >= 65536 || port == m_port)
        return;
    m_port = port;
    emit daemonPortChanged();
}

void NotificationFeed::setVaultDir(const QString &dir) {
    const QString cleaned = dir.isEmpty() ? QString() : QDir::cleanPath(dir);
    if (cleaned == m_vaultDir)
        return;
    m_vaultDir = cleaned;
    emit vaultDirChanged();
}

QString NotificationFeed::adminToken() const {
    if (m_vaultDir.isEmpty())
        return {};
    QFile f(QDir(m_vaultDir).filePath(QStringLiteral(".notesmax-sync/local-admin.token")));
    if (!f.open(QIODevice::ReadOnly))
        return {};
    return QString::fromUtf8(f.readAll()).trimmed();
}

void NotificationFeed::setError(const QString &value) {
    if (m_error == value)
        return;
    m_error = value;
    emit errorChanged();
}

void NotificationFeed::setLoading(bool value) {
    if (m_loading == value)
        return;
    m_loading = value;
    emit loadingChanged();
}

void NotificationFeed::refresh() {
    if (m_reply) {
        QNetworkReply *stale = m_reply;
        m_reply.clear();
        stale->disconnect(this);
        stale->abort();
        stale->deleteLater();
    }
    QUrl url(QStringLiteral("http://127.0.0.1:%1/local/notifications").arg(m_port));
    if (!m_deviceId.isEmpty()) {
        QUrlQuery query;
        query.addQueryItem(QStringLiteral("deviceId"), m_deviceId);
        url.setQuery(query);
    }
    QNetworkRequest req(url);
    const QString token = adminToken();
    if (!token.isEmpty())
        req.setRawHeader(QByteArrayLiteral("X-Notesmax-Admin-Token"), token.toUtf8());
    req.setTransferTimeout(kRequestTimeoutMs);
    setLoading(true);
    QNetworkReply *reply = m_network.get(req);
    m_reply = reply;
    connect(reply, &QNetworkReply::finished, this, [this, reply]() {
        if (reply != m_reply) {
            reply->deleteLater();
            return;
        }
        m_reply.clear();
        const QByteArray body = reply->readAll();
        const auto err = reply->error();
        const int status = reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt();
        reply->deleteLater();
        setLoading(false);
        if (err != QNetworkReply::NoError || status < 200 || status >= 300) {
            if (status == 401)
                setError(QStringLiteral("Sync daemon rejected local credentials (HTTP 401)."));
            else if (status > 0)
                setError(QStringLiteral("Notifications unavailable (HTTP %1).").arg(status));
            else
                setError(QStringLiteral("Sync daemon is not running on port %1.").arg(m_port));
            return;
        }
        QJsonParseError parseError;
        const QJsonDocument doc = QJsonDocument::fromJson(body, &parseError);
        if (parseError.error != QJsonParseError::NoError || !doc.isObject()) {
            setError(QStringLiteral("Sync daemon sent an unreadable notifications response."));
            return;
        }
        QVariantList rows;
        const QJsonArray list = doc.object().value(QStringLiteral("notifications")).toArray();
        for (const QJsonValue &value : list) {
            if (value.isObject())
                rows.append(value.toObject().toVariantMap());
        }
        setError(QString());
        if (rows != m_notifications) {
            m_notifications = rows;
            emit notificationsChanged();
        }
    });
}

void NotificationFeed::removeLocally(const QString &key) {
    if (key.isEmpty())
        return;
    QVariantList kept;
    bool removed = false;
    for (const QVariant &value : m_notifications) {
        const QVariantMap row = value.toMap();
        if (row.value(QStringLiteral("key")).toString() == key) {
            removed = true;
            continue;
        }
        kept.append(row);
    }
    if (!removed)
        return;
    m_notifications = kept;
    emit notificationsChanged();
}
