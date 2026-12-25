#include "deviceLink.h"

#include <QCoreApplication>
#include <QDir>
#include <QFile>
#include <QJsonArray>
#include <QJsonDocument>
#include <QNetworkReply>
#include <QNetworkRequest>
#include <QQmlEngine>
#include <QStandardPaths>
#include <QUrl>
#include <QUrlQuery>
#include <functional>

namespace {

constexpr int kDefaultPollTimeoutMs = 25000;
constexpr int kEmptyResponsePauseMs = 150;
constexpr int kFirstRetryMs = 1000;
constexpr int kMaxRetryMs = 5000;

QString defaultVaultDirectory() {
    QString env = qEnvironmentVariable("NOTESMAX_VAULT_DIR").trimmed();
    if (env.isEmpty())
        env = qEnvironmentVariable("OMAWRITE_VAULT_DIR").trimmed();
    if (!env.isEmpty())
        return QDir::cleanPath(env);
    QString docs = QStandardPaths::writableLocation(QStandardPaths::DocumentsLocation);
    if (docs.isEmpty())
        docs = QDir::homePath();
    return QDir(docs).filePath(QStringLiteral("Notesmax"));
}

int defaultDaemonPort() {
    QString env = qEnvironmentVariable("NOTESMAX_SYNC_PORT").trimmed();
    if (env.isEmpty())
        env = qEnvironmentVariable("OMAWRITE_SYNC_PORT").trimmed();
    bool ok = false;
    const int parsed = env.toInt(&ok);
    if (ok && parsed > 0 && parsed < 65536)
        return parsed;
    return 47821;
}

void registerDeviceLinkType() {
    qmlRegisterType<DeviceLink>("notesmex.link", 1, 0, "DeviceLink");
}

} // namespace

Q_COREAPP_STARTUP_FUNCTION(registerDeviceLinkType)

DeviceLink::DeviceLink(QObject *parent)
    : QObject(parent)
    , m_port(defaultDaemonPort())
    , m_vaultDir(defaultVaultDirectory()) {
    m_pollTimer.setSingleShot(true);
    connect(&m_pollTimer, &QTimer::timeout, this, [this]() {
        if (m_running)
            pollOnce();
    });
}

DeviceLink::~DeviceLink() {
    stop();
}

void DeviceLink::setDaemonPort(int port) {
    if (port <= 0 || port >= 65536 || port == m_port)
        return;
    m_port = port;
    emit daemonPortChanged();
}

void DeviceLink::setVaultDir(const QString &dir) {
    const QString cleaned = dir.isEmpty() ? QString() : QDir::cleanPath(dir);
    if (cleaned == m_vaultDir)
        return;
    m_vaultDir = cleaned;
    emit vaultDirChanged();
}

void DeviceLink::setPollTimeoutMs(int ms) {
    const int clamped = qBound(200, ms, 120000);
    if (clamped == m_pollTimeoutMs)
        return;
    m_pollTimeoutMs = clamped;
    emit pollTimeoutMsChanged();
}

QString DeviceLink::baseUrl() const {
    return QStringLiteral("http://127.0.0.1:%1").arg(m_port);
}

QString DeviceLink::adminToken() const {
    if (m_vaultDir.isEmpty())
        return {};
    QFile f(QDir(m_vaultDir).filePath(QStringLiteral(".notesmax-sync/local-admin.token")));
    if (!f.open(QIODevice::ReadOnly))
        return {};
    return QString::fromUtf8(f.readAll()).trimmed();
}

QNetworkRequest DeviceLink::makeRequest(const QString &path, bool jsonBody) const {
    QNetworkRequest req(QUrl(baseUrl() + path));
    const QString token = adminToken();
    if (!token.isEmpty())
        req.setRawHeader(QByteArrayLiteral("X-Notesmax-Admin-Token"), token.toUtf8());
    if (jsonBody)
        req.setHeader(QNetworkRequest::ContentTypeHeader, QStringLiteral("application/json"));
    return req;
}

void DeviceLink::start() {
    if (m_running)
        return;
    m_running = true;
    m_retryDelayMs = 0;
    pollOnce();
    refreshDevices();
}

