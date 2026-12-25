#include "fileUploader.h"

#include <QCoreApplication>
#include <QDir>
#include <QFile>
#include <QFileInfo>
#include <QJsonDocument>
#include <QJsonObject>
#include <QMimeDatabase>
#include <QNetworkAccessManager>
#include <QNetworkReply>
#include <QNetworkRequest>
#include <QQmlEngine>
#include <QUrlQuery>
#include <QUuid>
#include <utility>

namespace {

void registerFileUploaderType() {
    qmlRegisterType<FileUploader>("notesmex.files", 1, 0, "FileUploader");
}

QString adminTokenFor(const QString &vaultDir) {
    if (vaultDir.isEmpty())
        return {};
    QFile tokenFile(QDir(vaultDir).filePath(QStringLiteral(".notesmax-sync/local-admin.token")));
    if (!tokenFile.open(QIODevice::ReadOnly))
        return {};
    return QString::fromUtf8(tokenFile.readAll()).trimmed();
}

} // namespace

Q_COREAPP_STARTUP_FUNCTION(registerFileUploaderType)

FileUploader::FileUploader(QObject *parent)
    : QObject(parent)
    , m_network(new QNetworkAccessManager(this)) {}

FileUploader::~FileUploader() {
    for (QNetworkReply *reply : std::as_const(m_replies)) {
        reply->disconnect(this);
        reply->abort();
        reply->deleteLater();
    }
    for (QFile *file : std::as_const(m_files)) {
        file->close();
        delete file;
    }
    m_replies.clear();
    m_files.clear();
}

void FileUploader::cancel(const QString &id) {
    QNetworkReply *reply = m_replies.take(id);
    if (!reply)
        return;
    QFile *file = m_files.take(id);
    reply->disconnect(this);
    reply->abort();
    reply->deleteLater();
    if (file) {
        file->close();
        file->deleteLater();
    }
}

QString FileUploader::upload(const QUrl &localFile, const QString &vaultDir, int port,
                             const QString &deviceId) {
    const QString path = localFile.isLocalFile() ? localFile.toLocalFile() : localFile.toString();
    QFileInfo info(path);
    QFile *file = new QFile(path, this);
    if (!info.isFile() || !file->open(QIODevice::ReadOnly)) {
        file->deleteLater();
        return {};
    }
    const QString name = info.fileName();
    QString mime = QMimeDatabase().mimeTypeForFile(info, QMimeDatabase::MatchExtension).name();
    if (mime.isEmpty())
        mime = QStringLiteral("application/octet-stream");

    QUrl url;
    url.setScheme(QStringLiteral("http"));
    url.setHost(QStringLiteral("127.0.0.1"));
    url.setPort(port);
    url.setPath(QStringLiteral("/local/files"));
    QUrlQuery query;
    query.addQueryItem(QStringLiteral("name"), name);
    query.addQueryItem(QStringLiteral("mime"), mime);
    if (!deviceId.isEmpty())
        query.addQueryItem(QStringLiteral("deviceId"), deviceId);
    url.setQuery(query);

    QNetworkRequest req(url);
    // The daemon's /local gate rejects POSTs without a JSON content type even
    // when the body is the raw file bytes.
    req.setHeader(QNetworkRequest::ContentTypeHeader, QStringLiteral("application/json"));
    req.setHeader(QNetworkRequest::ContentLengthHeader, info.size());
    const QString token = adminTokenFor(vaultDir);
    if (!token.isEmpty())
        req.setRawHeader(QByteArrayLiteral("X-Notesmax-Admin-Token"), token.toUtf8());
    req.setTransferTimeout(60000);

    const QString id = QUuid::createUuid().toString(QUuid::WithoutBraces);
    QNetworkReply *reply = m_network->post(req, file);
    m_replies.insert(id, reply);
    m_files.insert(id, file);

    connect(reply, &QNetworkReply::uploadProgress, this, [this, id](qint64 sent, qint64 total) {
        emit uploadProgress(id, sent, total);
    });
    connect(reply, &QNetworkReply::finished, this, [this, id, reply]() {
        if (!m_replies.contains(id) || m_replies.value(id) != reply)
            return;
        const QByteArray body = reply->readAll();
        const auto err = reply->error();
        const int status = reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt();
        QString message;
        if (err != QNetworkReply::NoError || status < 200 || status >= 300) {
            if (status == 401)
                message = QStringLiteral("Sync daemon rejected local credentials (HTTP 401); update/restart both apps.");
            else if (status > 0) {
                const QJsonObject obj = QJsonDocument::fromJson(body).object();
                message = obj.value(QStringLiteral("error")).toString();
                if (message.isEmpty())
                    message = QStringLiteral("Sync daemon rejected the upload (HTTP %1).").arg(status);
            } else {
                message = QStringLiteral("Sync daemon is not running on port %1.").arg(reply->url().port());
            }
        }
        finishUpload(id, message.isEmpty(), status, message);
    });

    emit uploadStarted(id, name, info.size());
    return id;
}

void FileUploader::finishUpload(const QString &id, bool ok, int status, const QString &error) {
    QNetworkReply *reply = m_replies.take(id);
    if (reply) {
        reply->deleteLater();
    }
    QFile *file = m_files.take(id);
    if (file) {
        file->close();
        file->deleteLater();
    }
    emit uploadFinished(id, ok, status, error);
}
