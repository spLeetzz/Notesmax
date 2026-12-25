#pragma once

#include <QHash>
#include <QObject>
#include <QString>
#include <QUrl>

class QFile;
class QNetworkAccessManager;
class QNetworkReply;

// Streams a local file to the notesmex daemon's loopback
// POST /local/files?name=&mime=[&deviceId=] route as the raw request body.
// DeviceLink::send() only posts JSON, so binary uploads need their own
// one-shot transport. The admin token is read fresh from
// <vaultDir>/.notesmax-sync/local-admin.token and the request declares
// Content-Type: application/json because the daemon's /local gate requires
// that header on every POST.
class FileUploader : public QObject {
    Q_OBJECT

public:
    explicit FileUploader(QObject *parent = nullptr);
    ~FileUploader() override;

    // Starts uploading localFile; returns an id for the progress/finished
    // signals, or "" when the file cannot be read.
    Q_INVOKABLE QString upload(const QUrl &localFile, const QString &vaultDir,
                               int port, const QString &deviceId = QString());
    Q_INVOKABLE void cancel(const QString &id);

signals:
    void uploadStarted(const QString &id, const QString &name, qint64 totalBytes);
    void uploadProgress(const QString &id, qint64 sentBytes, qint64 totalBytes);
    void uploadFinished(const QString &id, bool ok, int status, const QString &error);

private:
    void finishUpload(const QString &id, bool ok, int status, const QString &error);

    QNetworkAccessManager *m_network;
    QHash<QString, QNetworkReply *> m_replies;
    QHash<QString, QFile *> m_files;
};