void DeviceLink::stop() {
    if (!m_running && !m_pollReply)
        return;
    m_running = false;
    m_pollTimer.stop();
    setConnected(false);
    if (m_pollReply) {
        QNetworkReply *reply = m_pollReply;
        m_pollReply.clear();
        reply->disconnect(this);
        reply->abort();
        reply->deleteLater();
    }
}

void DeviceLink::schedulePoll(int delayMs) {
    if (!m_running)
        return;
    m_pollTimer.start(qMax(0, delayMs));
}

void DeviceLink::pollOnce() {
    if (!m_running || m_pollReply)
        return;
    QUrl url(baseUrl() + QStringLiteral("/local/events"));
    QUrlQuery query;
    query.addQueryItem(QStringLiteral("since"), QString::number(m_cursor));
    query.addQueryItem(QStringLiteral("timeout"), QString::number(m_pollTimeoutMs));
    url.setQuery(query);
    QNetworkRequest req(url);
    const QString token = adminToken();
    if (!token.isEmpty())
        req.setRawHeader(QByteArrayLiteral("X-Notesmax-Admin-Token"), token.toUtf8());
    req.setTransferTimeout(m_pollTimeoutMs + 10000);
    QNetworkReply *reply = m_network.get(req);
    m_pollReply = reply;
    connect(reply, &QNetworkReply::finished, this, [this, reply]() { handlePollReply(reply); });
}

void DeviceLink::handlePollReply(QNetworkReply *reply) {
    if (reply != m_pollReply) {
        reply->deleteLater();
        return;
    }
    m_pollReply.clear();
    const QByteArray body = reply->readAll();
    const auto err = reply->error();
    const int status = reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt();
    reply->deleteLater();
    if (!m_running)
        return;

    if (status == 401) {
        setConnected(false);
        setError(QStringLiteral("Sync daemon rejected local credentials (HTTP 401); "
                                "update/restart both apps."));
        m_retryDelayMs = kFirstRetryMs;
        schedulePoll(m_retryDelayMs);
        return;
    }
    if (err != QNetworkReply::NoError || status < 200 || status >= 300) {
        setConnected(false);
        if (status > 0) {
            setError(QStringLiteral("Sync daemon event hub unavailable (HTTP %1).").arg(status));
        } else {
            setError(QStringLiteral("Sync daemon is not running on port %1.").arg(m_port));
        }
        m_retryDelayMs = m_retryDelayMs <= 0 ? kFirstRetryMs : qMin(m_retryDelayMs * 2, kMaxRetryMs);
        schedulePoll(m_retryDelayMs);
        return;
    }

    QJsonParseError parseError;
    const QJsonDocument doc = QJsonDocument::fromJson(body, &parseError);
    if (parseError.error != QJsonParseError::NoError || !doc.isObject()) {
        setConnected(false);
        setError(QStringLiteral("Sync daemon sent an unreadable event response."));
        m_retryDelayMs = m_retryDelayMs <= 0 ? kFirstRetryMs : qMin(m_retryDelayMs * 2, kMaxRetryMs);
        schedulePoll(m_retryDelayMs);
        return;
    }

    setConnected(true);
    setError(QString());
    m_retryDelayMs = 0;
    const QJsonObject obj = doc.object();
    const bool hadEvents = !obj.value(QStringLiteral("events")).toArray().isEmpty();
    handleEventResponse(obj);
    schedulePoll(hadEvents ? 0 : kEmptyResponsePauseMs);
}

void DeviceLink::handleEventResponse(const QJsonObject &obj) {
    const int responseCursor = obj.value(QStringLiteral("cursor")).toInt(m_cursor);
    const bool resync = obj.value(QStringLiteral("resync")).toBool(false);
    const bool restarted = m_cursor > 0 && responseCursor < m_cursor;

    int applied = 0;
    int highestSeq = m_cursor;
    const QJsonArray events = obj.value(QStringLiteral("events")).toArray();
    for (const QJsonValue &value : events) {
        const QJsonObject event = value.toObject();
        const int seq = event.value(QStringLiteral("seq")).toInt(0);
        if (seq > 0 && seq <= m_cursor)
            continue;
        applyEvent(event);
        if (seq > highestSeq)
            highestSeq = seq;
        ++applied;
    }

    if (resync || restarted) {
        // The daemon restarted or dropped events past its ring: take the
        // daemon's cursor and pull a fresh device snapshot.
        m_cursor = responseCursor;
        refreshDevices();
    } else {
        m_cursor = qMax(highestSeq, responseCursor);
    }
}

