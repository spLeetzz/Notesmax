#pragma once

#include <QNetworkAccessManager>
#include <QObject>
#include <QPointer>
#include <QString>
#include <QVariantList>

class QNetworkReply;

// Read side of the daemon's notification mirror: GET /local/notifications for
// one paired device over the same loopback admin surface DeviceLink writes to.
// DeviceLink only exposes POST send(), so the read path lives here and the
// admin token stays out of QML.
class NotificationFeed : public QObject {
    Q_OBJECT
    Q_PROPERTY(QVariantList notifications READ notifications NOTIFY notificationsChanged)
    Q_PROPERTY(QString error READ error NOTIFY errorChanged)
    Q_PROPERTY(bool loading READ loading NOTIFY loadingChanged)
    Q_PROPERTY(QString deviceId READ deviceId WRITE setDeviceId NOTIFY deviceIdChanged)
    Q_PROPERTY(int daemonPort READ daemonPort WRITE setDaemonPort NOTIFY daemonPortChanged)
    Q_PROPERTY(QString vaultDir READ vaultDir WRITE setVaultDir NOTIFY vaultDirChanged)

public:
    explicit NotificationFeed(QObject *parent = nullptr);

    QVariantList notifications() const { return m_notifications; }
    QString error() const { return m_error; }
    bool loading() const { return m_loading; }
    QString deviceId() const { return m_deviceId; }
    void setDeviceId(const QString &id);
    int daemonPort() const { return m_port; }
    void setDaemonPort(int port);
    QString vaultDir() const { return m_vaultDir; }
    void setVaultDir(const QString &dir);

    Q_INVOKABLE void refresh();
    Q_INVOKABLE void removeLocally(const QString &key);

signals:
    void notificationsChanged();
    void errorChanged();
    void loadingChanged();
    void deviceIdChanged();
    void daemonPortChanged();
    void vaultDirChanged();

private:
    void setError(const QString &value);
    void setLoading(bool value);
    QString adminToken() const;

    QNetworkAccessManager m_network;
    QVariantList m_notifications;
    QString m_error;
    QString m_deviceId;
    QString m_vaultDir;
    QPointer<QNetworkReply> m_reply;
    int m_port = 47821;
    bool m_loading = false;
};
