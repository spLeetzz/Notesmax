#include <QFont>
#include <QFontDatabase>
#include <QApplication>
#include <QIcon>
#include <QQmlApplicationEngine>
#include <QQmlContext>
#include <QQmlError>
#include <QQuickStyle>
#include <QUrl>
#include <QWindow>
#include <QDir>
#include <QFile>
#include <QFileInfo>
#include <QSettings>
#include <QStandardPaths>
#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>

#include "backend.h"
#include "cli.h"
#include "portalfilepicker.h"
#include "systemtheme.h"
#include "translator.h"

int main(int argc, char *argv[]) {
    // Everything the app creates (settings with the AI key, vault history
    // snapshots) is owner-only by default.
    umask(077);
    // Answered before the application exists, so it needs no display.
    if (const std::optional<int> exitCode = Cli::handleArguments(argc, argv))
        return *exitCode;

    QApplication app(argc, argv);
    app.setApplicationName(QStringLiteral("notesmex"));
    app.setDesktopFileName(QStringLiteral("notesmex"));
    app.setWindowIcon(QIcon::fromTheme(QStringLiteral("notesmex")));

    QFontDatabase::addApplicationFont(QStringLiteral(":/fonts/IBMPlexMono-Regular.ttf"));
    QFontDatabase::addApplicationFont(QStringLiteral(":/fonts/IBMPlexMono-Italic.ttf"));
    QFontDatabase::addApplicationFont(QStringLiteral(":/fonts/IBMPlexMono-Bold.ttf"));
    QFontDatabase::addApplicationFont(QStringLiteral(":/fonts/IBMPlexMono-BoldItalic.ttf"));
    app.setOrganizationName(QStringLiteral("notesmex"));

    // One-time carry-over of settings from the old Notesmax and Omawrite
    // identities, so the API key, model, theme, and editor preferences
    // survive the rename.
    {
        const QString newConfig = QSettings().fileName();
        const QString configDir = QStandardPaths::writableLocation(QStandardPaths::ConfigLocation);
        const QStringList legacyConfigs = {
            QDir(configDir).filePath(QStringLiteral("Notesmax/notesmax.conf")),
            QDir(configDir).filePath(QStringLiteral("Omacom/omawrite.conf")),
        };
        if (!QFile::exists(newConfig)) {
            for (const QString &oldConfig : legacyConfigs) {
                if (oldConfig == newConfig || !QFile::exists(oldConfig))
                    continue;
                QDir().mkpath(QFileInfo(newConfig).absolutePath());
                // Create owner-only from the start: this file holds the API key.
                QFile oldFile(oldConfig);
                if (!oldFile.open(QIODevice::ReadOnly))
                    continue;
                const QByteArray bytes = oldFile.readAll();
                oldFile.close();
                const int fd = ::open(newConfig.toUtf8().constData(), O_CREAT | O_EXCL | O_WRONLY, 0600);
                bool migrated = false;
                if (fd >= 0) {
                    const char *data = bytes.constData();
                    qint64 remaining = bytes.size();
                    migrated = true;
                    while (remaining > 0) {
                        const ssize_t written = ::write(fd, data, size_t(remaining));
                        if (written <= 0) {
                            migrated = false;
                            break;
                        }
                        data += written;
                        remaining -= written;
                    }
                    ::close(fd);
                }
                if (migrated) {
                    QFile::remove(oldConfig);
                    break;
                }
            }
        }
        // Tighten a pre-existing config (e.g. created 0644 before
        // umask(077) took effect, or by an older build) to owner-only
        // before Backend/AiCompleter can write the API key into it.
        if (QFile::exists(newConfig))
            QFile::setPermissions(newConfig,
                                  QFileDevice::ReadOwner | QFileDevice::WriteOwner);
        // Security #13: a legacy config can linger beside the new one
        // (e.g. when the new config already existed, so migration never
        // ran), still holding the API key at a permissive mode. Tighten
        // it whenever it exists. Tighten, don't destroy: leave it in place.
        for (const QString &oldConfig : legacyConfigs) {
            if (oldConfig != newConfig && QFile::exists(oldConfig))
                QFile::setPermissions(oldConfig,
                                      QFileDevice::ReadOwner | QFileDevice::WriteOwner);
        }
    }

    QQuickStyle::setStyle(QStringLiteral("Material"));

    // Installed before anything is translated, and every qsTr() binding is
    // re-evaluated when the Omarchy language changes.
    Translator translator;
    app.installTranslator(&translator);

    Backend backend(&app);
    PortalFilePicker filePicker(&app);
    SystemTheme systemTheme(&app);
    backend.setDarkMode(systemTheme.darkMode());
    QObject::connect(&systemTheme, &SystemTheme::darkModeChanged, &backend,
                     &Backend::setDarkMode);

    // Carry the text scale into the default font, so the chrome that inherits
    // it (dialog titles, buttons) grows along with the writing area.
    const QFont interfaceFont(QStringLiteral("IBM Plex Mono"));
    const qreal basePointSize = interfaceFont.pointSizeF() > 0
        ? interfaceFont.pointSizeF()
        : app.font().pointSizeF();
    const int basePixelSize = interfaceFont.pixelSize() > 0
        ? interfaceFont.pixelSize()
        : app.font().pixelSize();
    const auto applyInterfaceFont = [&app, interfaceFont, basePointSize, basePixelSize](qreal textScale) {
        QFont scaled = interfaceFont;
        if (basePointSize > 0)
            scaled.setPointSizeF(basePointSize * textScale);
        else if (basePixelSize > 0)
            scaled.setPixelSize(qMax(1, qRound(basePixelSize * textScale)));
        else
            scaled.setPointSizeF(10.0 * textScale);
        app.setFont(scaled);
    };

    // The desktop sets the baseline; the backend folds the user's own text
    // size into it and reports the total.
    backend.setDesktopTextScale(systemTheme.textScale());
    applyInterfaceFont(backend.textScale());
    QObject::connect(&systemTheme, &SystemTheme::textScaleChanged, &backend,
                     &Backend::setDesktopTextScale);
    QObject::connect(&backend, &Backend::textScaleChanged, &app,
                     [&backend, applyInterfaceFont]() {
        applyInterfaceFont(backend.textScale());
    });

    QQmlApplicationEngine engine;
    QObject::connect(&engine, &QQmlApplicationEngine::warnings, &app,
                     [](const QList<QQmlError> &warnings) {
        for (const QQmlError &warning : warnings)
            qWarning().noquote() << warning.toString();
    });
    QObject::connect(&translator, &Translator::changed, &engine, &QQmlEngine::retranslate);
    QObject::connect(&translator, &Translator::changed, &backend, &Backend::retranslate);
    engine.rootContext()->setContextProperty(QStringLiteral("translator"), &translator);
    engine.rootContext()->setContextProperty(QStringLiteral("backend"), &backend);
    engine.rootContext()->setContextProperty(QStringLiteral("filePicker"), &filePicker);

    engine.load(QUrl(QStringLiteral("qrc:/Main.qml")));
    if (engine.rootObjects().isEmpty()) {
        qCritical() << "Could not load the notesmex interface; resource available:"
                    << QFile::exists(QStringLiteral(":/Main.qml"));
        return -1;
    }

    backend.setParentWindow(qobject_cast<QWindow *>(engine.rootObjects().constFirst()));

    const QStringList args = app.arguments();
    if (args.size() > 1)
        backend.openOrStartFile(QUrl::fromLocalFile(args.at(1)));

    return app.exec();
}