void DeviceLink::applyEvent(const QJsonObject &event) {
    const QString type = event.value(QStringLiteral("type")).toString();
    const QString from = event.value(QStringLiteral("from")).toString();
    const QVariantMap data = event.value(QStringLiteral("data")).toObject().toVariantMap();
    if (type.isEmpty())
        return;
    emit eventReceived(type, from, data);

    if (type == QLatin1String("ping")) {
        emit pingReceived(from, data);
    } else if (type == QLatin1String("battery")) {
        const QVariantMap battery{
            {QStringLiteral("level"), data.value(QStringLiteral("level")).toInt()},
            {QStringLiteral("charging"), data.value(QStringLiteral("charging")).toBool()},
        };
        updateDevice(from, [battery](QVariantMap &device) { device[QStringLiteral("battery")] = battery; });
        emit batteryReceived(from, data);
    } else if (type == QLatin1String("notification.posted")) {
        const QString key = data.value(QStringLiteral("key")).toString();
        QSet<QString> &keys = m_notificationKeys[from];
        if (!key.isEmpty())
            keys.insert(key);
        const int tracked = keys.size();
        updateDevice(from, [tracked](QVariantMap &device) {
            const int current = device.value(QStringLiteral("notificationCount")).toInt();
            device[QStringLiteral("notificationCount")] = qMax(current, tracked);
        });
        emit notificationPosted(from, data);
    } else if (type == QLatin1String("notification.removed")) {
        const QString key = data.value(QStringLiteral("key")).toString();
        if (m_notificationKeys.contains(from)) {
            m_notificationKeys[from].remove(key);
            m_notificationKeys[from].remove(QString());
        }
        updateDevice(from, [](QVariantMap &device) {
            const int current = device.value(QStringLiteral("notificationCount")).toInt();
            device[QStringLiteral("notificationCount")] = qMax(0, current - 1);
        });
        emit notificationRemoved(from, data);
    } else if (type == QLatin1String("media.state")) {
        updateDevice(from, [data](QVariantMap &device) { device[QStringLiteral("media")] = data; });
        emit mediaStateReceived(from, data);
    } else if (type == QLatin1String("share.text")) {
        emit shareTextReceived(from, data);
    } else if (type == QLatin1String("file.offer")) {
        emit fileOfferReceived(from, data);
    } else if (type == QLatin1String("file.received")) {
        emit fileReceived(from, data);
    } else if (type == QLatin1String("clipboard.changed")) {
        emit clipboardChangedReceived(from, data);
    } else if (type == QLatin1String("command.result")) {
        emit commandResultReceived(from, data);
    } else if (type == QLatin1String("presence") || type == QLatin1String("device.online")
               || type == QLatin1String("device.offline")) {
        refreshDevices();
    }
}

void DeviceLink::updateDevice(const QString &id, const std::function<void(QVariantMap &)> &mutate) {
    if (id.isEmpty())
        return;
    for (int i = 0; i < m_devices.size(); ++i) {
        QVariantMap device = m_devices.at(i).toMap();
        if (device.value(QStringLiteral("id")).toString() != id)
            continue;
        mutate(device);
        m_devices[i] = device;
        emit devicesChanged();
        return;
    }
}

