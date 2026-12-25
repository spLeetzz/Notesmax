#pragma once

#include <QHash>
#include <QJsonObject>
#include <QNetworkAccessManager>
#include <QObject>
#include <QPointer>
#include <QSet>
#include <QString>
#include <QStringList>
#include <QTimer>
#include <QVariantList>
#include <QVariantMap>

class QNetworkReply;
class QNetworkRequest;

// Desktop end of the notesmex daemon's event hub: a long-poll loop on
// GET /local/events that keeps the paired-device list and lets feature tiles
// react to phone events (ping, battery, notifications, media, files, share).
// Writes go through send() to the loopback /local/* admin surface; the admin
// token is read fresh from <vault>/.notesmax-sync/local-admin.token on every
// request and never exposed to QML.
class DeviceLink : public QObject {
    Q_OBJECT
    Q_PROPERTY(QVariantList devices READ devices NOTIFY devicesChanged)
    Q_PROPERTY(QVariantMap desktop READ desktop NOTIFY desktopChanged)
    Q_PROPERTY(QStringList capabilities READ capabilities NOTIFY capabilitiesChanged)
    Q_PROPERTY(bool connected READ connected NOTIFY connectedChanged)
    Q_PROPERTY(QString error READ error NOTIFY errorChanged)
    Q_PROPERTY(int daemonPort READ daemonPort WRITE setDaemonPort NOTIFY daemonPortChanged)
    Q_PROPERTY(QString vaultDir READ vaultDir WRITE setVaultDir NOTIFY vaultDirChanged)
    Q_PROPERTY(int pollTimeoutMs READ pollTimeoutMs WRITE setPollTimeoutMs NOTIFY pollTimeoutMsChanged)

public:
    explicit DeviceLink(QObject *parent = nullptr);
    ~DeviceLink() override;

    QVariantList devices() const { return m_devices; }
    QVariantMap desktop() const { return m_desktop; }
    QStringList capabilities() const { return m_capabilities; }
    bool connected() const { return m_connected; }
    QString error() const { return m_error; }
    int daemonPort() const { return m_port; }
    void setDaemonPort(int port);
    QString vaultDir() const { return m_vaultDir; }
    void setVaultDir(const QString &dir);
    int pollTimeoutMs() const { return m_pollTimeoutMs; }
    void setPollTimeoutMs(int ms);

    // True while the long-poll loop is scheduled or in flight.
    bool running() const { return m_running; }
    // Last cursor the daemon handed us; reset by a resync or daemon restart.
    int cursor() const { return m_cursor; }

    Q_INVOKABLE void start();
    Q_INVOKABLE void stop();
    Q_INVOKABLE void refreshDevices();
    // POST JSON to the daemon's local admin API. Paths are relative to the
    // loopback surface: "ping", "/ping" and "/local/ping" all mean
    // /local/ping; anything with a scheme or ".." is refused. Completion is
    // reported through sendFinished().
    Q_INVOKABLE void send(const QString &path, const QVariantMap &body = QVariantMap());

signals:
    void devicesChanged();
    void desktopChanged();
    void capabilitiesChanged();
    void connectedChanged();
    void errorChanged();
    void daemonPortChanged();
    void vaultDirChanged();
    void pollTimeoutMsChanged();

    void eventReceived(const QString &type, const QString &from, const QVariantMap &data);
    void pingReceived(const QString &from, const QVariantMap &data);
    void batteryReceived(const QString &from, const QVariantMap &data);
    void notificationPosted(const QString &from, const QVariantMap &data);
    void notificationRemoved(const QString &from, const QVariantMap &data);
    void mediaStateReceived(const QString &from, const QVariantMap &data);
    void shareTextReceived(const QString &from, const QVariantMap &data);
    void fileOfferReceived(const QString &from, const QVariantMap &data);
    void fileReceived(const QString &from, const QVariantMap &data);
    void clipboardChangedReceived(const QString &from, const QVariantMap &data);
    void commandResultReceived(const QString &from, const QVariantMap &data);
    void sendFinished(const QString &path, bool ok, int status, const QString &error);

private:
    void schedulePoll(int delayMs);
    void pollOnce();
    void handlePollReply(QNetworkReply *reply);
    void handleEventResponse(const QJsonObject &obj);
    void applyEvent(const QJsonObject &event);
    void applySnapshot(const QJsonObject &obj);
    void updateDevice(const QString &id, const std::function<void(QVariantMap &)> &mutate);
    void setConnected(bool value);
    void setError(const QString &value);
    QString baseUrl() const;
    QString adminToken() const;
    QNetworkRequest makeRequest(const QString &path, bool jsonBody) const;
    static QString normalizePath(const QString &path);

    QNetworkAccessManager m_network;
    QVariantList m_devices;
    QVariantMap m_desktop;
    QStringList m_capabilities;
    QHash<QString, QSet<QString>> m_notificationKeys;
    bool m_connected = false;
    QString m_error;
    int m_port = 47821;
    QString m_vaultDir;
    int m_pollTimeoutMs = 25000;
    int m_cursor = 0;
    bool m_running = false;
    int m_retryDelayMs = 0;
    QTimer m_pollTimer;
    QPointer<QNetworkReply> m_pollReply;
};