void DeviceLink::refreshDevices() {
    if (m_vaultDir.isEmpty() && adminToken().isEmpty()) {
        // Still allow the request: a daemon without an admin token answers 401
        // and the caller surfaces that error.
    }
    QNetworkRequest req = makeRequest(QStringLiteral("/local/devices"), false);
    req.setTransferTimeout(4000);
    QNetworkReply *reply = m_network.get(req);
    connect(reply, &QNetworkReply::finished, this, [this, reply]() {
        const QByteArray body = reply->readAll();
        const auto err = reply->error();
        const int status = reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt();
        reply->deleteLater();
        if (err != QNetworkReply::NoError || status < 200 || status >= 300) {
            if (status == 401)
                setError(QStringLiteral("Sync daemon rejected local credentials (HTTP 401); "
                                        "update/restart both apps."));
            return;
        }
        const QJsonDocument doc = QJsonDocument::fromJson(body);
        if (!doc.isObject())
            return;
        applySnapshot(doc.object());
    });
}

void DeviceLink::applySnapshot(const QJsonObject &obj) {
    QVariantList devices;
    const QJsonArray list = obj.value(QStringLiteral("devices")).toArray();
    for (const QJsonValue &value : list) {
        QVariantMap device = value.toObject().toVariantMap();
        const QString id = device.value(QStringLiteral("id")).toString();
        if (m_notificationKeys.contains(id) && !m_notificationKeys.value(id).isEmpty()) {
            const int tracked = m_notificationKeys.value(id).size();
            device[QStringLiteral("notificationCount")] =
                qMax(device.value(QStringLiteral("notificationCount")).toInt(), tracked);
        }
        devices.append(device);
    }

    QStringList caps;
    for (const QJsonValue &value : obj.value(QStringLiteral("capabilities")).toArray())
        caps.append(value.toString());

    const QVariantMap desktop = obj.value(QStringLiteral("desktop")).toObject().toVariantMap();
    const bool devicesDiffer = devices != m_devices;
    const bool desktopDiffer = desktop != m_desktop;
    const bool capsDiffer = caps != m_capabilities;
    m_devices = devices;
    m_desktop = desktop;
    m_capabilities = caps;
    if (devicesDiffer)
        emit devicesChanged();
    if (desktopDiffer)
        emit desktopChanged();
    if (capsDiffer)
        emit capabilitiesChanged();
}

void DeviceLink::setConnected(bool value) {
    if (m_connected == value)
        return;
    m_connected = value;
    emit connectedChanged();
}

void DeviceLink::setError(const QString &value) {
    if (m_error == value)
        return;
    m_error = value;
    emit errorChanged();
}

QString DeviceLink::normalizePath(const QString &path) {
    QString normalized = path.trimmed();
    if (normalized.isEmpty() || normalized.contains(QStringLiteral("://"))
        || normalized.contains(QStringLiteral("..")))
        return {};
    if (!normalized.startsWith(QLatin1Char('/')))
        normalized.prepend(QStringLiteral("/local/"));
    else if (!normalized.startsWith(QStringLiteral("/local/")))
        normalized.prepend(QStringLiteral("/local"));
    return normalized;
}

void DeviceLink::send(const QString &path, const QVariantMap &body) {
    const QString normalized = normalizePath(path);
    if (normalized.isEmpty()) {
        emit sendFinished(path, false, 0, QStringLiteral("Invalid daemon path."));
        return;
    }
    QNetworkRequest req = makeRequest(normalized, true);
    req.setTransferTimeout(8000);
    const QByteArray payload = QJsonDocument::fromVariant(body).toJson(QJsonDocument::Compact);
    QNetworkReply *reply = m_network.post(req, payload);
    connect(reply, &QNetworkReply::finished, this, [this, reply, path, normalized]() {
        const auto err = reply->error();
        const int status = reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt();
        reply->deleteLater();
        if (err != QNetworkReply::NoError || status < 200 || status >= 300) {
            QString message;
            if (status == 401)
                message = QStringLiteral("Sync daemon rejected local credentials (HTTP 401); "
                                         "update/restart both apps.");
            else if (status > 0)
                message = QStringLiteral("Sync daemon rejected %1 (HTTP %2).").arg(normalized).arg(status);
            else
                message = QStringLiteral("Sync daemon is not running on port %1.").arg(m_port);
            emit sendFinished(path, false, status, message);
            return;
        }
        emit sendFinished(path, true, status, QString());
    });
}
