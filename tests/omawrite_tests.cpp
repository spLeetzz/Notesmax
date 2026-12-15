#include <QtTest>
#include <QScopeGuard>
#include <QThreadPool>
#include <QSignalSpy>
#include <QSemaphore>
#include <QFont>
#include <QAbstractTextDocumentLayout>
#include <QTextBlock>
#include <QTextDocument>
#include <QTextLayout>
#include <QQmlComponent>
#include <QQmlContext>
#include <QQmlEngine>
#include <QQuickWindow>
#include <QQuickStyle>
#include <QQuickItem>
#include <QQuickTextDocument>
#include <QStandardPaths>
#include <QClipboard>
#include <QMimeData>
#include <private/qguiapplication_p.h>
#include <qpa/qplatformtheme.h>
#include "cli.h"

#include "backend.h"
#include "aicompleter.h"
#include "markdownhighlighter.h"
#include "portalfilepicker.h"
#include "translator.h"

#include <QDBusConnection>
#include <QDBusMessage>
#include <QDBusObjectPath>
#include <QJsonArray>
#include <QJsonDocument>
#include <QJsonObject>
#include <QProcess>
#include <QRegularExpression>
#include <QSet>
#include <QTcpServer>
#include <QTcpSocket>

class FakePortalRequest : public QObject {
    Q_OBJECT
    Q_CLASSINFO("D-Bus Interface", "org.freedesktop.portal.Request")

public:
    bool closed = false;

public slots:
    void Close() { closed = true; }
};

class FakePortalChooser : public QObject {
    Q_OBJECT
    Q_CLASSINFO("D-Bus Interface", "org.freedesktop.portal.FileChooser")

public:
    FakePortalChooser(QDBusConnection bus, QString clientService, FakePortalRequest *request)
        : m_bus(std::move(bus)), m_clientService(std::move(clientService)), m_request(request) {}

    QString lastMethod;
    QString lastTitle;
    QVariantMap lastOptions;
    QString lastRequestPath;

    void respond(uint code, const QVariantMap &results = {}) {
        QDBusMessage signal = QDBusMessage::createSignal(
            lastRequestPath, QStringLiteral("org.freedesktop.portal.Request"),
            QStringLiteral("Response"));
        signal << code << results;
        m_bus.send(signal);
    }

public slots:
    QDBusObjectPath OpenFile(const QString &, const QString &title, const QVariantMap &options) {
        return handleCall(QStringLiteral("OpenFile"), title, options);
    }

    QDBusObjectPath SaveFile(const QString &, const QString &title, const QVariantMap &options) {
        return handleCall(QStringLiteral("SaveFile"), title, options);
    }

private:
    QDBusObjectPath handleCall(const QString &method, const QString &title,
                               const QVariantMap &options) {
        lastMethod = method;
        lastTitle = title;
        lastOptions = options;
        if (!lastRequestPath.isEmpty())
            m_bus.unregisterObject(lastRequestPath);
        QString sender = m_clientService.mid(1);
        sender.replace(QLatin1Char('.'), QLatin1Char('_'));
        lastRequestPath = QStringLiteral("/org/freedesktop/portal/desktop/request/%1/%2")
                              .arg(sender, options.value(QStringLiteral("handle_token")).toString());
        m_bus.registerObject(lastRequestPath, m_request, QDBusConnection::ExportAllSlots);
        return QDBusObjectPath(lastRequestPath);
    }

    QDBusConnection m_bus;
    QString m_clientService;
    FakePortalRequest *m_request;
};

// Wraps the active platform theme and swaps the keys for the next and
// previous character, as a theme like KDE Plasma's or qt6ct may change them.
class SwappedCharacterKeysTheme : public QPlatformTheme {
public:
    explicit SwappedCharacterKeysTheme(QPlatformTheme *base) : m_base(base) {}

    QList<QKeySequence> keyBindings(QKeySequence::StandardKey key) const override {
        if (key == QKeySequence::MoveToNextChar)
            return m_base->keyBindings(QKeySequence::MoveToPreviousChar);
        if (key == QKeySequence::MoveToPreviousChar)
            return m_base->keyBindings(QKeySequence::MoveToNextChar);
        return m_base->keyBindings(key);
    }
    const QPalette *palette(Palette type) const override { return m_base->palette(type); }
    const QFont *font(Font type) const override { return m_base->font(type); }
    QVariant themeHint(ThemeHint hint) const override { return m_base->themeHint(hint); }
    Qt::ColorScheme colorScheme() const override { return m_base->colorScheme(); }

private:
    QPlatformTheme *m_base;
};

// Counts QML "Binding loop detected" warnings while it is alive, forwarding
// everything to the previous handler so test output stays intact.
class BindingLoopCounter {
public:
    BindingLoopCounter() {
        s_count = 0;
        m_previous = qInstallMessageHandler(handle);
        s_previous = m_previous;
    }
    ~BindingLoopCounter() { qInstallMessageHandler(m_previous); }
    int count() const { return s_count; }

private:
    static void handle(QtMsgType type, const QMessageLogContext &context, const QString &message) {
        if (message.contains(QLatin1String("Binding loop detected")))
            ++s_count;
        if (s_previous)
            s_previous(type, context, message);
    }
    static inline int s_count = 0;
    static inline QtMessageHandler s_previous = nullptr;
    QtMessageHandler m_previous = nullptr;
};

// Omawrite's sources, beside the tests.
static QString sourceFolder() {
    return QFileInfo(QFINDTESTDATA("../src/Main.qml")).absolutePath();
}

// A source file with its comments left out (their examples aren't calls)
// and its strings kept whole, so neither hides the other.
static QString withoutComments(const QString &text, bool cpp) {
    QString out;
    for (qsizetype i = 0; i < text.size();) {
        const QChar c = text.at(i);
        if (text.mid(i, 2) == QLatin1String("//")) {
            const qsizetype end = text.indexOf(QLatin1Char('\n'), i);
            i = end < 0 ? text.size() : end;
        } else if (text.mid(i, 2) == QLatin1String("/*")) {
            const qsizetype end = text.indexOf(QLatin1String("*/"), i + 2);
            i = end < 0 ? text.size() : end + 2;
        } else if (cpp && c == QLatin1Char('"') && i > 0 && text.at(i - 1) == QLatin1Char('R')) {
            // A raw string (a pattern) is no translation; it is left out whole.
            const qsizetype open = text.indexOf(QLatin1Char('('), i);
            const QString close = QLatin1Char(')') + text.mid(i + 1, open - i - 1) + QLatin1Char('"');
            out += QLatin1String("\"\"");
            i = text.indexOf(close, open) + close.size();
        } else if (c == QLatin1Char('"') || c == QLatin1Char('\'') || c == QLatin1Char('`')) {
            qsizetype end = i + 1;
            while (end < text.size() && text.at(end) != c)
                end += text.at(end) == QLatin1Char('\\') ? 2 : 1;
            out += text.mid(i, end + 1 - i);
            i = end + 1;
        } else {
            out += c;
            ++i;
        }
    }
    return out;
}

// Every text the sources hand to qsTr() or tr(), and whether any call also
// passes it a count (its third argument). A call whose text isn't a literal
// can't be in a catalog, and is reported in `problems`.
static QMap<QString, bool> translatables(const QString &folder, QStringList *problems) {
    static const QRegularExpression call(QString::fromLatin1(R"(\b(qsTr|tr)\s*\()"));
    static const QRegularExpression literal(QString::fromLatin1(R"(^\s*(["'])((?:\\.|(?!\1).)*)\1)"),
                                            QRegularExpression::DotMatchesEverythingOption);
    QMap<QString, bool> found;
    const QStringList filters{QStringLiteral("*.qml"), QStringLiteral("*.js"),
                              QStringLiteral("*.cpp"), QStringLiteral("*.h")};
    for (const QFileInfo &info : QDir(folder).entryInfoList(filters, QDir::Files)) {
        QFile file(info.filePath());
        if (!file.open(QIODevice::ReadOnly))
            continue;
        const bool cpp = info.suffix() == QLatin1String("cpp") || info.suffix() == QLatin1String("h");
        const QString code = withoutComments(QString::fromUtf8(file.readAll()), cpp);
        for (auto calls = call.globalMatch(code); calls.hasNext();) {
            const auto match = calls.next();
            qsizetype at = match.capturedEnd();
            const auto part = literal.match(code.mid(at));
            if (!part.hasMatch()) {
                *problems << info.fileName() + QStringLiteral(": not a literal: ")
                                 + code.mid(match.capturedStart(), 60);
                continue;
            }
            const QString text = part.captured(2).replace(QStringLiteral("\\\""), QStringLiteral("\""));
            at += part.capturedEnd();
            // The arguments after the text, up to the call's closing parenthesis.
            int depth = 0, commas = 0;
            for (; at < code.size(); ++at) {
                const QChar c = code.at(at);
                if (c == QLatin1Char('"') || c == QLatin1Char('\'')) {
                    for (++at; at < code.size() && code.at(at) != c;
                         at += code.at(at) == QLatin1Char('\\') ? 2 : 1) { }
                } else if (c == QLatin1Char('(') || c == QLatin1Char('[') || c == QLatin1Char('{')) {
                    ++depth;
                } else if (c == QLatin1Char(')') || c == QLatin1Char(']') || c == QLatin1Char('}')) {
                    if (depth-- == 0)
                        break;
                } else if (c == QLatin1Char(',') && depth == 0) {
                    ++commas;
                }
            }
            found[text] = found.value(text) || commas >= 2;
        }
    }
    return found;
}

static QJsonObject readCatalog(const QString &path, QStringList *problems) {
    QFile file(path);
    if (!file.open(QIODevice::ReadOnly)) {
        *problems << path + QStringLiteral(": can't be read");
        return {};
    }
    QJsonParseError error;
    const QJsonDocument document = QJsonDocument::fromJson(file.readAll(), &error);
    if (!document.isObject())
        *problems << path + QStringLiteral(": not a JSON object: ") + error.errorString();
    return document.object();
}

// The placeholders in a text, sorted: %1 to %9, and the count (%n).
static QStringList placeholders(const QString &text) {
    static const QRegularExpression placeholder(QStringLiteral("%L?[1-9n]"));
    QStringList found;
    for (auto it = placeholder.globalMatch(text); it.hasNext();)
        found << it.next().captured();
    found.sort();
    return found;
}

// The letter "&" marks in a button label, as SquareDialogButton reads it.
static QString accessKey(const QString &label) {
    static const QRegularExpression marked(QStringLiteral("&([^&\\s])"));
    const auto match = marked.match(QString(label).remove(QStringLiteral("&&")));
    return match.hasMatch() ? match.captured(1).toUpper() : QString();
}

// What's wrong with the translations in `folder`, measured against its
// en.json: an unknown language, empty or broken translations, plural forms
// that don't fit the language's rule, and access keys the unsaved-changes
// prompt can't tell apart or bind. A string a catalog lacks is not a
// problem: the app shows the English meanwhile, so a new string never waits
// on 49 languages.
static QStringList catalogProblems(const QString &folder) {
    static const QStringList codes{
        "ar", "bg", "bn", "ca", "cs", "da", "de", "el", "es-MX", "et", "fa", "fi", "fil",
        "fr", "ga", "he", "hi", "hr", "hu", "id", "is", "it", "ja", "ko", "lt", "lv", "ms",
        "nl", "no", "pl", "pt", "pt-BR", "ro", "ru", "si", "sk", "sl", "sr", "sv", "sw",
        "ta", "th", "tr", "uk", "ur", "uz", "vi", "zh-CN", "zh-TW"};
    QStringList problems;
    const QJsonObject english = readCatalog(folder + QStringLiteral("/en.json"), &problems);
    for (const QFileInfo &file : QDir(folder).entryInfoList({QStringLiteral("*.json")}, QDir::Files)) {
        const QString code = file.completeBaseName();
        if (code == QLatin1String("en"))
            continue;
        if (!codes.contains(code)) {
            problems << file.fileName() + QStringLiteral(": not one of Omarchy's language codes");
            continue;
        }
        const QJsonObject catalog = readCatalog(file.filePath(), &problems);

        // The categories the language's rule reaches, and "other" always.
        QSet<QString> categories{QStringLiteral("other"), Translator::pluralCategory(code, 1000000)};
        for (long long n = 0; n <= 1000; ++n)
            categories << Translator::pluralCategory(code, n);

        for (auto it = english.begin(); it != english.end(); ++it) {
            const QJsonValue translated = catalog.value(it.key());
            const QString where = code + QStringLiteral(": ") + it.key() + QStringLiteral(": ");
            if (translated.isUndefined())
                continue;
            if (it.value().isString()) {
                if (!translated.isString() || translated.toString().isEmpty())
                    problems << where + QStringLiteral("needs a translation");
                else if (placeholders(translated.toString()) != placeholders(it.key()))
                    problems << where + QStringLiteral("has other placeholders than the English");
                continue;
            }
            const QJsonObject forms = translated.toObject();
            const QStringList given = forms.keys();
            if (!translated.isObject() || QSet<QString>(given.begin(), given.end()) != categories) {
                QStringList wanted(categories.begin(), categories.end());
                wanted.sort();
                problems << where + QStringLiteral("needs exactly the plural forms ") + wanted.join(QStringLiteral(", "));
                continue;
            }
            for (auto form = forms.begin(); form != forms.end(); ++form) {
                if (!form.value().toString().contains(QStringLiteral("%n")))
                    problems << where + form.key() + QStringLiteral(" needs its %n");
            }
        }

        QStringList keys;
        for (const char *label : {"&Cancel", "&Discard", "&Save"}) {
            const QString translated = catalog.value(QLatin1String(label)).toString(QLatin1String(label));
            const QString key = accessKey(translated);
            if (key.isEmpty())
                problems << code + QStringLiteral(": ") + QLatin1String(label) + QStringLiteral(": needs an access key");
            else if (keys.contains(key))
                problems << code + QStringLiteral(": ") + QLatin1String(label) + QStringLiteral(": shares its access key");
            else if (QKeySequence(key).count() != 1 || QKeySequence(key)[0].key() == Qt::Key_unknown)
                problems << code + QStringLiteral(": ") + QLatin1String(label) + QStringLiteral(": has an access key Qt cannot bind");
            keys << key;
        }
    }
    return problems;
}

class OmawriteTest : public QObject {
    Q_OBJECT

private slots:
    void initTestCase() {
        QStandardPaths::setTestModeEnabled(true);
        // A crashed/interrupted run can leave a recovery snapshot in the
        // stable test-mode AppData dir; attachDocument would replay it into
        // the next run's editor and poison document-state tests.
        const QDir appDataDir(QStandardPaths::writableLocation(QStandardPaths::AppDataLocation));
        for (const QString &name : appDataDir.entryList(
                 {QStringLiteral("recovery-*.json"), QStringLiteral("recovery-*.lock")}, QDir::Files))
            QFile::remove(appDataDir.filePath(name));
        QVERIFY(m_settingsDirectory.isValid());
        QQuickStyle::setStyle(QStringLiteral("Material"));
        QSettings::setDefaultFormat(QSettings::IniFormat);
        QSettings::setPath(QSettings::IniFormat, QSettings::UserScope,
                           m_settingsDirectory.path());
    }

    void init() {
        // Per-test: an earlier test's autosave can leave a recovery snapshot
        // that the next Backend would restore into its editor.
        const QDir appDataDir(QStandardPaths::writableLocation(QStandardPaths::AppDataLocation));
        for (const QString &name : appDataDir.entryList(
                 {QStringLiteral("recovery-*.json"), QStringLiteral("recovery-*.lock")}, QDir::Files))
            QFile::remove(appDataDir.filePath(name));
        // Persisted open tabs from an earlier test would leak into this one.
        QSettings().remove(QStringLiteral("editor/openTabs"));
        QSettings().remove(QStringLiteral("editor/activeTabIndex"));
        // Persisted window geometry from an earlier test's Main.qml window
        // (Component.onDestruction saves it) would shrink this test's window.
        QSettings().remove(QStringLiteral("window/x"));
        QSettings().remove(QStringLiteral("window/y"));
        QSettings().remove(QStringLiteral("window/width"));
        QSettings().remove(QStringLiteral("window/height"));
        QSettings().remove(QStringLiteral("window/maximized"));
        QSettings().sync();
    }

    void countsWords() {
        QCOMPARE(Backend::countWords(QStringLiteral("one two-three don't 42")), 4);
        QCOMPARE(Backend::countWords(QStringLiteral("你好世界")), 4);
        QCOMPARE(Backend::countWords(QStringLiteral("你好 世界")), 4);
        QCOMPARE(Backend::countWords(QStringLiteral("中文 iPad AI")), 4);
        QCOMPARE(Backend::countWords(QStringLiteral("foo中bar")), 3);
        QCOMPARE(Backend::countWords(QStringLiteral("日本語テスト")), 6);
        QCOMPARE(Backend::countWords(QStringLiteral("你好，世界。")), 4);
        QCOMPARE(Backend::countWords(QStringLiteral("コーヒー")), 4);
        QCOMPARE(Backend::countWords(QStringLiteral("か\u3099")), 1); // が, decomposed
        QCOMPARE(Backend::countWords(QStringLiteral("𠀀𠀁 foo")), 3);
        QCOMPARE(Backend::countWords(QStringLiteral("안녕하세요 세계")), 2);
        QCOMPARE(Backend::countWords(QStringLiteral("foo--bar foo- -bar a'-b")), 6);
        QCOMPARE(Backend::countWords(QStringLiteral("foo-中bar")), 3);
        QCOMPARE(Backend::countWords(QStringLiteral("ｺｰﾋｰ")), 4);
        QCOMPARE(Backend::countWords(QStringLiteral("〆〼")), 2);
        QCOMPARE(Backend::countWords(QString()), 0);
    }

    void searchIgnoresDiacriticsTheQueryLeavesOut() {
        using Matches = QList<int>;
        const auto find = [](const QString &text, const QString &query) {
            return MarkdownHighlighter::findMatches(text, query);
        };

        // Plain letters find their accented forms, in either case.
        QCOMPARE(find(QStringLiteral("Țară și ŞTIRI"), QStringLiteral("tara")), Matches({0}));
        QCOMPARE(find(QStringLiteral("Țară și ŞTIRI"), QStringLiteral("si")), Matches({5}));
        QCOMPARE(find(QStringLiteral("Țară și ŞTIRI"), QStringLiteral("stiri")), Matches({8}));
        QCOMPARE(find(QStringLiteral("în câmp"), QStringLiteral("in camp")), Matches({0}));
        QCOMPARE(find(QStringLiteral("élève, Łódź, Straße"), QStringLiteral("eleve")), Matches({0}));
        QCOMPARE(find(QStringLiteral("élève, Łódź, Straße"), QStringLiteral("lodz")), Matches({7}));

        // An accented letter in the query matches only itself, though the
        // cedilla and comma-below forms of s and t are one letter.
        QCOMPARE(find(QStringLiteral("tara țară"), QStringLiteral("țară")), Matches({5}));
        QCOMPARE(find(QStringLiteral("tara Ţară"), QStringLiteral("țară")), Matches({5}));
        QCOMPARE(find(QStringLiteral("mama mamă"), QStringLiteral("mamă")), Matches({5}));

        // Scripts whose marks make different letters keep them.
        QCOMPARE(find(QStringLiteral("й и"), QStringLiteral("и")), Matches({2}));
        QCOMPARE(find(QStringLiteral("が か"), QStringLiteral("か")), Matches({2}));
        QCOMPARE(find(QStringLiteral("한 하"), QStringLiteral("하")), Matches({2}));

        // Letters beyond the Basic Multilingual Plane still ignore case.
        QCOMPARE(find(QStringLiteral("x 𐐀𐐁"), QStringLiteral("𐐨𐐩")), Matches({2}));
        QCOMPARE(find(QStringLiteral("x 𐐨𐐩"), QStringLiteral("𐐀𐐁")), Matches({2}));

        // Matches do not overlap, and a near miss does not hide the next one.
        QCOMPARE(find(QStringLiteral("aaa"), QStringLiteral("aa")), Matches({0}));
        QCOMPARE(find(QStringLiteral("tțara"), QStringLiteral("țara")), Matches({1}));

        // Decomposed (NFD) text and query match their composed forms, and
        // spans come back in the original text's units.
        const QString nfdTara = QStringLiteral("t") + QChar(0x0326) + QStringLiteral("ara");
        const QString nfcTara = QStringLiteral("țara");
        QCOMPARE(find(nfdTara, QStringLiteral("tara")), Matches({0}));
        QCOMPARE(find(nfdTara, nfcTara), Matches({0}));
        QCOMPARE(find(nfcTara, nfdTara), Matches({0}));
        const QList<MarkdownHighlighter::Span> nfdSpans =
            MarkdownHighlighter::findMatchSpans(nfdTara, QStringLiteral("tara"));
        QCOMPARE(nfdSpans.size(), 1);
        QCOMPARE(nfdSpans.first().start, 0);
        QCOMPARE(nfdSpans.first().length, 5);
        const QList<MarkdownHighlighter::Span> nfcSpans =
            MarkdownHighlighter::findMatchSpans(nfcTara, nfdTara);
        QCOMPARE(nfcSpans.size(), 1);
        QCOMPARE(nfcSpans.first().length, 4);

        // A longer NFD query still finds shorter NFC text (public API has
        // no raw-size pre-check), non-composing marks keep identity spans,
        // and grapheme-grouped compositions (Hangul, Bengali) match whole.
        QCOMPARE(find(QStringLiteral("ț"), nfdTara.left(2)), Matches({0}));
        const QList<MarkdownHighlighter::Span> mixedSpans = MarkdownHighlighter::findMatchSpans(
            nfdTara + QStringLiteral(" q") + QChar(0x0301), QStringLiteral("q"));
        QCOMPARE(mixedSpans.size(), 1);
        QCOMPARE(mixedSpans.first().start, 6);
        QCOMPARE(mixedSpans.first().length, 1);
        QCOMPARE(find(QString() + QChar(0x1112) + QChar(0x1161) + QChar(0x11AB),
                      QStringLiteral("한")), Matches({0}));
        const QList<MarkdownHighlighter::Span> hangulSpans = MarkdownHighlighter::findMatchSpans(
            QString() + QChar(0x1112) + QChar(0x1161) + QChar(0x11AB), QStringLiteral("한"));
        QCOMPARE(hangulSpans.size(), 1);
        QCOMPARE(hangulSpans.first().length, 3);
        QCOMPARE(find(QString() + QChar(0x09C7) + QChar(0x09BE),
                      QString(QChar(0x09CB))), Matches({0}));
        const QList<MarkdownHighlighter::Span> bengaliSpans = MarkdownHighlighter::findMatchSpans(
            QString() + QChar(0x09C7) + QChar(0x09BE), QString(QChar(0x09CB)));
        QCOMPARE(bengaliSpans.size(), 1);
        QCOMPARE(bengaliSpans.first().length, 2);
    }

    void restylesTheWholeDocumentWithItsLayoutFinished() {
        // Qt Quick's render thread lays out any block left without a layout,
        // starting the layout's timers from the wrong thread.
        QTextDocument document;
        document.setTextWidth(600);
        QStringList lines;
        for (int i = 0; i < 3000; ++i)
            lines << QStringLiteral("line %1 with **bold** and a [link](u)").arg(i);
        document.setPlainText(lines.join(QLatin1Char('\n')));
        MarkdownHighlighter highlighter(&document);
        document.documentLayout()->documentSize();

        const auto unlaidBlocks = [&document] {
            int count = 0;
            for (QTextBlock block = document.begin(); block.isValid(); block = block.next()) {
                if (block.layout()->lineCount() == 0)
                    ++count;
            }
            return count;
        };
        highlighter.setSearch(QStringLiteral("line"), -1);
        QCOMPARE(unlaidBlocks(), 0);
        highlighter.setSearch(QString(), -1);
        QCOMPARE(unlaidBlocks(), 0);
        highlighter.setTheme(false, QString(), QString(), QString(), QString());
        QCOMPARE(unlaidBlocks(), 0);
    }

    void normalizesLinks() {
        QCOMPARE(Backend::normalizedLinkUrl(QStringLiteral("www.example.com/path")),
                 QStringLiteral("https://www.example.com/path"));
        QCOMPARE(Backend::normalizedLinkUrl(QStringLiteral("mailto:writer@example.com")),
                 QStringLiteral("mailto:writer@example.com"));
        QVERIFY(Backend::normalizedLinkUrl(QStringLiteral("example.com")).isEmpty());
        QVERIFY(Backend::normalizedLinkUrl(QStringLiteral("file:///tmp/private")).isEmpty());
    }

    void suggestsSafeNames() {
        QCOMPARE(Backend::suggestedFileName(QStringLiteral("My first draft\nBody")),
                 QStringLiteral("My first draft.md"));
        QCOMPARE(Backend::suggestedFileName(QStringLiteral("A/B")), QStringLiteral("A-B.md"));
        QCOMPARE(Backend::suggestedFileName(QString()), QStringLiteral("Untitled.md"));
        QCOMPARE(Backend::suggestedFileName(QStringLiteral("Already.md")),
                 QStringLiteral("Already.md"));
    }

    void answersHelpBeforeOpeningAWindow() {
        const QString usage = Cli::usage();
        QVERIFY(usage.contains(QStringLiteral("notesmax [FILE]")));
        QVERIFY(usage.contains(QStringLiteral("-h, --help")));

        const auto answer = [](const QStringList &arguments) {
            return Cli::handleArguments(QStringList{QStringLiteral("omawrite")} + arguments);
        };
        QCOMPARE(answer({QStringLiteral("--help")}), std::optional<int>(0));
        QCOMPARE(answer({QStringLiteral("-h")}), std::optional<int>(0));

        // Everything else is the app's: no arguments, a file, and Qt's own
        // options, which a leading dash must not turn into an error.
        QCOMPARE(answer({}), std::nullopt);
        QCOMPARE(answer({QStringLiteral("draft.md")}), std::nullopt);
        QCOMPARE(answer({QStringLiteral("-platform"), QStringLiteral("offscreen")}),
                 std::nullopt);
        QCOMPARE(answer({QStringLiteral("-notes.md")}), std::nullopt);
    }

    void printsInPointsNotPixels() {
        QFont editorFont;
        editorFont.setPixelSize(20);
        const QFont printed = Backend::printFont(editorFont, 96.0);
        QCOMPARE(printed.pixelSize(), -1);
        QCOMPARE(printed.pointSizeF(), 15.0);
        QCOMPARE(Backend::printFont(editorFont, 0.0).pointSizeF(), 15.0);

        QFont pointFont;
        pointFont.setPointSizeF(11.0);
        QCOMPARE(Backend::printFont(pointFont, 144.0).pointSizeF(), 11.0);
    }

    void keepsNotoFromCrowdingTheFontList() {
        const QStringList fonts = Backend::selectableFontFamilies({
            QStringLiteral("Noto Sans Devanagari"), QStringLiteral("Liberation Serif"),
            QStringLiteral("Noto Serif"), QStringLiteral("Noto Sans Tamil UI"),
            QStringLiteral("adwaita Sans"), QStringLiteral("IBM Plex Mono"),
            QStringLiteral("Noto Sans"), QStringLiteral("Noto Sans Mono"),
            QStringLiteral("Liberation Serif"), QStringLiteral("Monospace"),
            QStringLiteral("Standard Symbols PS"), QStringLiteral("D050000L"),
            QStringLiteral("Noto Color Emoji"), QStringLiteral("Nimbus Sans [UKWN]"),
            QStringLiteral("Nimbus Sans [URW ]")});
        QCOMPARE(fonts, QStringList({QStringLiteral("IBM Plex Mono"),
                                     QStringLiteral("adwaita Sans"),
                                     QStringLiteral("Liberation Serif"),
                                     QStringLiteral("Nimbus Sans"),
                                     QStringLiteral("Noto Sans"),
                                     QStringLiteral("Noto Sans Mono"),
                                     QStringLiteral("Noto Serif")}));
    }

    void remembersEditorFont() {
        const QString installed = Backend().availableFonts().value(1);
        QVERIFY(!installed.isEmpty());

        {
            Backend backend;
            QCOMPARE(backend.editorFont(), Backend::defaultEditorFont());
            QSignalSpy fontSpy(&backend, &Backend::editorFontChanged);
            backend.setEditorFont(installed);
            QCOMPARE(fontSpy.count(), 1);
        }

        QCOMPARE(Backend().editorFont(), installed);

        // A remembered font that has since been uninstalled falls back.
        QSettings().setValue(QStringLiteral("editor/font"), QStringLiteral("No Such Font"));
        QCOMPARE(Backend().editorFont(), Backend::defaultEditorFont());
        QSettings().remove(QStringLiteral("editor/font"));
    }

    void findsStrikethroughOutsideCode() {
        const auto markup = MarkdownHighlighter::inlineMarkup(QStringLiteral("a ~~gone~~ b"));
        QCOMPARE(markup.size(), 1);
        QCOMPARE(markup.at(0).kind, MarkdownHighlighter::InlineKind::Strikethrough);
        QCOMPARE(markup.at(0).content.start, 4);
        QCOMPARE(markup.at(0).content.length, 4);

        // Tildes in code, beside space, or in longer runs stay literal.
        QVERIFY(MarkdownHighlighter::inlineMarkup(QStringLiteral("`~~x~~`")).isEmpty());
        QVERIFY(MarkdownHighlighter::inlineMarkup(QStringLiteral("a ~~ b ~~ c")).isEmpty());
        QVERIFY(MarkdownHighlighter::inlineMarkup(QStringLiteral("~~~x~~~")).isEmpty());
    }

    void undoesAnEditInOneStep() {
        const QString mainQmlPath = QFINDTESTDATA("../src/Main.qml");
        QVERIFY(!mainQmlPath.isEmpty());

        Backend backend;
        QQmlEngine engine;
        engine.rootContext()->setContextProperty(QStringLiteral("backend"), &backend);
        QQmlComponent component(&engine, QUrl::fromLocalFile(mainQmlPath));
        QVERIFY2(component.isReady(), qPrintable(component.errorString()));
        QScopedPointer<QObject> window(component.create());
        QVERIFY2(window, qPrintable(component.errorString()));
        QObject *editor = window->findChild<QObject *>(QStringLiteral("sourceEditor"));
        QVERIFY(editor);

        editor->setProperty("text", QStringLiteral("hello world"));
        QMetaObject::invokeMethod(editor, "select", Q_ARG(int, 0), Q_ARG(int, 5));
        QMetaObject::invokeMethod(editor, "wrapSelection", Q_ARG(QVariant, QStringLiteral("**")));
        QCOMPARE(editor->property("text").toString(), QStringLiteral("**hello** world"));
        QMetaObject::invokeMethod(editor, "undo");
        QCOMPARE(editor->property("text").toString(), QStringLiteral("hello world"));
    }

    void keepsLineHeightAcrossUndoAndPaste() {
        const QString mainQmlPath = QFINDTESTDATA("../src/Main.qml");
        QVERIFY(!mainQmlPath.isEmpty());

        Backend backend;
        QQmlEngine engine;
        engine.rootContext()->setContextProperty(QStringLiteral("backend"), &backend);
        QQmlComponent component(&engine, QUrl::fromLocalFile(mainQmlPath));
        QVERIFY2(component.isReady(), qPrintable(component.errorString()));
        QScopedPointer<QObject> object(component.create());
        auto *window = qobject_cast<QQuickWindow *>(object.data());
        QVERIFY(window);
        window->show();
        QVERIFY(QTest::qWaitForWindowExposed(window));
        QObject *editor = window->findChild<QObject *>(QStringLiteral("sourceEditor"));
        QVERIFY(editor);
        auto *quickDocument = qobject_cast<QQuickTextDocument *>(
            editor->property("textDocument").value<QObject *>());
        QVERIFY(quickDocument);
        QTextDocument *document = quickDocument->textDocument();
        const auto allLinesSpaced = [document] {
            for (QTextBlock block = document->begin(); block.isValid(); block = block.next()) {
                if (block.blockFormat().lineHeight() != 140)
                    return false;
            }
            return true;
        };

        // Undoing a deleted line leaves redo working.
        editor->setProperty("text", QStringLiteral("a\nb\nc"));
        QMetaObject::invokeMethod(editor, "forceActiveFocus");
        QMetaObject::invokeMethod(editor, "select", Q_ARG(int, 2), Q_ARG(int, 4));
        QTest::keyClick(window, Qt::Key_Delete);
        QCOMPARE(editor->property("text").toString(), QStringLiteral("a\nc"));
        QMetaObject::invokeMethod(editor, "undo");
        QCOMPARE(editor->property("text").toString(), QStringLiteral("a\nb\nc"));
        QVERIFY(document->isRedoAvailable());

        // Lines written over others keep the line height, however many there are.
        editor->setProperty("text", QStringLiteral("aa\nbb\ncc"));
        QGuiApplication::clipboard()->setText(QStringLiteral("X\nY"));
        QMetaObject::invokeMethod(editor, "select", Q_ARG(int, 0), Q_ARG(int, 5));
        QMetaObject::invokeMethod(editor, "paste");
        QCOMPARE(editor->property("text").toString(), QStringLiteral("X\nY\ncc"));
        QVERIFY(allLinesSpaced());
    }

    void opensFilesWithLineHeightAndNoUndo() {
        const QString mainQmlPath = QFINDTESTDATA("../src/Main.qml");
        QVERIFY(!mainQmlPath.isEmpty());
        QTemporaryDir directory;
        QVERIFY(directory.isValid());
        const QString path = directory.filePath(QStringLiteral("notes.md"));
        const QByteArray contents("# Title\n\nSome **bold** text\n\n```\ncode\n```\n");
        QFile file(path);
        QVERIFY(file.open(QIODevice::WriteOnly));
        QCOMPARE(file.write(contents), qint64(contents.size()));
        file.close();

        Backend backend;
        QQmlEngine engine;
        engine.rootContext()->setContextProperty(QStringLiteral("backend"), &backend);
        QQmlComponent component(&engine, QUrl::fromLocalFile(mainQmlPath));
        QVERIFY2(component.isReady(), qPrintable(component.errorString()));
        QScopedPointer<QObject> object(component.create());
        auto *window = qobject_cast<QQuickWindow *>(object.data());
        QVERIFY(window);
        window->show();
        QVERIFY(QTest::qWaitForWindowExposed(window));
        auto *editor = window->findChild<QQuickItem *>(QStringLiteral("sourceEditor"));
        QVERIFY(editor);
        QTextDocument *document = qobject_cast<QQuickTextDocument *>(
            editor->property("textDocument").value<QObject *>())->textDocument();

        // Typing first leaves something to undo, which opening must drop.
        QMetaObject::invokeMethod(editor, "forceActiveFocus");
        QTest::keyClick(window, Qt::Key_D);
        QVERIFY(document->isUndoAvailable());

        // One change for the whole load: styling the text in a second pass
        // over every block is what froze the window on long files.
        QSignalSpy changes(document, &QTextDocument::contentsChange);
        backend.open(QUrl::fromLocalFile(path));
        QCOMPARE(changes.count(), 1);
        QCOMPARE(editor->property("text").toString(), QString::fromUtf8(contents));
        QVERIFY(!document->isUndoAvailable());
        QCOMPARE(editor->property("cursorPosition").toInt(), 0);
        for (QTextBlock block = document->begin(); block.isValid(); block = block.next()) {
            QCOMPARE(block.blockFormat().lineHeightType(), int(QTextBlockFormat::ProportionalHeight));
            QCOMPARE(block.blockFormat().lineHeight(), qreal(140));
        }
        QVERIFY(editor->flags().testFlag(QQuickItem::ItemObservesViewport));

        // A shorter file replaces all of the longer one.
        const QString shortPath = directory.filePath(QStringLiteral("short.md"));
        QFile shortFile(shortPath);
        QVERIFY(shortFile.open(QIODevice::WriteOnly));
        QCOMPARE(shortFile.write("Short\n"), qint64(6));
        shortFile.close();
        backend.open(QUrl::fromLocalFile(shortPath));
        QCOMPARE(editor->property("text").toString(), QStringLiteral("Short\n"));
        QCOMPARE(document->firstBlock().blockFormat().lineHeight(), qreal(140));
        QVERIFY(!document->isUndoAvailable());
    }

    void searchFollowsEditsWithoutTakingTheCaret() {
        const QString mainQmlPath = QFINDTESTDATA("../src/Main.qml");
        QVERIFY(!mainQmlPath.isEmpty());

        Backend backend;
        QQmlEngine engine;
        engine.rootContext()->setContextProperty(QStringLiteral("backend"), &backend);
        QQmlComponent component(&engine, QUrl::fromLocalFile(mainQmlPath));
        QVERIFY2(component.isReady(), qPrintable(component.errorString()));
        QScopedPointer<QObject> object(component.create());
        auto *window = qobject_cast<QQuickWindow *>(object.data());
        QVERIFY(window);
        window->show();
        QVERIFY(QTest::qWaitForWindowExposed(window));
        QObject *editor = window->findChild<QObject *>(QStringLiteral("sourceEditor"));
        QObject *searchField = window->findChild<QObject *>(QStringLiteral("searchField"));
        QVERIFY(editor);
        QVERIFY(searchField);

        editor->setProperty("text", QStringLiteral("foo bar foo"));
        QTest::keyClick(window, Qt::Key_F, Qt::ControlModifier);
        searchField->setProperty("text", QStringLiteral("foo"));
        QMetaObject::invokeMethod(window, "flushSearch");
        QCOMPARE(editor->property("selectedText").toString(), QStringLiteral("foo"));

        // Back in the text, typing goes where the caret is.
        QMetaObject::invokeMethod(editor, "forceActiveFocus");
        editor->setProperty("cursorPosition", 7);
        QTest::keyClick(window, 'x');
        QTest::keyClick(window, 'y');
        QCOMPARE(editor->property("text").toString(), QStringLiteral("foo barxy foo"));
        QCOMPARE(window->property("searchMatches").toList().size(), 2);

        // The current match's highlight leaves its old block even when text
        // above it is deleted.
        auto *quickDocument = qobject_cast<QQuickTextDocument *>(
            editor->property("textDocument").value<QObject *>());
        QVERIFY(quickDocument);
        QTextDocument *document = quickDocument->textDocument();
        const auto matchBackground = [document](int blockNumber) {
            const QTextBlock block = document->findBlockByNumber(blockNumber);
            for (const QTextLayout::FormatRange &range : block.layout()->formats()) {
                if (range.start == 0 && range.format.hasProperty(QTextFormat::BackgroundBrush))
                    return range.format.background().color();
            }
            return QColor();
        };
        editor->setProperty("text", QStringLiteral("long text\nfoo\nfoo"));
        searchField->setProperty("text", QStringLiteral("x"));
        QMetaObject::invokeMethod(window, "flushSearch");
        searchField->setProperty("text", QStringLiteral("foo"));
        QMetaObject::invokeMethod(window, "flushSearch");
        QMetaObject::invokeMethod(window, "moveSearch", Q_ARG(QVariant, 1));
        const QColor current = matchBackground(2);
        const QColor other = matchBackground(1);
        QVERIFY(current.isValid() && other.isValid() && current != other);
        QMetaObject::invokeMethod(editor, "remove", Q_ARG(int, 0), Q_ARG(int, 10));
        const int caretAfterRemove = editor->property("cursorPosition").toInt();
        const int selectionStartAfterRemove = editor->property("selectionStart").toInt();
        const int selectionEndAfterRemove = editor->property("selectionEnd").toInt();
        // Real debounce path: the edit restarts searchFollowDelay (150 ms,
        // Main.qml), which settles caret-preserving. Poll for that settle:
        // index 1 -> 0 and first match 10 -> 0 only happen once it fires.
        QTRY_VERIFY(!window->property("searchMatches").toList().isEmpty());
        QTRY_VERIFY(window->property("searchMatchIndex").toInt() == 0
                    && !window->property("searchMatches").toList().isEmpty()
                    && window->property("searchMatches").toList().first().toMap().value(QStringLiteral("start")).toInt() == 0);
        QCOMPARE(editor->property("cursorPosition").toInt(), caretAfterRemove);
        QCOMPARE(editor->property("selectionStart").toInt(), selectionStartAfterRemove);
        QCOMPARE(editor->property("selectionEnd").toInt(), selectionEndAfterRemove);
        QCOMPARE(window->property("searchMatches").toList().size(), 2);
        QCOMPARE(window->property("searchMatchIndex").toInt(), 0);
        QCOMPARE(matchBackground(0), current);
        QCOMPARE(matchBackground(1), other);

        // Nor does it stay behind when another match moves into its offset.
        editor->setProperty("text", QStringLiteral("foo\nab\nfoo"));
        // moveSearch settles a pending follow caret-preserving, then
        // advances from the followed match (production semantics).
        QMetaObject::invokeMethod(window, "moveSearch", Q_ARG(QVariant, 1));
        QCOMPARE(matchBackground(2), current);
        QMetaObject::invokeMethod(editor, "insert", Q_ARG(int, 0), Q_ARG(QString, QStringLiteral("abcdefg")));
        const int caretAfterInsert = editor->property("cursorPosition").toInt();
        const int selectionStartAfterInsert = editor->property("selectionStart").toInt();
        const int selectionEndAfterInsert = editor->property("selectionEnd").toInt();
        // Same real follow settle after the insert: first match moves to
        // the inserted prefix length only once searchFollowDelay fires.
        QTRY_VERIFY(!window->property("searchMatches").toList().isEmpty());
        QTRY_VERIFY(!window->property("searchMatches").toList().isEmpty()
                    && window->property("searchMatches").toList().first().toMap().value(QStringLiteral("start")).toInt() == 7
                    && window->property("searchMatchIndex").toInt() == 0);
        QCOMPARE(editor->property("cursorPosition").toInt(), caretAfterInsert);
        QCOMPARE(editor->property("selectionStart").toInt(), selectionStartAfterInsert);
        QCOMPARE(editor->property("selectionEnd").toInt(), selectionEndAfterInsert);
        QCOMPARE(window->property("searchMatches").toList().first().toMap().value(QStringLiteral("start")).toInt(), 7);
        QCOMPARE(matchBackground(2), other);

        // Matches are found where the highlighter finds them, even past a
        // character whose lowercase is longer.
        editor->setProperty("text", QString::fromUtf8("\xC4\xB0 ab"));
        searchField->setProperty("text", QStringLiteral("ab"));
        QMetaObject::invokeMethod(window, "flushSearch");
        QCOMPARE(editor->property("selectedText").toString(), QStringLiteral("ab"));
    }

    void replacesOneMatchAfterAnother() {
        const QString mainQmlPath = QFINDTESTDATA("../src/Main.qml");
        QVERIFY(!mainQmlPath.isEmpty());

        Backend backend;
        QQmlEngine engine;
        engine.rootContext()->setContextProperty(QStringLiteral("backend"), &backend);
        QQmlComponent component(&engine, QUrl::fromLocalFile(mainQmlPath));
        QVERIFY2(component.isReady(), qPrintable(component.errorString()));
        QScopedPointer<QObject> object(component.create());
        auto *window = qobject_cast<QQuickWindow *>(object.data());
        QVERIFY(window);
        window->show();
        QVERIFY(QTest::qWaitForWindowExposed(window));
        QObject *editor = window->findChild<QObject *>(QStringLiteral("sourceEditor"));
        QObject *searchField = window->findChild<QObject *>(QStringLiteral("searchField"));
        QObject *replaceField = window->findChild<QObject *>(QStringLiteral("replaceField"));
        QObject *replaceButton = window->findChild<QObject *>(QStringLiteral("replaceButton"));
        QObject *replaceAllButton = window->findChild<QObject *>(QStringLiteral("replaceAllButton"));
        QVERIFY(editor && searchField && replaceField && replaceButton && replaceAllButton);

        editor->setProperty("text", QStringLiteral("foo foo foo"));
        QTest::keyClick(window, Qt::Key_H, Qt::ControlModifier);
        searchField->setProperty("text", QStringLiteral("foo"));
        replaceField->setProperty("text", QStringLiteral("Foo"));

        // A replacement the query still matches is not found again.
        QMetaObject::invokeMethod(replaceButton, "clicked");
        QCOMPARE(editor->property("text").toString(), QStringLiteral("Foo foo foo"));
        QMetaObject::invokeMethod(replaceButton, "clicked");
        QCOMPARE(editor->property("text").toString(), QStringLiteral("Foo Foo foo"));
        QMetaObject::invokeMethod(replaceButton, "clicked");
        QCOMPARE(editor->property("text").toString(), QStringLiteral("Foo Foo Foo"));

        // Replace All is one edit, so one undo takes it back.
        editor->setProperty("text", QStringLiteral("a foo b foo c"));
        replaceField->setProperty("text", QStringLiteral("x"));
        QMetaObject::invokeMethod(replaceAllButton, "clicked");
        QCOMPARE(editor->property("text").toString(), QStringLiteral("a x b x c"));
        QMetaObject::invokeMethod(editor, "undo");
        QCOMPARE(editor->property("text").toString(), QStringLiteral("a foo b foo c"));

        // The text between the matches is written back as it was, its
        // non-breaking spaces too.
        editor->setProperty("text", QStringLiteral("foo a\u00a0b foo"));
        QMetaObject::invokeMethod(replaceAllButton, "clicked");
        QCOMPARE(backend.documentText(), QStringLiteral("x a\u00a0b x"));

        // Replace All normalizes CRLF in the replacement, handles multiple
        // blocks and diacritic-insensitive matches, and undoes in one step.
        editor->setProperty("text", QStringLiteral("Țară\nmiddle\ntara"));
        searchField->setProperty("text", QStringLiteral("tara"));
        replaceField->setProperty("text", QStringLiteral("line1\r\nline2"));
        QMetaObject::invokeMethod(replaceAllButton, "clicked");
        QCOMPARE(editor->property("text").toString(),
                 QStringLiteral("line1\nline2\nmiddle\nline1\nline2"));
        QMetaObject::invokeMethod(editor, "undo");
        QCOMPARE(editor->property("text").toString(), QStringLiteral("Țară\nmiddle\ntara"));

        // Advancing past a replacement uses its normalized length, so a match
        // immediately after a CRLF replacement is not skipped.
        editor->setProperty("text", QStringLiteral("foofoo"));
        searchField->setProperty("text", QStringLiteral("foo"));
        replaceField->setProperty("text", QStringLiteral("a\r\nb"));
        QMetaObject::invokeMethod(replaceButton, "clicked");
        QCOMPARE(editor->property("text").toString(), QStringLiteral("a\nbfoo"));
        QCOMPARE(window->property("searchMatchIndex").toInt(), 0);
        QCOMPARE(editor->property("selectedText").toString(), QStringLiteral("foo"));

        // Cross-form (NFD) navigation selects the whole original span,
        // single Replace replaces all of it, and the match list carries
        // {start, length} maps in original units.
        const QString nfdTara = QStringLiteral("t") + QChar(0x0326) + QStringLiteral("ara");
        editor->setProperty("text", nfdTara);
        searchField->setProperty("text", QStringLiteral("tara"));
        QMetaObject::invokeMethod(window, "flushSearch");
        QCOMPARE(editor->property("selectedText").toString(), nfdTara);
        const QVariantMap firstMatch = window->property("searchMatches").toList().first().toMap();
        QCOMPARE(firstMatch.value(QStringLiteral("start")).toInt(), 0);
        QCOMPARE(firstMatch.value(QStringLiteral("length")).toInt(), 5);

        // Mixed NFC + NFD occurrences carry per-match original spans.
        editor->setProperty("text", QStringLiteral("țara ") + nfdTara);
        searchField->setProperty("text", QStringLiteral("țara"));
        QMetaObject::invokeMethod(window, "flushSearch");
        QCOMPARE(window->property("searchMatches").toList().size(), 2);
        QCOMPARE(window->property("searchMatches").toList().at(0).toMap().value(QStringLiteral("start")).toInt(), 0);
        QCOMPARE(window->property("searchMatches").toList().at(0).toMap().value(QStringLiteral("length")).toInt(), 4);
        QCOMPARE(window->property("searchMatches").toList().at(1).toMap().value(QStringLiteral("start")).toInt(), 5);
        QCOMPARE(window->property("searchMatches").toList().at(1).toMap().value(QStringLiteral("length")).toInt(), 5);

        // Reverse navigation: an NFD query on NFC text selects only the
        // 4-unit match, leaving the following character unselected.
        editor->setProperty("text", QStringLiteral("țara!"));
        searchField->setProperty("text", nfdTara);
        QMetaObject::invokeMethod(window, "flushSearch");
        QCOMPARE(editor->property("selectedText").toString(), QStringLiteral("țara"));

        editor->setProperty("text", nfdTara + QStringLiteral(" ") + nfdTara);
        searchField->setProperty("text", QStringLiteral("tara"));
        replaceField->setProperty("text", QStringLiteral("x"));
        QMetaObject::invokeMethod(replaceButton, "clicked");
        QCOMPARE(editor->property("text").toString(), QStringLiteral("x ") + nfdTara);
        QMetaObject::invokeMethod(replaceButton, "clicked");
        QCOMPARE(editor->property("text").toString(), QStringLiteral("x x"));

        // Reverse pairing: an NFD query against NFC text must not eat the
        // character after the match.
        editor->setProperty("text", QStringLiteral("țara!"));
        searchField->setProperty("text", nfdTara);
        replaceField->setProperty("text", QStringLiteral("x"));
        QMetaObject::invokeMethod(replaceButton, "clicked");
        QCOMPARE(editor->property("text").toString(), QStringLiteral("x!"));

        // Replace All across blocks uses document-absolute spans.
        editor->setProperty("text", QStringLiteral("xx\n") + nfdTara + QStringLiteral(" yy\ntara"));
        searchField->setProperty("text", QStringLiteral("tara"));
        replaceField->setProperty("text", QStringLiteral("x"));
        QMetaObject::invokeMethod(replaceAllButton, "clicked");
        QCOMPARE(editor->property("text").toString(), QStringLiteral("xx\nx yy\nx"));

        // Single-line cross-form replace-all, undone in one step.
        editor->setProperty("text", nfdTara + QStringLiteral(" ") + nfdTara);
        searchField->setProperty("text", QStringLiteral("tara"));
        replaceField->setProperty("text", QStringLiteral("x"));
        QMetaObject::invokeMethod(replaceAllButton, "clicked");
        QCOMPARE(editor->property("text").toString(), QStringLiteral("x x"));
        QMetaObject::invokeMethod(editor, "undo");
        QCOMPARE(editor->property("text").toString(), nfdTara + QStringLiteral(" ") + nfdTara);
    }

    void refreshesSearchMatchesWhenOpeningAFile() {
        QTemporaryDir directory;
        QVERIFY(directory.isValid());
        const QString firstPath = directory.filePath(QStringLiteral("first.md"));
        const QString secondPath = directory.filePath(QStringLiteral("second.md"));
        const QString emptyMatchPath = directory.filePath(QStringLiteral("none.md"));
        writeFile(firstPath, "foo bar foo");
        writeFile(secondPath, "012345 foo end");
        writeFile(emptyMatchPath, "nothing matches here");

        const QString mainQmlPath = QFINDTESTDATA("../src/Main.qml");
        QVERIFY(!mainQmlPath.isEmpty());

        Backend backend;
        QQmlEngine engine;
        engine.rootContext()->setContextProperty(QStringLiteral("backend"), &backend);
        QQmlComponent component(&engine, QUrl::fromLocalFile(mainQmlPath));
        QVERIFY2(component.isReady(), qPrintable(component.errorString()));
        QScopedPointer<QObject> object(component.create());
        auto *window = qobject_cast<QQuickWindow *>(object.data());
        QVERIFY(window);
        window->show();
        QVERIFY(QTest::qWaitForWindowExposed(window));
        QObject *editor = window->findChild<QObject *>(QStringLiteral("sourceEditor"));
        QObject *searchField = window->findChild<QObject *>(QStringLiteral("searchField"));
        QObject *replaceField = window->findChild<QObject *>(QStringLiteral("replaceField"));
        QObject *replaceAllButton = window->findChild<QObject *>(QStringLiteral("replaceAllButton"));
        QVERIFY(editor && searchField && replaceField && replaceAllButton);

        backend.open(QUrl::fromLocalFile(firstPath));
        QTest::keyClick(window, Qt::Key_H, Qt::ControlModifier);
        searchField->setProperty("text", QStringLiteral("foo"));
        QMetaObject::invokeMethod(window, "flushSearch");
        QCOMPARE(window->property("searchMatches").toList(),
                 QVariantList({QVariant(QVariantMap{{QStringLiteral("start"), 0}, {QStringLiteral("length"), 3}}),
                               QVariant(QVariantMap{{QStringLiteral("start"), 8}, {QStringLiteral("length"), 3}})}));

        // Opening another file while Find & Replace is open must refresh the
        // match offsets instead of acting on the previous file's positions.
        backend.open(QUrl::fromLocalFile(secondPath));
        QCOMPARE(window->property("searchMatches").toList(),
                 QVariantList({QVariant(QVariantMap{{QStringLiteral("start"), 7}, {QStringLiteral("length"), 3}})}));
        QCOMPARE(window->property("searchMatchIndex").toInt(), 0);
        replaceField->setProperty("text", QStringLiteral("baz"));
        QMetaObject::invokeMethod(replaceAllButton, "clicked");
        QCOMPARE(editor->property("text").toString(), QStringLiteral("012345 baz end"));

        // A file with no matches clears the stale match list and index.
        backend.open(QUrl::fromLocalFile(emptyMatchPath));
        QVERIFY(window->property("searchMatches").toList().isEmpty());
        QCOMPARE(window->property("searchMatchIndex").toInt(), -1);

        // Opening a file whose match happens to sit at the previous file's
        // current-match offset does not leave that block painted as current.
        const QString offsetA = directory.filePath(QStringLiteral("offset-a.md"));
        const QString offsetB = directory.filePath(QStringLiteral("offset-b.md"));
        writeFile(offsetA, "0123456789\nfoo");
        writeFile(offsetB, "foo\n012345\nfoo\nbar");
        backend.open(QUrl::fromLocalFile(offsetA));
        QCOMPARE(window->property("searchMatches").toList(),
                 QVariantList({QVariant(QVariantMap{{QStringLiteral("start"), 11}, {QStringLiteral("length"), 3}})}));
        backend.open(QUrl::fromLocalFile(offsetB));
        QCOMPARE(window->property("searchMatches").toList(),
                 QVariantList({QVariant(QVariantMap{{QStringLiteral("start"), 0}, {QStringLiteral("length"), 3}}),
                               QVariant(QVariantMap{{QStringLiteral("start"), 11}, {QStringLiteral("length"), 3}})}));
        QCOMPARE(window->property("searchMatchIndex").toInt(), 0);
        auto *quickDocument = qobject_cast<QQuickTextDocument *>(
            editor->property("textDocument").value<QObject *>());
        QVERIFY(quickDocument);
        QTextDocument *document = quickDocument->textDocument();
        const auto matchBackground = [document](int blockNumber) {
            const QTextBlock block = document->findBlockByNumber(blockNumber);
            for (const QTextLayout::FormatRange &range : block.layout()->formats()) {
                if (range.start == 0 && range.format.hasProperty(QTextFormat::BackgroundBrush))
                    return range.format.background().color();
            }
            return QColor();
        };
        QVERIFY(matchBackground(0).isValid());
        QVERIFY(matchBackground(2).isValid());
        QVERIFY(matchBackground(0) != matchBackground(2));
    }

    void preservesFormattingUnderSearchHighlight() {
        const auto formatsWithSearch = [](const QString &text, const QString &query) {
            QTextDocument document;
            document.setPlainText(text);
            MarkdownHighlighter highlighter(&document);
            highlighter.setTheme(true, "#101010", "#eeeeee", "#5584aa", "#23372b");
            highlighter.setSearch(query, 0);
            QList<QTextCharFormat> formats(text.length());
            for (const auto &range : document.firstBlock().layout()->formats()) {
                for (int i = range.start; i < range.start + range.length; ++i)
                    formats[i] = range.format;
            }
            return formats;
        };

        // Starting a match on a hidden marker must not make the matched word
        // inherit the 1pt hidden-marker format.
        const auto boldFormats = formatsWithSearch(QStringLiteral("**bold**"), QStringLiteral("**bold**"));
        QCOMPARE(boldFormats.at(0).fontPointSize(), 1.0);
        QCOMPARE(boldFormats.at(2).fontWeight(), int(QFont::Bold));
        QVERIFY(boldFormats.at(2).fontPointSize() != 1.0);
        QVERIFY(boldFormats.at(2).hasProperty(QTextFormat::BackgroundBrush));

        // Crossing a heading marker boundary keeps the heading bold.
        const auto headingFormats = formatsWithSearch(QStringLiteral("# Heading"), QStringLiteral("# He"));
        QVERIFY(headingFormats.at(0).fontWeight() != QFont::Bold);
        QCOMPARE(headingFormats.at(2).fontWeight(), int(QFont::Bold));
        QVERIFY(headingFormats.at(2).hasProperty(QTextFormat::BackgroundBrush));

        // Crossing from plain text into italic keeps the italic style and
        // leaves the hidden marker hidden.
        const auto mixedFormats = formatsWithSearch(QStringLiteral("a *it*"), QStringLiteral("a *it"));
        QCOMPARE(mixedFormats.at(2).fontPointSize(), 1.0);
        QVERIFY(mixedFormats.at(3).fontItalic());
        QVERIFY(mixedFormats.at(3).hasProperty(QTextFormat::BackgroundBrush));

        // Cross-form spans paint exactly the original units: the full
        // 5-unit NFD match paints (mark included) and stops before "!",
        // and the 4-unit NFC match against an NFD query does not
        // overpaint the following character.
        const QString nfdTara = QStringLiteral("t") + QChar(0x0326) + QStringLiteral("ara");
        const auto nfdFormats = formatsWithSearch(nfdTara + QStringLiteral("!"), QStringLiteral("tara"));
        QCOMPARE(nfdFormats.size(), 6);
        for (int i = 0; i < 5; ++i)
            QVERIFY2(nfdFormats.at(i).hasProperty(QTextFormat::BackgroundBrush),
                     qPrintable(QStringLiteral("NFD unit %1 unpainted").arg(i)));
        QVERIFY(!nfdFormats.at(5).hasProperty(QTextFormat::BackgroundBrush));

        const auto nfcFormats = formatsWithSearch(QStringLiteral("țara!"), nfdTara);
        QCOMPARE(nfcFormats.size(), 5);
        for (int i = 0; i < 4; ++i)
            QVERIFY2(nfcFormats.at(i).hasProperty(QTextFormat::BackgroundBrush),
                     qPrintable(QStringLiteral("NFC unit %1 unpainted").arg(i)));
        QVERIFY(!nfcFormats.at(4).hasProperty(QTextFormat::BackgroundBrush));
    }

    void handlesDetachedDocumentInHighlighter() {
        QTextDocument document;
        MarkdownHighlighter highlighter(&document);
        highlighter.setDocument(nullptr);
        highlighter.setCaret(5);
        highlighter.setSearch(QStringLiteral("test"), 0);
    }

    void countsWordsAfterEditsWithoutBlocking() {
        const QString mainQmlPath = QFINDTESTDATA("../src/Main.qml");
        QVERIFY(!mainQmlPath.isEmpty());

        Backend backend;
        QQmlEngine engine;
        engine.rootContext()->setContextProperty(QStringLiteral("backend"), &backend);
        QQmlComponent component(&engine, QUrl::fromLocalFile(mainQmlPath));
        QVERIFY2(component.isReady(), qPrintable(component.errorString()));
        QScopedPointer<QObject> object(component.create());
        auto *window = qobject_cast<QQuickWindow *>(object.data());
        QVERIFY(window);
        window->show();
        QVERIFY(QTest::qWaitForWindowExposed(window));
        QObject *editor = window->findChild<QObject *>(QStringLiteral("sourceEditor"));
        QVERIFY(editor);

        editor->setProperty("text", QStringLiteral("one two"));
        QTRY_COMPARE(backend.wordCount(), 2);

        // Hold the thread pool's only thread so a count stays in flight until
        // the gate opens, whatever the timing.
        QThreadPool *pool = QThreadPool::globalInstance();
        const int maxThreads = pool->maxThreadCount();
        pool->setMaxThreadCount(1);
        QSemaphore gate;
        QSemaphore held;
        auto hold = [&] {
            pool->start([&] {
                held.release();
                gate.acquire();
            });
            held.acquire();
        };
        const auto restore = qScopeGuard([&] {
            gate.release(2);
            pool->waitForDone();
            pool->setMaxThreadCount(maxThreads);
        });
        auto &counting = backend.m_wordCountWatcher;
        QSignalSpy counted(&counting, &QFutureWatcher<int>::finished);

        // An edit made while a count runs gets one more count after it.
        hold();
        QMetaObject::invokeMethod(editor, "insert", Q_ARG(int, 7), Q_ARG(QString, QStringLiteral(" three")));
        QTRY_VERIFY(counting.isRunning());
        QMetaObject::invokeMethod(editor, "insert", Q_ARG(int, 13), Q_ARG(QString, QStringLiteral(" four")));
        QTRY_VERIFY(!backend.m_wordCountTimer.isActive());
        QCOMPARE(backend.wordCount(), 2);
        gate.release();
        QTRY_COMPARE(counted.count(), 2);
        QCOMPARE(backend.wordCount(), 4);

        // A file loaded while a count runs keeps its own count, and the
        // outdated one is dropped when it finishes.
        hold();
        QMetaObject::invokeMethod(editor, "insert", Q_ARG(int, 18), Q_ARG(QString, QStringLiteral(" five")));
        QTRY_VERIFY(counting.isRunning());
        backend.loadDocumentText(QStringLiteral("alpha"));
        QCOMPARE(backend.wordCount(), 1);
        gate.release();
        QTRY_COMPARE(counted.count(), 3);
        QCOMPARE(backend.wordCount(), 1);
        QVERIFY(!counting.isRunning());
        QVERIFY(!backend.m_wordCountTimer.isActive());
    }

    void searchWaitsForTypingToPause() {
        const QString mainQmlPath = QFINDTESTDATA("../src/Main.qml");
        QVERIFY(!mainQmlPath.isEmpty());

        Backend backend;
        QQmlEngine engine;
        engine.rootContext()->setContextProperty(QStringLiteral("backend"), &backend);
        QQmlComponent component(&engine, QUrl::fromLocalFile(mainQmlPath));
        QVERIFY2(component.isReady(), qPrintable(component.errorString()));
        QScopedPointer<QObject> object(component.create());
        auto *window = qobject_cast<QQuickWindow *>(object.data());
        QVERIFY(window);
        window->show();
        QVERIFY(QTest::qWaitForWindowExposed(window));
        QObject *editor = window->findChild<QObject *>(QStringLiteral("sourceEditor"));
        QObject *searchField = window->findChild<QObject *>(QStringLiteral("searchField"));
        QObject *replaceField = window->findChild<QObject *>(QStringLiteral("replaceField"));
        QObject *replaceAllButton = window->findChild<QObject *>(QStringLiteral("replaceAllButton"));
        QVERIFY(editor && searchField && replaceField && replaceAllButton);

        // Typing does not search until it pauses.
        editor->setProperty("text", QStringLiteral("foo bar foo"));
        QTest::keyClick(window, Qt::Key_H, Qt::ControlModifier);
        searchField->setProperty("text", QStringLiteral("f"));
        searchField->setProperty("text", QStringLiteral("fo"));
        QCOMPARE(window->property("searchMatches").toList().size(), 0);
        QTRY_COMPARE(window->property("searchMatches").toList().size(), 2);
        QCOMPARE(editor->property("selectedText").toString(), QStringLiteral("fo"));

        // Return before the pause lands on the new query's first match.
        searchField->setProperty("text", QStringLiteral("bar"));
        QMetaObject::invokeMethod(window, "moveSearch", Q_ARG(QVariant, 1));
        QCOMPARE(window->property("searchMatchIndex").toInt(), 0);
        QCOMPARE(editor->property("selectedText").toString(), QStringLiteral("bar"));

        // Replace All before the pause replaces the new query's matches.
        searchField->setProperty("text", QStringLiteral("foo"));
        replaceField->setProperty("text", QStringLiteral("x"));
        QMetaObject::invokeMethod(replaceAllButton, "clicked");
        QCOMPARE(editor->property("text").toString(), QStringLiteral("x bar x"));

        // Closing the bar drops a search still waiting for the pause.
        searchField->setProperty("text", QStringLiteral("bar"));
        QMetaObject::invokeMethod(window, "closeSearch");
        QTest::qWait(300);
        QCOMPARE(editor->property("selectedText").toString(), QString());
    }

    void reopeningTheFindBarSearchesForWhatItHolds() {
        const QString mainQmlPath = QFINDTESTDATA("../src/Main.qml");
        QVERIFY(!mainQmlPath.isEmpty());

        Backend backend;
        QQmlEngine engine;
        engine.rootContext()->setContextProperty(QStringLiteral("backend"), &backend);
        QQmlComponent component(&engine, QUrl::fromLocalFile(mainQmlPath));
        QVERIFY2(component.isReady(), qPrintable(component.errorString()));
        QScopedPointer<QObject> object(component.create());
        auto *window = qobject_cast<QQuickWindow *>(object.data());
        QVERIFY(window);
        window->show();
        QVERIFY(QTest::qWaitForWindowExposed(window));
        QObject *editor = window->findChild<QObject *>(QStringLiteral("sourceEditor"));
        QObject *searchField = window->findChild<QObject *>(QStringLiteral("searchField"));
        QObject *replaceField = window->findChild<QObject *>(QStringLiteral("replaceField"));
        QObject *replaceAllButton = window->findChild<QObject *>(QStringLiteral("replaceAllButton"));
        QVERIFY(editor && searchField && replaceField && replaceAllButton);

        editor->setProperty("text", QStringLiteral("foo bar foo"));
        QTest::keyClick(window, Qt::Key_H, Qt::ControlModifier);
        searchField->setProperty("text", QStringLiteral("foo"));
        QTRY_COMPARE(window->property("searchMatches").toList().size(), 2);

        // A query changed just before closing the bar is searched on reopening,
        // so Replace All does not cut at the old query's matches.
        searchField->setProperty("text", QStringLiteral("o"));
        QMetaObject::invokeMethod(window, "closeSearch");
        QTest::keyClick(window, Qt::Key_H, Qt::ControlModifier);
        replaceField->setProperty("text", QStringLiteral("x"));
        QMetaObject::invokeMethod(replaceAllButton, "clicked");
        QCOMPARE(editor->property("text").toString(), QStringLiteral("fxx bar fxx"));

        // Edits made while the bar was closed are searched on reopening too.
        QMetaObject::invokeMethod(window, "closeSearch");
        editor->setProperty("text", QStringLiteral("a bar"));
        QTest::keyClick(window, Qt::Key_F, Qt::ControlModifier);
        searchField->setProperty("text", QStringLiteral("bar"));
        QTRY_COMPARE(window->property("searchMatches").toList().size(), 1);
        QMetaObject::invokeMethod(window, "closeSearch");
        editor->setProperty("text", QStringLiteral("bar bar bar"));
        QTest::keyClick(window, Qt::Key_F, Qt::ControlModifier);
        QCOMPARE(window->property("searchMatches").toList().size(), 3);
    }

    void reachesAndLeavesTheReplaceFieldFromTheKeyboard() {
        const QString mainQmlPath = QFINDTESTDATA("../src/Main.qml");
        QVERIFY(!mainQmlPath.isEmpty());

        Backend backend;
        QQmlEngine engine;
        engine.rootContext()->setContextProperty(QStringLiteral("backend"), &backend);
        QQmlComponent component(&engine, QUrl::fromLocalFile(mainQmlPath));
        QVERIFY2(component.isReady(), qPrintable(component.errorString()));
        QScopedPointer<QObject> object(component.create());
        auto *window = qobject_cast<QQuickWindow *>(object.data());
        QVERIFY(window);
        window->show();
        QVERIFY(QTest::qWaitForWindowExposed(window));
        QObject *editor = window->findChild<QObject *>(QStringLiteral("sourceEditor"));
        QObject *replaceField = window->findChild<QObject *>(QStringLiteral("replaceField"));
        QVERIFY(editor && replaceField);

        QTest::keyClick(window, Qt::Key_H, Qt::ControlModifier);
        QTest::keyClick(window, Qt::Key_Tab);
        QTRY_VERIFY(replaceField->property("activeFocus").toBool());
        QTest::keyClick(window, Qt::Key_Escape);
        QVERIFY(!window->property("searchOpen").toBool());

        // Escape closes the bar from the Replace field itself too.
        QTest::keyClick(window, Qt::Key_H, Qt::ControlModifier);
        QMetaObject::invokeMethod(replaceField, "forceActiveFocus");
        QTest::keyClick(window, Qt::Key_Escape);
        QVERIFY(!window->property("searchOpen").toBool());

        // A link inserted from the find bar puts the writer back in the text.
        QTest::keyClick(window, Qt::Key_F, Qt::ControlModifier);
        QTest::keyClick(window, Qt::Key_K, Qt::ControlModifier);
        QVERIFY(editor->property("activeFocus").toBool());
    }

    void keepsShortcutsBehindDialogs() {
        const QString mainQmlPath = QFINDTESTDATA("../src/Main.qml");
        QVERIFY(!mainQmlPath.isEmpty());

        Backend backend;
        QQmlEngine engine;
        engine.rootContext()->setContextProperty(QStringLiteral("backend"), &backend);
        QQmlComponent component(&engine, QUrl::fromLocalFile(mainQmlPath));
        QVERIFY2(component.isReady(), qPrintable(component.errorString()));
        QScopedPointer<QObject> object(component.create());
        auto *window = qobject_cast<QQuickWindow *>(object.data());
        QVERIFY(window);
        window->show();
        QVERIFY(QTest::qWaitForWindowExposed(window));
        QObject *dialog = window->findChild<QObject *>(QStringLiteral("unsavedChangesDialog"));
        QVERIFY(dialog);

        QMetaObject::invokeMethod(dialog, "open");
        QTRY_VERIFY(dialog->property("opened").toBool());
        QTest::keyClick(window, Qt::Key_F, Qt::ControlModifier);
        QVERIFY(!window->property("searchOpen").toBool());
        QMetaObject::invokeMethod(dialog, "close");
    }

    void togglesTheFontPickerFromItsButton() {
        const QString mainQmlPath = QFINDTESTDATA("../src/Main.qml");
        QVERIFY(!mainQmlPath.isEmpty());

        Backend backend;
        QQmlEngine engine;
        engine.rootContext()->setContextProperty(QStringLiteral("backend"), &backend);
        QQmlComponent component(&engine, QUrl::fromLocalFile(mainQmlPath));
        QVERIFY2(component.isReady(), qPrintable(component.errorString()));
        QScopedPointer<QObject> object(component.create());
        auto *window = qobject_cast<QQuickWindow *>(object.data());
        QVERIFY(window);
        window->show();
        QVERIFY(QTest::qWaitForWindowExposed(window));
        auto *button = window->findChild<QQuickItem *>(QStringLiteral("fontButton"));
        QObject *picker = window->findChild<QObject *>(QStringLiteral("fontPicker"));
        QVERIFY(button && picker);

        const QPoint center = button->mapToScene(
            QPointF(button->width() / 2, button->height() / 2)).toPoint();
        QTest::mouseClick(window, Qt::LeftButton, Qt::NoModifier, center);
        QTRY_VERIFY(picker->property("opened").toBool());
        QTest::mouseClick(window, Qt::LeftButton, Qt::NoModifier, center);
        QTRY_VERIFY(!picker->property("visible").toBool());
    }

    void breaksLinesAfterInlineBackticks() {
        const QString mainQmlPath = QFINDTESTDATA("../src/Main.qml");
        QVERIFY(!mainQmlPath.isEmpty());

        Backend backend;
        QQmlEngine engine;
        engine.rootContext()->setContextProperty(QStringLiteral("backend"), &backend);
        QQmlComponent component(&engine, QUrl::fromLocalFile(mainQmlPath));
        QVERIFY2(component.isReady(), qPrintable(component.errorString()));
        QScopedPointer<QObject> object(component.create());
        auto *window = qobject_cast<QQuickWindow *>(object.data());
        QVERIFY(window);
        window->show();
        QVERIFY(QTest::qWaitForWindowExposed(window));
        QObject *editor = window->findChild<QObject *>(QStringLiteral("sourceEditor"));
        QVERIFY(editor);

        // Backticks that open no fence leave the paragraphs below as prose.
        const QString text = QStringLiteral("```x``` inline\n\npara");
        editor->setProperty("text", text);
        QMetaObject::invokeMethod(editor, "forceActiveFocus");
        editor->setProperty("cursorPosition", text.length());
        QTest::keyClick(window, Qt::Key_Return);
        QCOMPARE(editor->property("text").toString(), text + QStringLiteral("\n\n"));

        // Before a closing fence the caret is still in the code; before an
        // opening one it is not yet.
        editor->setProperty("text", QStringLiteral("```\ncode\n```"));
        editor->setProperty("cursorPosition", 9);
        QTest::keyClick(window, Qt::Key_Return);
        QCOMPARE(editor->property("text").toString(), QStringLiteral("```\ncode\n\n```"));
        editor->setProperty("text", QStringLiteral("para\n```\ncode\n```"));
        editor->setProperty("cursorPosition", 5);
        QTest::keyClick(window, Qt::Key_Return);
        QCOMPARE(editor->property("text").toString(),
                 QStringLiteral("para\n\n\n```\ncode\n```"));

        // Tilde fences hold code the same way.
        editor->setProperty("text", QStringLiteral("~~~\ncode"));
        editor->setProperty("cursorPosition", 8);
        QTest::keyClick(window, Qt::Key_Return);
        QCOMPARE(editor->property("text").toString(), QStringLiteral("~~~\ncode\n"));
    }

    void togglesEmphasisAtTheCaret() {
        const QString mainQmlPath = QFINDTESTDATA("../src/Main.qml");
        QVERIFY(!mainQmlPath.isEmpty());

        Backend backend;
        QQmlEngine engine;
        engine.rootContext()->setContextProperty(QStringLiteral("backend"), &backend);
        QQmlComponent component(&engine, QUrl::fromLocalFile(mainQmlPath));
        QVERIFY2(component.isReady(), qPrintable(component.errorString()));
        QScopedPointer<QObject> object(component.create());
        auto *window = qobject_cast<QQuickWindow *>(object.data());
        QVERIFY(window);
        window->show();
        QVERIFY(QTest::qWaitForWindowExposed(window));
        QObject *editor = window->findChild<QObject *>(QStringLiteral("sourceEditor"));
        QVERIFY(editor);
        QMetaObject::invokeMethod(editor, "forceActiveFocus");

        const auto type = [window](const QString &keys) {
            for (const QChar key : keys)
                QTest::keyClick(window, key.toLatin1());
        };
        const auto bold = [window] { QTest::keyClick(window, Qt::Key_B, Qt::ControlModifier); };
        const auto text = [editor] { return editor->property("text").toString(); };

        // Ctrl+B, type, Ctrl+B ends the bold instead of stacking markers.
        editor->setProperty("text", QStringLiteral("a "));
        editor->setProperty("cursorPosition", 2);
        bold();
        type(QStringLiteral("hi"));
        bold();
        type(QStringLiteral(" more"));
        QCOMPARE(text(), QStringLiteral("a **hi** more"));

        // Just past the closing marker, Ctrl+B steps back into the bold.
        editor->setProperty("text", QStringLiteral("a **hi**"));
        editor->setProperty("cursorPosition", 8);
        bold();
        type(QStringLiteral("!"));
        QCOMPARE(text(), QStringLiteral("a **hi!**"));

        // Inside the bold, Ctrl+B takes it off and keeps the caret in place.
        editor->setProperty("text", QStringLiteral("a **hello** b"));
        editor->setProperty("cursorPosition", 6);
        bold();
        QCOMPARE(text(), QStringLiteral("a hello b"));
        QCOMPARE(editor->property("cursorPosition").toInt(), 4);

        // At the end of bold italic text, Ctrl+B steps out rather than unbolding.
        editor->setProperty("text", QStringLiteral("***hello***"));
        editor->setProperty("cursorPosition", 8);
        bold();
        QCOMPARE(text(), QStringLiteral("***hello***"));
        QCOMPARE(editor->property("cursorPosition").toInt(), 11);

        // Through several layers of nesting too.
        editor->setProperty("text", QStringLiteral("**~~*hello*~~**"));
        editor->setProperty("cursorPosition", 10);
        bold();
        QCOMPARE(text(), QStringLiteral("**~~*hello*~~**"));
        QCOMPARE(editor->property("cursorPosition").toInt(), 15);

        // A literal underscore at the end is text, not a closing marker.
        editor->setProperty("text", QStringLiteral("**value_**"));
        editor->setProperty("cursorPosition", 7);
        bold();
        QCOMPARE(text(), QStringLiteral("value_"));

        // Italic works the same way.
        editor->setProperty("text", QStringLiteral("a "));
        editor->setProperty("cursorPosition", 2);
        QTest::keyClick(window, Qt::Key_I, Qt::ControlModifier);
        type(QStringLiteral("hi"));
        QTest::keyClick(window, Qt::Key_I, Qt::ControlModifier);
        type(QStringLiteral(" x"));
        QCOMPARE(text(), QStringLiteral("a *hi* x"));
    }

    void togglesEmphasisMarkers() {
        const QString mainQmlPath = QFINDTESTDATA("../src/Main.qml");
        QVERIFY(!mainQmlPath.isEmpty());

        Backend backend;
        QQmlEngine engine;
        engine.rootContext()->setContextProperty(QStringLiteral("backend"), &backend);
        QQmlComponent component(&engine, QUrl::fromLocalFile(mainQmlPath));
        QVERIFY2(component.isReady(), qPrintable(component.errorString()));
        QScopedPointer<QObject> window(component.create());
        QVERIFY2(window, qPrintable(component.errorString()));
        QObject *editor = window->findChild<QObject *>(QStringLiteral("sourceEditor"));
        QVERIFY(editor);

        // Sets the text, selects [from, to), toggles, and returns the text.
        const auto toggle = [editor](const QString &text, int from, int to,
                                     const QString &marker) {
            editor->setProperty("text", text);
            QMetaObject::invokeMethod(editor, "select", Q_ARG(int, from), Q_ARG(int, to));
            QMetaObject::invokeMethod(editor, "wrapSelection", Q_ARG(QVariant, marker));
            return editor->property("text").toString();
        };
        const QString bold = QStringLiteral("**");
        const QString italic = QStringLiteral("*");

        QCOMPARE(toggle(QStringLiteral("a word b"), 2, 6, bold), QStringLiteral("a **word** b"));
        // Off again, whether the markers sit outside the selection or in it.
        QCOMPARE(toggle(QStringLiteral("a **word** b"), 4, 8, bold), QStringLiteral("a word b"));
        QCOMPARE(toggle(QStringLiteral("a **word** b"), 2, 10, bold), QStringLiteral("a word b"));
        QCOMPARE(toggle(QStringLiteral("a ~~word~~ b"), 4, 8, QStringLiteral("~~")),
                 QStringLiteral("a word b"));
        // An empty pair goes away too.
        QCOMPARE(toggle(QStringLiteral("Hello****."), 7, 7, bold), QStringLiteral("Hello."));

        // The "*" of bold is not italic, and "***" holds both.
        QCOMPARE(toggle(QStringLiteral("**word**"), 2, 6, italic), QStringLiteral("***word***"));
        QCOMPARE(toggle(QStringLiteral("***word***"), 3, 7, italic), QStringLiteral("**word**"));
        QCOMPARE(toggle(QStringLiteral("***word***"), 3, 7, bold), QStringLiteral("*word*"));
        // Selecting part of bold's markers adds italic rather than removing bold.
        QCOMPARE(toggle(QStringLiteral("**word**"), 1, 7, italic), QStringLiteral("***word***"));

        // Separate spans are wrapped, not broken apart.
        QCOMPARE(toggle(QStringLiteral("**a** and **b**"), 0, 15, bold),
                 QStringLiteral("****a** and **b****"));
        // Other emphasis nested inside does not stop italic from coming off.
        QCOMPARE(toggle(QStringLiteral("*a **b** c*"), 1, 10, italic),
                 QStringLiteral("a **b** c"));
    }

    void findsInlineMarkdownRanges() {
        const auto markup = MarkdownHighlighter::inlineMarkup(
            QStringLiteral("**bold** and *italic* and [site](https://example.com)"));
        QCOMPARE(markup.size(), 3);
        QCOMPARE(markup.at(0).content.start, 2);
        QCOMPARE(markup.at(0).content.length, 4);
        QCOMPARE(markup.at(2).content.length, 4);
        QCOMPARE(markup.at(2).markers[0].length, 1);
    }

    void findsLinkUrlAtPosition() {
        const QString text = QStringLiteral("Read [site](https://example.com/docs) now");
        const int linkStart = text.indexOf(QStringLiteral("site"));

        QCOMPARE(MarkdownHighlighter::linkUrlAt(text, linkStart),
                 QStringLiteral("https://example.com/docs"));
        QCOMPARE(MarkdownHighlighter::linkUrlAt(text, linkStart + 3),
                 QStringLiteral("https://example.com/docs"));
        QVERIFY(MarkdownHighlighter::linkUrlAt(text, linkStart - 1).isEmpty());
        QVERIFY(MarkdownHighlighter::linkUrlAt(text, text.indexOf(QStringLiteral("https"))).isEmpty());

        // Escaped punctuation, as the editor writes for parentheses, reads as itself.
        const QString escaped = QStringLiteral(R"([wiki](https://example.com/a\(b\)))");
        QCOMPARE(MarkdownHighlighter::linkUrlAt(escaped, 1),
                 QStringLiteral("https://example.com/a(b)"));
    }

    void showsLinkUrlOnlyOverTheLinkText() {
        // Probing a character past the end of the text warns from QTextCursor.
        QTest::failOnWarning(QRegularExpression(QStringLiteral("out of range")));
        const QString mainQmlPath = QFINDTESTDATA("../src/Main.qml");
        QVERIFY(!mainQmlPath.isEmpty());

        Backend backend;
        QQmlEngine engine;
        engine.rootContext()->setContextProperty(QStringLiteral("backend"), &backend);
        QQmlComponent component(&engine, QUrl::fromLocalFile(mainQmlPath));
        QVERIFY2(component.isReady(), qPrintable(component.errorString()));
        QScopedPointer<QObject> object(component.create());
        auto *window = qobject_cast<QQuickWindow *>(object.data());
        QVERIFY(window);
        window->show();
        QVERIFY(QTest::qWaitForWindowExposed(window));

        QObject *editor = window->findChild<QObject *>(QStringLiteral("sourceEditor"));
        QVERIFY(editor);
        editor->setProperty("text", QStringLiteral("see [label](https://example.com)\nplain"));

        const auto urlUnder = [editor](qreal x, qreal y) {
            QVariant url;
            QMetaObject::invokeMethod(editor, "linkUrlUnder", Q_RETURN_ARG(QVariant, url),
                                      Q_ARG(QVariant, x), Q_ARG(QVariant, y));
            return url.toString();
        };
        const auto boxAt = [editor](int position) {
            QRectF box;
            QMetaObject::invokeMethod(editor, "positionToRectangle", Q_RETURN_ARG(QRectF, box),
                                      Q_ARG(int, position));
            return box;
        };

        // Over the label (the hidden "[" is index 4), in the right half of a
        // character too.
        const QRectF first = boxAt(5);
        const QRectF second = boxAt(6);
        const qreal middleY = first.y() + first.height() / 2;
        QCOMPARE(urlUnder(first.x() + 1, middleY), QStringLiteral("https://example.com"));
        QCOMPARE(urlUnder(second.x() - 1, middleY), QStringLiteral("https://example.com"));
        // Over the plain word before it.
        QCOMPARE(urlUnder(boxAt(0).x() + 1, middleY), QString());
        // Past the end of the line the link ends.
        QCOMPARE(urlUnder(editor->property("width").toReal() - 2, middleY), QString());
        // The right half of the label's last character still counts, though
        // the nearest caret position is past the label.
        QCOMPARE(urlUnder(boxAt(10).x() - 1, middleY), QStringLiteral("https://example.com"));

        // Below a last line that is a link, positionAt() snaps up onto it.
        editor->setProperty("text", QStringLiteral("[label](https://example.com)"));
        const QRectF only = boxAt(1);
        QCOMPARE(urlUnder(only.x() + 1, only.y() + only.height() / 2),
                 QStringLiteral("https://example.com"));
        QCOMPARE(urlUnder(only.x() + 1, only.y() + only.height() * 3), QString());

        // A wide character counts across its whole width.
        editor->setProperty("text", QStringLiteral("[\u5bbd](https://example.com)"));
        const QRectF wide = boxAt(1);
        const qreal wideRight = boxAt(2).x();
        QVERIFY(wideRight - wide.x() > editor->property("font").value<QFont>().pixelSize() * 0.7);
        QCOMPARE(urlUnder(wideRight - 1, wide.y() + wide.height() / 2),
                 QStringLiteral("https://example.com"));

        // A right-to-left label runs the other way across the screen.
        editor->setProperty("text", QStringLiteral("[\u05e9\u05dc\u05d5\u05dd](https://example.org)"));
        const QRectF rtlFirst = boxAt(1);
        const QRectF rtlSecond = boxAt(2);
        QVERIFY(rtlSecond.x() < rtlFirst.x());
        const qreal rtlY = rtlFirst.y() + rtlFirst.height() / 2;
        QCOMPARE(urlUnder((rtlFirst.x() + rtlSecond.x()) / 2, rtlY),
                 QStringLiteral("https://example.org"));
        QCOMPARE(urlUnder(rtlFirst.x() - 1, rtlY), QStringLiteral("https://example.org"));

        // Link-like text inside fenced code is not a link.
        editor->setProperty("text", QStringLiteral("```\n[label](https://example.com)\n```"));
        QCOMPARE(backend.linkUrlAt(5), QString());
    }

    void showsLinkTooltipUrlAsPlainText() {
        const QString mainQmlPath = QFINDTESTDATA("../src/Main.qml");
        QVERIFY(!mainQmlPath.isEmpty());

        Backend backend;
        QQmlEngine engine;
        engine.rootContext()->setContextProperty(QStringLiteral("backend"), &backend);
        QQmlComponent component(&engine, QUrl::fromLocalFile(mainQmlPath));
        QVERIFY2(component.isReady(), qPrintable(component.errorString()));
        QScopedPointer<QObject> window(component.create());
        QVERIFY2(window, qPrintable(component.errorString()));

        QObject *tooltipText =
            window->findChild<QObject *>(QStringLiteral("linkTooltipText"));
        QVERIFY(tooltipText);

        // A destination Qt would mistake for HTML must still read as itself.
        const QString destination =
            QStringLiteral("<img src=\"https://example.com/pixel\">");
        QVERIFY(Qt::mightBeRichText(destination));
        tooltipText->setProperty("text", destination);
        QCOMPARE(tooltipText->property("text").toString(), destination);
        QCOMPARE(tooltipText->property("textFormat").toInt(), int(Qt::PlainText));
    }

    void leavesInlineCodeLiteral() {
        QVERIFY(MarkdownHighlighter::inlineMarkup(
                    QStringLiteral("see `default_line_height` and `file_name`")).isEmpty());
        QVERIFY(MarkdownHighlighter::inlineMarkup(
                    QStringLiteral("a_b `c_d`")).isEmpty());
        // Word-boundary underscores inside a code span are still literal.
        QVERIFY(MarkdownHighlighter::inlineMarkup(QStringLiteral("`_private_`")).isEmpty());
        QVERIFY(MarkdownHighlighter::inlineMarkup(QStringLiteral("`a * b * c`")).isEmpty());
        QVERIFY(MarkdownHighlighter::inlineMarkup(
                    QStringLiteral("`[not](a link)`")).isEmpty());

        // Emphasis that merely wraps a code span still applies.
        const auto wrapping = MarkdownHighlighter::inlineMarkup(
            QStringLiteral("**`file_name` only**"));
        QCOMPARE(wrapping.size(), 1);
        QCOMPARE(wrapping.at(0).kind, MarkdownHighlighter::InlineKind::Bold);
        QCOMPARE(wrapping.at(0).content.start, 2);
        QCOMPARE(wrapping.at(0).content.length, 16);
        QCOMPARE(wrapping.at(0).markers[0].length, 2);
        QCOMPARE(wrapping.at(0).markers[1].start, 18);
    }

    void keepsIntrawordUnderscoresLiteral() {
        QVERIFY(MarkdownHighlighter::inlineMarkup(
                    QStringLiteral("snake_case_name and default_line_height")).isEmpty());
        QVERIFY(MarkdownHighlighter::inlineMarkup(QStringLiteral("a__b__c")).isEmpty());

        // Emphasis still opens at a word boundary.
        const auto underscoreBold =
            MarkdownHighlighter::inlineMarkup(QStringLiteral("say __bold__ here"));
        QCOMPARE(underscoreBold.size(), 1);
        QCOMPARE(underscoreBold.at(0).content.start, 6);
        QCOMPARE(underscoreBold.at(0).content.length, 4);

        const auto emphasis = MarkdownHighlighter::inlineMarkup(
            QStringLiteral("_italic_, **bold** and mid*word*"));
        QCOMPARE(emphasis.size(), 3);
        QCOMPARE(emphasis.at(0).kind, MarkdownHighlighter::InlineKind::Bold);
        QCOMPARE(emphasis.at(0).content.length, 4);
        QCOMPARE(emphasis.at(1).content.start, 1);
        QCOMPARE(emphasis.at(1).content.length, 6);
        QCOMPARE(emphasis.at(2).content.length, 4);
    }

    void respectsEscapedOpeningBackticks() {
        const auto escaped = MarkdownHighlighter::inlineMarkup(
            QStringLiteral(R"(\` *italic* \`)"));
        QCOMPARE(escaped.size(), 1);
        QCOMPARE(escaped.constFirst().kind, MarkdownHighlighter::InlineKind::Italic);
        QVERIFY(MarkdownHighlighter::codeSpans(QStringLiteral(R"(\` *italic* \`)")).isEmpty());

        const QString mixed = QStringLiteral(R"(\` *italic* `*literal*`)");
        QCOMPARE(MarkdownHighlighter::inlineMarkup(mixed).size(), 1);
        const auto code = MarkdownHighlighter::codeSpans(mixed);
        QCOMPARE(code.size(), 1);
        QCOMPARE(mixed.mid(code.constFirst().start, code.constFirst().length),
                 QStringLiteral("`*literal*`"));

        // An escaped backslash leaves the opening backtick active.
        QVERIFY(MarkdownHighlighter::inlineMarkup(
            QStringLiteral(R"(\\`*literal*`)")).isEmpty());
        QCOMPARE(MarkdownHighlighter::codeSpans(
            QStringLiteral(R"(\\`*literal*`)")).size(), 1);

        // Backslashes inside code do not escape its closing delimiter.
        const auto afterCode = MarkdownHighlighter::inlineMarkup(
            QStringLiteral(R"(`code\` *italic*)"));
        QCOMPARE(afterCode.size(), 1);
        QCOMPARE(afterCode.constFirst().kind, MarkdownHighlighter::InlineKind::Italic);
    }

    void keepsEnclosedCodeStyling_data() {
        QTest::addColumn<QString>("text");
        QTest::addColumn<int>("kind");
        QTest::newRow("italic") << QStringLiteral("*a `code` b*")
                                << int(MarkdownHighlighter::InlineKind::Italic);
        QTest::newRow("bold") << QStringLiteral("**a `code` b**")
                              << int(MarkdownHighlighter::InlineKind::Bold);
        QTest::newRow("link") << QStringLiteral("[a `code` b](https://example.com)")
                              << int(MarkdownHighlighter::InlineKind::Link);
    }

    void keepsEnclosedCodeStyling() {
        QFETCH(QString, text);
        QFETCH(int, kind);
        QTextDocument document;
        document.setPlainText(text);
        MarkdownHighlighter highlighter(&document);
        highlighter.setTheme(true, "#101010", "#eeeeee", "#5584aa", "#23372b");
        highlighter.rehighlight();

        const auto formatAt = [&document](int position) {
            for (const auto &range : document.firstBlock().layout()->formats()) {
                if (position >= range.start && position < range.start + range.length)
                    return range.format;
            }
            return QTextCharFormat();
        };
        const auto markup = MarkdownHighlighter::inlineMarkup(text);
        QCOMPARE(markup.size(), 1);
        QCOMPARE(int(markup.constFirst().kind), kind);
        const auto prose = formatAt(text.indexOf(QLatin1Char('a')));
        QCOMPARE(prose.fontItalic(), kind == int(MarkdownHighlighter::InlineKind::Italic));
        QCOMPARE(prose.fontWeight() == QFont::Bold,
                 kind == int(MarkdownHighlighter::InlineKind::Bold));
        QCOMPARE(prose.fontUnderline(), kind == int(MarkdownHighlighter::InlineKind::Link));
        QCOMPARE(prose.background().style(), Qt::NoBrush);

        const int codeStart = text.indexOf(QLatin1Char('`'));
        for (int i = codeStart; i < codeStart + 6; ++i) {
            const auto code = formatAt(i);
            QCOMPARE(code.background().color(), QColor("#23372b"));
            QVERIFY(!code.fontItalic());
            QVERIFY(code.fontWeight() != QFont::Bold);
            QVERIFY(!code.fontUnderline());
        }
        for (const auto &marker : markup.constFirst().markers)
            QCOMPARE(formatAt(marker.start).fontPointSize(), 1.0);
    }

    void leavesFencedCodeLiteral() {
        QTextDocument document;
        document.setPlainText(QStringLiteral("prose _italic_\n"
                                            "```ruby\n"
                                            "snake_case_name = *value*\n"
                                            "```\n"
                                            "after _italic_\n"));
        MarkdownHighlighter highlighter(&document);
        highlighter.setTheme(true, "#101010", "#eeeeee", "#5584aa", "#23372b");
        highlighter.rehighlight();

        const auto stateOf = [&document](int blockNumber) {
            return document.findBlockByNumber(blockNumber).userState();
        };
        QCOMPARE(stateOf(0), int(MarkdownHighlighter::Prose));
        QCOMPARE(stateOf(1), int(MarkdownHighlighter::InsideFence));
        QCOMPARE(stateOf(2), int(MarkdownHighlighter::InsideFence));
        QCOMPARE(stateOf(3), int(MarkdownHighlighter::Prose));
        QCOMPARE(stateOf(4), int(MarkdownHighlighter::Prose));

        // The fenced line sits on the code panel, with nothing italic and no
        // marker hidden.
        const QList<QTextLayout::FormatRange> fenced =
            document.findBlockByNumber(2).layout()->formats();
        QCOMPARE(fenced.size(), 1);
        QCOMPARE(fenced.constFirst().length, document.findBlockByNumber(2).text().length());
        QVERIFY(fenced.constFirst().format.background().style() != Qt::NoBrush);
        for (const QTextLayout::FormatRange &range : fenced) {
            QVERIFY(!range.format.fontItalic());
            QVERIFY(range.format.foreground().color() != range.format.background().color());
        }

        const QList<QTextLayout::FormatRange> prose =
            document.findBlockByNumber(4).layout()->formats();
        QVERIFY(std::any_of(prose.cbegin(), prose.cend(),
                            [](const QTextLayout::FormatRange &range) {
                                return range.format.fontItalic();
                            }));
    }

    void opensFencesOnlyWhereMarkdownDoes() {
        QTextDocument document;
        document.setPlainText(QStringLiteral("```inline``` and _italic_\n"
                                            "````md\n"
                                            "```\n"
                                            "still code\n"
                                            "````\n"
                                            "after _italic_\n"));
        MarkdownHighlighter highlighter(&document);
        highlighter.setTheme(true, "#101010", "#eeeeee", "#5584aa", "#23372b");
        highlighter.rehighlight();

        const auto stateOf = [&document](int blockNumber) {
            return document.findBlockByNumber(blockNumber).userState();
        };
        // Backticks that close on the same line are inline code, not a fence.
        QCOMPARE(stateOf(0), int(MarkdownHighlighter::Prose));
        // A four-backtick fence is not closed by three.
        QVERIFY(stateOf(1) >= int(MarkdownHighlighter::InsideFence));
        QVERIFY(stateOf(2) >= int(MarkdownHighlighter::InsideFence));
        QVERIFY(stateOf(3) >= int(MarkdownHighlighter::InsideFence));
        QCOMPARE(stateOf(4), int(MarkdownHighlighter::Prose));
        QCOMPARE(stateOf(5), int(MarkdownHighlighter::Prose));

        QCOMPARE(MarkdownHighlighter::openingFenceLength(QStringLiteral("```ruby")), 3);
        QCOMPARE(MarkdownHighlighter::openingFenceLength(QStringLiteral("    ```")), 0);
        QVERIFY(!MarkdownHighlighter::closesFence(QStringLiteral("``` text"), 3));
    }

    void hidesNoMarkersInsideCode() {
        Backend backend;
        QQmlEngine engine;
        QQmlComponent component(&engine);
        component.setData("import QtQuick\nTextEdit {}", QUrl());
        QVERIFY2(component.isReady(), qPrintable(component.errorString()));
        QScopedPointer<QObject> editor(component.create());
        QVERIFY2(editor, qPrintable(component.errorString()));
        auto *quickDocument = editor->property("textDocument").value<QQuickTextDocument *>();
        QVERIFY(quickDocument);
        backend.attachDocument(quickDocument);
        QTextDocument &document = *quickDocument->textDocument();
        auto *highlighter = document.findChild<MarkdownHighlighter *>();
        QVERIFY(highlighter);
        editor->setProperty("text", QStringLiteral("``` **opening**\n"
                                                   "# _literal_ [link](url)\n"
                                                   "```  \n"
                                                   "*prose*\n"
                                                   "`*literal*`\n"
                                                   "```\n"
                                                   "_unterminated_"));
        highlighter->rehighlight();
        const auto hiddenIn = [&](int blockNumber) {
            int hidden = 0;
            for (const auto &range : document.findBlockByNumber(blockNumber).layout()->formats()) {
                if (range.format.fontPointSize() == 1.0)
                    hidden += range.length;
            }
            return hidden;
        };
        for (int blockNumber : {0, 1, 2, 4, 5, 6})
            QCOMPARE(hiddenIn(blockNumber), 0);
        QCOMPARE(hiddenIn(3), 2);

        // Removing a fence rehighlights the following blocks as prose.
        QTextCursor cursor(&document);
        cursor.setPosition(document.findBlockByNumber(5).position());
        cursor.movePosition(QTextCursor::EndOfBlock, QTextCursor::KeepAnchor);
        cursor.removeSelectedText();
        QTRY_COMPARE(document.findBlockByNumber(6).userState(), int(MarkdownHighlighter::Prose));
        QCOMPARE(hiddenIn(6), 2);
    }

    void showsMarkersAroundTheCaret() {
        const QString text = QStringLiteral("a **b** c");
        // Away from the bold, its markers stay hidden.
        for (int caret : {0, 1, 8, 9}) {
            const auto formats = highlightedFormats(text, caret);
            for (int i : {2, 3, 5, 6})
                QCOMPARE(formats.at(i).fontPointSize(), 1.0);
        }
        // In it or against either end, they show, still in the marker colour.
        for (int caret : {2, 3, 4, 5, 7}) {
            const auto formats = highlightedFormats(text, caret);
            for (int i : {2, 3, 5, 6}) {
                QVERIFY(formats.at(i).fontPointSize() != 1.0);
                const QColor markerColor = formats.at(i).foreground().color();
                QCOMPARE(markerColor.red(), 0x4f);
                QCOMPARE(markerColor.green(), 0x52);
                QCOMPARE(markerColor.blue(), 0x5a);
                QVERIFY(markerColor.alphaF() < 1.0);
            }
            QCOMPARE(formats.at(4).fontWeight(), int(QFont::Bold));
        }

        // Everything the caret sits in shows, and nothing beside it.
        const QString nested = QStringLiteral("*a __b__ c* _d_");
        const auto formats = highlightedFormats(nested, 5);
        for (int i : {0, 3, 4, 6, 7, 10})
            QVERIFY(formats.at(i).fontPointSize() != 1.0);
        for (int i : {12, 14})
            QCOMPARE(formats.at(i).fontPointSize(), 1.0);

        // Moving to another line hides them again there.
        QTextDocument document;
        document.setPlainText(QStringLiteral("**a**\nb"));
        MarkdownHighlighter highlighter(&document);
        highlighter.setCaret(1);
        QVERIFY(document.firstBlock().layout()->formats().constFirst().format.fontPointSize() != 1.0);
        highlighter.setCaret(7);
        QCOMPARE(document.firstBlock().layout()->formats().constFirst().format.fontPointSize(), 1.0);

        // Moving across two spans on the same line toggles each span's markers.
        QTextDocument multi;
        multi.setPlainText(QStringLiteral("**a** **b**"));
        MarkdownHighlighter multiHighlighter(&multi);
        multiHighlighter.rehighlight();
        const auto pointSizeAt = [&multi](int index) {
            for (const auto &range : multi.firstBlock().layout()->formats()) {
                if (index >= range.start && index < range.start + range.length)
                    return range.format.fontPointSize();
            }
            return qreal(-1);
        };
        multiHighlighter.setCaret(2);
        QVERIFY(pointSizeAt(0) != 1.0);
        QCOMPARE(pointSizeAt(6), 1.0);
        multiHighlighter.setCaret(8);
        QCOMPARE(pointSizeAt(0), 1.0);
        QVERIFY(pointSizeAt(6) != 1.0);
    }

    void takesTheCodePanelFromTheTheme() {
        QTemporaryDir homeDirectory;
        QVERIFY(homeDirectory.isValid());

        const QByteArray originalHome = qgetenv("HOME");
        struct HomeRestorer {
            QByteArray value;
            ~HomeRestorer() { qputenv("HOME", value); }
        } restoreHome{originalHome};
        QVERIFY(qputenv("HOME", homeDirectory.path().toUtf8()));

        const QString themeDirectory = homeDirectory.path()
            + QStringLiteral("/.local/state/omarchy/current/theme");
        QVERIFY(QDir().mkpath(themeDirectory));

        Backend backend;
        const auto codePanelFor = [&themeDirectory, &backend](const QByteArray &palette) {
            QFile colorsFile(themeDirectory + QStringLiteral("/colors.toml"));
            if (!colorsFile.open(QIODevice::WriteOnly | QIODevice::Truncate | QIODevice::Text))
                return QColor();
            colorsFile.write(palette);
            colorsFile.close();
            // Reload the same backend so a missing key cannot inherit the
            // previous theme's panel color.
            backend.setDarkMode(!backend.darkMode());
            return QColor(backend.themePanelBackground());
        };

        // The shade the theme names for panels wins.
        QCOMPARE(codePanelFor("mode = \"dark\"\n"
                              "background = \"#111c18\"\n"
                              "foreground = \"#c1c497\"\n"
                              "lighter_background = \"#23372b\"\n"),
                 QColor(QStringLiteral("#23372b")));

        // Themes naming none leave code on a shade mixed from the page: a
        // little off the background, and nowhere near the text.
        const QColor mixedDark = codePanelFor("mode = \"dark\"\n"
                                              "background = \"#000000\"\n"
                                              "foreground = \"#ffffff\"\n");
        QVERIFY(mixedDark != QColor(Qt::black));
        QVERIFY(mixedDark.lightness() < 60);

        const QColor mixedLight = codePanelFor("mode = \"light\"\n"
                                               "background = \"#ffffff\"\n"
                                               "foreground = \"#000000\"\n");
        QVERIFY(mixedLight != QColor(Qt::white));
        QVERIFY(mixedLight.lightness() > 195);

        QCOMPARE(codePanelFor("mode = \"light\"\n"
                              "background = \"#ffffff\"\n"
                              "foreground = \"#000000\"\n"
                              "lighter_background = \"garbage\"\n"), mixedLight);

        // A theme whose lighter background is the page itself would leave code
        // with no panel at all, so it falls back to the mix as well.
        QVERIFY(codePanelFor("mode = \"dark\"\n"
                             "background = \"#0c0b0c\"\n"
                             "foreground = \"#fafcfb\"\n"
                             "lighter_background = \"#0c0b0c\"\n")
                != QColor(QStringLiteral("#0c0b0c")));
    }

    void rendersBoldItalicRuns() {
        const QString text = QStringLiteral("a ***word*** b");
        const auto markup = MarkdownHighlighter::inlineMarkup(text);
        QCOMPARE(markup.size(), 2);
        QCOMPARE(markup.at(0).kind, MarkdownHighlighter::InlineKind::Bold);
        QCOMPARE(markup.at(1).kind, MarkdownHighlighter::InlineKind::Italic);
        QCOMPARE(markup.at(1).content.start, 5);
        QCOMPARE(markup.at(1).content.length, 4);

        const auto formats = highlightedFormats(text);
        QVERIFY(formats.at(5).fontItalic());
        QCOMPARE(formats.at(5).fontWeight(), int(QFont::Bold));
        for (int i : {2, 3, 4, 9, 10, 11})
            QCOMPARE(formats.at(i).fontPointSize(), 1.0);
    }

    // Markers nested inside other markup stay hidden, as the caret skips them.
    void hidesMarkersInsideNestedMarkup() {
        const QString linked = QStringLiteral("[**a**](u)");
        const auto linkFormats = highlightedFormats(linked);
        for (int i : {0, 1, 2, 4, 5, 6})
            QCOMPARE(linkFormats.at(i).fontPointSize(), 1.0);
        QCOMPARE(linkFormats.at(3).fontWeight(), int(QFont::Bold));
        QVERIFY(linkFormats.at(3).fontUnderline());

        const QString nested = QStringLiteral("*a __b__ c*");
        const auto nestedFormats = highlightedFormats(nested);
        for (int i : {0, 3, 4, 6, 7, 10})
            QCOMPARE(nestedFormats.at(i).fontPointSize(), 1.0);
        QVERIFY(nestedFormats.at(5).fontItalic());
        QCOMPARE(nestedFormats.at(5).fontWeight(), int(QFont::Bold));
    }

    void honoursBackslashEscapes() {
        QVERIFY(MarkdownHighlighter::inlineMarkup(QStringLiteral("\\*not\\* here")).isEmpty());
        QVERIFY(MarkdownHighlighter::inlineMarkup(QStringLiteral("\\[x](y)")).isEmpty());
        QVERIFY(MarkdownHighlighter::inlineMarkup(QStringLiteral("\\~~not~~")).isEmpty());
        // An escaped backslash leaves the marker alone.
        QCOMPARE(MarkdownHighlighter::inlineMarkup(QStringLiteral("\\\\*yes*")).size(), 1);
    }

    void leavesThematicBreaksAlone() {
        for (const QString &rule : {QStringLiteral("*****"), QStringLiteral("___"),
                                    QStringLiteral("* * *")}) {
            QVERIFY2(MarkdownHighlighter::inlineMarkup(rule).isEmpty(), qPrintable(rule));
            const auto formats = highlightedFormats(rule);
            // Off-caret breaks collapse to the 1pt hidden-marker format
            // (no caret in this fixture), never bold heading treatment.
            bool anyHidden = false;
            for (const QTextCharFormat &format : formats) {
                QVERIFY(format.fontWeight() != QFont::Bold);
                QVERIFY(format.fontPointSize() == 1.0 || format.fontPointSize() < 0);
                if (format.fontPointSize() == 1.0)
                    anyHidden = true;
            }
            QVERIFY(anyHidden);
        }
    }

    void mergesInlineStylesWithTheBlock() {
        // A heading stays bold under italic, a link, or code.
        const auto heading = highlightedFormats(QStringLiteral("# head *it* [l](u) `c`"));
        QVERIFY(heading.at(8).fontItalic());
        QCOMPARE(heading.at(8).fontWeight(), int(QFont::Bold));
        QCOMPARE(heading.at(13).fontWeight(), int(QFont::Bold));
        QCOMPARE(heading.at(20).fontWeight(), int(QFont::Bold));

        // A quote keeps its colour under bold.
        const auto quote = highlightedFormats(QStringLiteral("> quote **b**"));
        QCOMPARE(quote.at(10).fontWeight(), int(QFont::Bold));
        QCOMPARE(quote.at(10).foreground().color(), quote.at(3).foreground().color());
    }

    void recognisesTildeFences() {
        QTextDocument document;
        document.setPlainText(QStringLiteral("~~~js\n"
                                            "*code*\n"
                                            "```\n"
                                            "~~~\n"
                                            "after *it*\n"));
        MarkdownHighlighter highlighter(&document);
        highlighter.rehighlight();
        const auto stateOf = [&document](int blockNumber) {
            return document.findBlockByNumber(blockNumber).userState();
        };
        QVERIFY(stateOf(0) >= int(MarkdownHighlighter::InsideFence));
        QVERIFY(stateOf(1) >= int(MarkdownHighlighter::InsideFence));
        // Backticks do not close a tilde fence.
        QVERIFY(stateOf(2) >= int(MarkdownHighlighter::InsideFence));
        QCOMPARE(stateOf(3), int(MarkdownHighlighter::Prose));
        QCOMPARE(stateOf(4), int(MarkdownHighlighter::Prose));
    }

    void readsLinkDestinationsWithParentheses() {
        QCOMPARE(MarkdownHighlighter::linkUrlAt(QStringLiteral("[a](b(c))"), 1),
                 QStringLiteral("b(c)"));
        QCOMPARE(MarkdownHighlighter::linkUrlAt(QStringLiteral("[a](b) and (c)"), 1),
                 QStringLiteral("b"));
    }

    void reportsThemeChangesOnlyWhenTheyHappen() {
        ScopedTheme theme("mode = \"dark\"\nbackground = \"#111111\"\n");
        QVERIFY(theme.ok);
        Backend backend;
        QSignalSpy colorsSpy(&backend, &Backend::themeColorsChanged);
        QSignalSpy modeSpy(&backend, &Backend::darkModeChanged);

        // The theme names its mode, so the desktop's setting changes nothing.
        backend.setDarkMode(false);
        QVERIFY(backend.darkMode());
        QCOMPARE(colorsSpy.count(), 0);
        QCOMPARE(modeSpy.count(), 0);
    }

    void ignoresInlineMarkdownInsideCodeSpans() {
        QCOMPARE(MarkdownHighlighter::inlineMarkup(
                     QStringLiteral("`The_brown_fox` jumps")).size(), 0);
        QCOMPARE(MarkdownHighlighter::inlineMarkup(
                     QStringLiteral("`a **b** [c](d)` and `e`")).size(), 0);

        const auto mixed = MarkdownHighlighter::inlineMarkup(
            QStringLiteral("`code_span` then *real* emphasis"));
        QCOMPARE(mixed.size(), 1);
        QCOMPARE(mixed.at(0).kind, MarkdownHighlighter::InlineKind::Italic);
        QCOMPARE(mixed.at(0).content.start, 18);
    }

    // A code span makes its own contents literal; it does not stop markup that
    // merely encloses one. Only a delimiter landing inside the code span does.
    void keepsMarkupThatEnclosesACodeSpan() {
        const auto spanning = MarkdownHighlighter::inlineMarkup(
            QStringLiteral("_a `b` c_"));
        QCOMPARE(spanning.size(), 1);
        QCOMPARE(spanning.at(0).kind, MarkdownHighlighter::InlineKind::Italic);
        QCOMPARE(spanning.at(0).content.start, 1);
        QCOMPARE(spanning.at(0).content.length, 7);

        const auto linked = MarkdownHighlighter::inlineMarkup(
            QStringLiteral("[see `code`](url)"));
        QCOMPARE(linked.size(), 1);
        QCOMPARE(linked.at(0).kind, MarkdownHighlighter::InlineKind::Link);
        QCOMPARE(linked.at(0).content.start, 1);
        QCOMPARE(linked.at(0).content.length, 10);

        const auto wrapped = MarkdownHighlighter::inlineMarkup(
            QStringLiteral("*`code`*"));
        QCOMPARE(wrapped.size(), 1);
        QCOMPARE(wrapped.at(0).kind, MarkdownHighlighter::InlineKind::Italic);

        const auto bold = MarkdownHighlighter::inlineMarkup(
            QStringLiteral("**a `b` c**"));
        QCOMPARE(bold.size(), 1);
        QCOMPARE(bold.at(0).kind, MarkdownHighlighter::InlineKind::Bold);
        QCOMPARE(bold.at(0).content.start, 2);
        QCOMPARE(bold.at(0).content.length, 7);

        // The closing underscore is inside the code span, so it is not a marker.
        QCOMPARE(MarkdownHighlighter::inlineMarkup(
                     QStringLiteral("_a `b_ c` d_")).size(), 0);
    }

    // Emphasis may enclose a code span, so the code pass has to run last for the
    // code span to keep its own styling.
    void stylesAnEnclosedCodeSpanAsCode() {
        QTextDocument document;
        MarkdownHighlighter highlighter(&document);
        document.setPlainText(QStringLiteral("_a `b` c_"));
        // The code panel comes from the theme, as Backend passes it in.
        highlighter.setTheme(true, "#101010", "#eeeeee", "#5584aa", "#23372b");
        // The constructor's own rehighlight is queued, so ask for one directly.
        highlighter.rehighlight();

        const QTextBlock block = document.firstBlock();
        QVERIFY(block.isValid());
        const auto formatAt = [&block](int index) {
            QTextCharFormat found;
            for (const QTextLayout::FormatRange &range : block.layout()->formats()) {
                if (index >= range.start && index < range.start + range.length)
                    found = range.format;
            }
            return found;
        };

        // "a" is italic and carries no code background.
        QVERIFY(formatAt(1).fontItalic());
        QCOMPARE(formatAt(1).background().style(), Qt::NoBrush);

        // The code span keeps the code background and is not italicised.
        QVERIFY(formatAt(4).background().style() != Qt::NoBrush);
        QVERIFY(!formatAt(4).fontItalic());
    }

    // A stray asterisk next to whitespace is not an emphasis delimiter, so it
    // must not swallow a bullet or the operands of arithmetic.
    void keepsWhitespaceDelimitedAsterisksLiteral() {
        // Only `*important*` is markup; the bullet stays a bullet.
        const auto bullet = MarkdownHighlighter::inlineMarkup(
            QStringLiteral("* first *important* point"));
        QCOMPARE(bullet.size(), 1);
        QCOMPARE(bullet.at(0).kind, MarkdownHighlighter::InlineKind::Italic);
        QCOMPARE(bullet.at(0).content.start, 9);
        QCOMPARE(bullet.at(0).content.length, 9);
        QCOMPARE(bullet.at(0).markers[0].start, 8);
        QCOMPARE(bullet.at(0).markers[1].start, 18);

        // Multiplication stays exactly as typed.
        QCOMPARE(MarkdownHighlighter::inlineMarkup(
                     QStringLiteral("2 * 3 * 4")).size(), 0);

        // Real emphasis is unaffected.
        const auto shortWord = MarkdownHighlighter::inlineMarkup(QStringLiteral("*a*"));
        QCOMPARE(shortWord.size(), 1);
        QCOMPARE(shortWord.at(0).kind, MarkdownHighlighter::InlineKind::Italic);
        QCOMPARE(shortWord.at(0).content.start, 1);
        QCOMPARE(shortWord.at(0).content.length, 1);

        const auto longPhrase =
            MarkdownHighlighter::inlineMarkup(QStringLiteral("*longer text*"));
        QCOMPARE(longPhrase.size(), 1);
        QCOMPARE(longPhrase.at(0).content.length, 11);

        const auto mixed = MarkdownHighlighter::inlineMarkup(
            QStringLiteral("**bold** and *italic*"));
        QCOMPARE(mixed.size(), 2);
        QCOMPARE(mixed.at(0).kind, MarkdownHighlighter::InlineKind::Bold);
        QCOMPARE(mixed.at(1).kind, MarkdownHighlighter::InlineKind::Italic);
    }

    void labelsTheAccentInWhicheverReads() {
        // A light accent takes a dark label, a dark one a light label.
        QCOMPARE(Backend::readableOn(QStringLiteral("#FFD60A")), QStringLiteral("black"));
        QCOMPARE(Backend::readableOn(QStringLiteral("#7aa2f7")), QStringLiteral("black"));
        QCOMPARE(Backend::readableOn(QStringLiteral("#112233")), QStringLiteral("white"));
    }

    void loadsCurrentOmarchyTheme() {
        ScopedTheme theme(
            "mode = \"light\"\n"
            "accent = \"#112233\"\n"
            "selection = \"#445566\"\n"
            "selection_foreground = \"#fafafa\"\n"
            "background = \"#fefefe\"\n"
            "foreground = \"#101010\"\n");
        QVERIFY(theme.ok);

        Backend backend;
        QCOMPARE(backend.themeBackground(), QStringLiteral("#fefefe"));
        QCOMPARE(backend.themeForeground(), QStringLiteral("#101010"));
        QCOMPARE(backend.themeAccent(), QStringLiteral("#112233"));
        QCOMPARE(backend.themeSelection(), QStringLiteral("#445566"));
        QCOMPARE(backend.themeSelectionForeground(), QStringLiteral("#fafafa"));
        QVERIFY(!backend.darkMode());

        const QString mainQmlPath = QFINDTESTDATA("../src/Main.qml");
        QVERIFY(!mainQmlPath.isEmpty());

        QQmlEngine engine;
        engine.rootContext()->setContextProperty(QStringLiteral("backend"), &backend);
        QQmlComponent component(&engine, QUrl::fromLocalFile(mainQmlPath));
        QVERIFY2(component.isReady(), qPrintable(component.errorString()));
        QScopedPointer<QObject> window(component.create());
        QVERIFY2(window, qPrintable(component.errorString()));

        QObject *editor = window->findChild<QObject *>(QStringLiteral("sourceEditor"));
        QVERIFY(editor);
        QCOMPARE(editor->property("selectionColor").value<QColor>(), QColor("#445566"));
        QCOMPARE(editor->property("selectedTextColor").value<QColor>(), QColor("#fafafa"));
    }

    void fallsBackForSelectionColors_data() {
        QTest::addColumn<QByteArray>("palette");
        QTest::addColumn<QString>("selection");
        QTest::addColumn<QString>("selectionForeground");

        QTest::newRow("bright_foreground")
            << QByteArray("foreground = \"#c0c0c0\"\n"
                          "bright_foreground = \"#ffffff\"\n"
                          "selection = \"#333333\"\n")
            << QStringLiteral("#333333") << QStringLiteral("#ffffff");
        QTest::newRow("foreground")
            << QByteArray("foreground = \"#c0c0c0\"\n"
                          "selection = \"#333333\"\n")
            << QStringLiteral("#333333") << QStringLiteral("#c0c0c0");
        QTest::newRow("selection_background")
            << QByteArray("foreground = \"#c0c0c0\"\n"
                          "selection_background = \"#222222\"\n")
            << QStringLiteral("#222222") << QStringLiteral("#c0c0c0");
    }

    void fallsBackForSelectionColors() {
        QFETCH(QByteArray, palette);
        QFETCH(QString, selection);
        QFETCH(QString, selectionForeground);

        QTemporaryDir homeDirectory;
        QVERIFY(homeDirectory.isValid());

        const QByteArray originalHome = qgetenv("HOME");
        struct HomeRestorer {
            QByteArray value;
            ~HomeRestorer() { qputenv("HOME", value); }
        } restoreHome{originalHome};
        QVERIFY(qputenv("HOME", homeDirectory.path().toUtf8()));

        const QString themeDirectory = homeDirectory.path()
            + QStringLiteral("/.local/state/omarchy/current/theme");
        QVERIFY(QDir().mkpath(themeDirectory));

        QFile colorsFile(themeDirectory + QStringLiteral("/colors.toml"));
        QVERIFY(colorsFile.open(QIODevice::WriteOnly | QIODevice::Text));
        QCOMPARE(colorsFile.write(palette), qint64(palette.size()));
        colorsFile.close();

        Backend backend;
        QCOMPARE(backend.themeSelection(), selection);
        QCOMPARE(backend.themeSelectionForeground(), selectionForeground);
    }

    void readsTomlValuesPastInlineComments() {
        // Every colour in every theme is a quoted "#rrggbb": the hash inside the quotes stays.
        QCOMPARE(Backend::tomlValue(QStringLiteral(" \"#1a1b26\" ")), QStringLiteral("#1a1b26"));
        QCOMPARE(Backend::tomlValue(QStringLiteral("\"#EDE6D6\"   # unbleached cloth")),
                 QStringLiteral("#EDE6D6"));
        QCOMPARE(Backend::tomlValue(QStringLiteral("'#445566'# no space before the hash")),
                 QStringLiteral("#445566"));
        QCOMPARE(Backend::tomlValue(QStringLiteral("\"rebecca#purple\"")),
                 QStringLiteral("rebecca#purple"));
        QCOMPARE(Backend::tomlValue(QStringLiteral(" #1a1b26 ")), QStringLiteral("#1a1b26"));
        QCOMPARE(Backend::tomlValue(QStringLiteral("\"#1a1b26")), QStringLiteral("\"#1a1b26"));
        QCOMPARE(Backend::tomlValue(QStringLiteral("\"\"")), QString());
        QCOMPARE(Backend::tomlValue(QString()), QString());
    }

    void keepsDefaultsForColorsItCannotParse() {
        ScopedTheme theme(
            "mode = \"dark\"          # warmed ink\r\n"
            "accent = \"#112233\"     # shell-white pigment\r\n"
            "selection = '#445566'\r\n"
            "background = \"#1a1b17\" # ink, warmed\r\n"
            "foreground = \"unbleached cloth\"\r\n");
        QVERIFY(theme.ok);

        Backend backend;
        QCOMPARE(backend.themeBackground(), QStringLiteral("#1a1b17"));
        QCOMPARE(backend.themeAccent(), QStringLiteral("#112233"));
        QCOMPARE(backend.themeSelection(), QStringLiteral("#445566"));
        QCOMPARE(backend.themeForeground(), QStringLiteral("#eeeeee"));
        QVERIFY(backend.darkMode());
    }

    void takesItsDefaultsFromTheModeTheThemeAsksFor() {
        ScopedTheme theme(
            "mode = \"light\"\n"
            "background = \"#ffffff\"\n"
            "foreground = \"unbleached cloth\"\n");
        QVERIFY(theme.ok);

        Backend backend;
        QVERIFY(!backend.darkMode());
        QCOMPARE(backend.themeForeground(), QStringLiteral("#222324"));
    }

    void ignoresFileWatcherEventsForSavedContents() {
        QTemporaryDir directory;
        QVERIFY(directory.isValid());

        const QString path = directory.filePath(QStringLiteral("first-save.md"));
        Backend backend;
        QSignalSpy externalChangeSpy(&backend, &Backend::externalChangeDetected);

        backend.saveAs(QUrl::fromLocalFile(path));
        QVERIFY(QFileInfo::exists(path));

        QFile sameContents(path);
        QVERIFY(sameContents.open(QIODevice::WriteOnly | QIODevice::Truncate));
        sameContents.close();
        QTest::qWait(100);
        QCOMPARE(externalChangeSpy.count(), 0);

        QFile changedContents(path);
        QVERIFY(changedContents.open(QIODevice::WriteOnly | QIODevice::Truncate));
        QCOMPARE(changedContents.write("changed elsewhere"), qint64(17));
        changedContents.close();
        QTRY_COMPARE(externalChangeSpy.count(), 1);
    }

    void keepsCursorAndSelectionStableAcrossInsertions() {
        const QString mutationsPath = QFINDTESTDATA("../src/EditorMutations.js");
        QVERIFY(!mutationsPath.isEmpty());

        QQmlEngine engine;
        QQmlComponent component(&engine);
        const QByteArray harness = R"QML(
            import QtQuick
            import "EditorMutations.js" as EditorMutations

            TextEdit {
                function replaceText(start, end, replacement) {
                    remove(start, end);
                    insert(start, replacement);
                }

                property string insertionText
                property int insertionCursor
                property string wrappedText
                property int wrappedSelectionStart
                property int wrappedSelectionEnd

                Component.onCompleted: {
                    text = "alpha omega";
                    cursorPosition = 5;
                    EditorMutations.replaceRange(this, 5, 5, "one\r\ntwo");
                    insertionText = text;
                    insertionCursor = cursorPosition;

                    text = "alpha beta omega";
                    select(6, 10);
                    EditorMutations.replaceRange(this, selectionStart, selectionEnd,
                                                 "**beta**", 2, 6);
                    wrappedText = text;
                    wrappedSelectionStart = selectionStart;
                    wrappedSelectionEnd = selectionEnd;
                }
            }
        )QML";
        const QUrl harnessUrl = QUrl::fromLocalFile(
            QFileInfo(mutationsPath).absolutePath() + QStringLiteral("/MutationHarness.qml"));
        component.setData(harness, harnessUrl);
        QVERIFY2(component.isReady(), qPrintable(component.errorString()));
        QScopedPointer<QObject> editor(component.create());
        QVERIFY2(editor, qPrintable(component.errorString()));

        QCOMPARE(editor->property("insertionText").toString(),
                 QStringLiteral("alphaone\ntwo omega"));
        QCOMPARE(editor->property("insertionCursor").toInt(), 12);
        QCOMPARE(editor->property("wrappedText").toString(),
                 QStringLiteral("alpha **beta** omega"));
        QCOMPARE(editor->property("wrappedSelectionStart").toInt(), 8);
        QCOMPARE(editor->property("wrappedSelectionEnd").toInt(), 12);
    }

    void arrowKeysStepOverWholeCharacters() {
        const QString mainQmlPath = QFINDTESTDATA("../src/Main.qml");
        QVERIFY(!mainQmlPath.isEmpty());

        Backend backend;
        QQmlEngine engine;
        engine.rootContext()->setContextProperty(QStringLiteral("backend"), &backend);
        QQmlComponent component(&engine, QUrl::fromLocalFile(mainQmlPath));
        QVERIFY2(component.isReady(), qPrintable(component.errorString()));
        QScopedPointer<QObject> object(component.create());
        auto *window = qobject_cast<QQuickWindow *>(object.data());
        QVERIFY(window);
        window->show();
        QVERIFY(QTest::qWaitForWindowExposed(window));
        QObject *editor = window->findChild<QObject *>(QStringLiteral("sourceEditor"));
        QVERIFY(editor);

        editor->setProperty("text", QStringLiteral("a😀b"));
        QMetaObject::invokeMethod(editor, "forceActiveFocus");
        editor->setProperty("cursorPosition", 1);
        QTest::keyClick(window, Qt::Key_Right);
        QCOMPARE(editor->property("cursorPosition").toInt(), 3);
        QTest::keyClick(window, Qt::Key_Left);
        QCOMPARE(editor->property("cursorPosition").toInt(), 1);
    }

    void characterKeysFollowThePlatformTheme() {
        const QString mainQmlPath = QFINDTESTDATA("../src/Main.qml");
        QVERIFY(!mainQmlPath.isEmpty());

        Backend backend;
        QQmlEngine engine;
        engine.rootContext()->setContextProperty(QStringLiteral("backend"), &backend);
        QQmlComponent component(&engine, QUrl::fromLocalFile(mainQmlPath));
        QVERIFY2(component.isReady(), qPrintable(component.errorString()));
        QScopedPointer<QObject> object(component.create());
        auto *window = qobject_cast<QQuickWindow *>(object.data());
        QVERIFY(window);
        window->show();
        QVERIFY(QTest::qWaitForWindowExposed(window));
        QObject *editor = window->findChild<QObject *>(QStringLiteral("sourceEditor"));
        QVERIFY(editor);

        // Qt has no public way to change standard keys, so the test swaps
        // the platform theme that Qt asks for them.
        QPlatformTheme *originalTheme = QGuiApplicationPrivate::platform_theme;
        QVERIFY(originalTheme);
        SwappedCharacterKeysTheme swappedTheme(originalTheme);
        QGuiApplicationPrivate::platform_theme = &swappedTheme;
        const auto restoreTheme = qScopeGuard(
            [originalTheme] { QGuiApplicationPrivate::platform_theme = originalTheme; });

        editor->setProperty("text", QStringLiteral("a😀b"));
        QMetaObject::invokeMethod(editor, "forceActiveFocus");
        editor->setProperty("cursorPosition", 1);
        QTest::keyClick(window, Qt::Key_Left);
        QCOMPARE(editor->property("cursorPosition").toInt(), 3);
        QTest::keyClick(window, Qt::Key_Right);
        QCOMPARE(editor->property("cursorPosition").toInt(), 1);
    }

    void stepsOverWholeCharactersWhenTypingAndSaving() {
        const QString mainQmlPath = QFINDTESTDATA("../src/Main.qml");
        QVERIFY(!mainQmlPath.isEmpty());

        Backend backend;
        QQmlEngine engine;
        engine.rootContext()->setContextProperty(QStringLiteral("backend"), &backend);
        QQmlComponent component(&engine, QUrl::fromLocalFile(mainQmlPath));
        QVERIFY2(component.isReady(), qPrintable(component.errorString()));
        QScopedPointer<QObject> window(component.create());
        QVERIFY2(window, qPrintable(component.errorString()));

        QObject *editor = window->findChild<QObject *>(QStringLiteral("sourceEditor"));
        QVERIFY(editor);

        const auto setText = [&](const QString &value) {
            editor->setProperty("text", value);
            editor->setProperty("cursorPosition", 0);
        };
        const auto move = [&](int direction) -> int {
            const bool invoked = QMetaObject::invokeMethod(
                editor, "moveCursorVisibly", Q_ARG(QVariant, direction));
            return invoked ? editor->property("cursorPosition").toInt() : -1;
        };

        // Right steps over the whole emoji, so typing keeps it in the file.
        setText(QStringLiteral("a😀b"));
        editor->setProperty("cursorPosition", 1);
        QCOMPARE(move(1), 3);
        QVERIFY(QMetaObject::invokeMethod(editor, "insert", Q_ARG(int, 3),
                                          Q_ARG(QString, QStringLiteral("x"))));
        QCOMPARE(editor->property("text").toString(), QStringLiteral("a😀xb"));

        QTemporaryDir directory;
        QVERIFY(directory.isValid());
        const QString savedPath = directory.filePath(QStringLiteral("emoji.md"));
        backend.saveAs(QUrl::fromLocalFile(savedPath));
        QFile saved(savedPath);
        QVERIFY(saved.open(QIODevice::ReadOnly));
        QCOMPARE(QString::fromUtf8(saved.readAll()), QStringLiteral("a😀xb"));

        // Left steps back over the same cluster.
        setText(QStringLiteral("a😀b"));
        editor->setProperty("cursorPosition", 3);
        QCOMPARE(move(-1), 1);

        // Markers show at the caret, so it steps through them like any text.
        setText(QStringLiteral("**bold**"));
        editor->setProperty("cursorPosition", 0);
        QCOMPARE(move(1), 1);
        editor->setProperty("cursorPosition", 8);
        QCOMPARE(move(-1), 7);

        // Markers next to an emoji still step over the whole emoji.
        setText(QStringLiteral("*😀*x"));
        editor->setProperty("cursorPosition", 0);
        QCOMPARE(move(1), 1);
        QCOMPARE(move(1), 3);
        QCOMPARE(move(1), 4);

        // Paragraph separators still move one position at a time.
        setText(QStringLiteral("ab\ncd"));
        editor->setProperty("cursorPosition", 2);
        QCOMPARE(move(1), 3);
        QCOMPARE(move(-1), 2);
    }

    void stepsCursorByWholeGraphemeClusters() {
        const QString mainQmlPath = QFINDTESTDATA("../src/Main.qml");
        QVERIFY(!mainQmlPath.isEmpty());

        Backend backend;
        QQmlEngine engine;
        engine.rootContext()->setContextProperty(QStringLiteral("backend"), &backend);
        QQmlComponent component(&engine, QUrl::fromLocalFile(mainQmlPath));
        QVERIFY2(component.isReady(), qPrintable(component.errorString()));
        QScopedPointer<QObject> window(component.create());
        QVERIFY2(window, qPrintable(component.errorString()));

        QObject *editor = window->findChild<QObject *>(QStringLiteral("sourceEditor"));
        QVERIFY(editor);

        const auto step = [&](const QString &text, int from, int direction) {
            editor->setProperty("text", text);
            return backend.cursorPositionStep(from, direction);
        };

        // Qt 6 treats surrogate pairs, skin tone modifiers, ZWJ sequences,
        // regional indicators and combining marks as single cursor steps.
        QCOMPARE(step(QStringLiteral("a😀b"), 1, 1), 3);
        QCOMPARE(step(QStringLiteral("a😀b"), 3, -1), 1);
        QCOMPARE(step(QStringLiteral("a👍🏽b"), 1, 1), 5);
        QCOMPARE(step(QStringLiteral("a👍🏽b"), 5, -1), 1);
        QCOMPARE(step(QStringLiteral("a👨‍👩‍👧b"), 1, 1), 9);
        QCOMPARE(step(QStringLiteral("a👨‍👩‍👧b"), 9, -1), 1);
        QCOMPARE(step(QStringLiteral("a🇺🇸b"), 1, 1), 5);
        QCOMPARE(step(QStringLiteral("a1\u20e3b"), 1, 1), 3);
        QCOMPARE(step(QStringLiteral("ae\u0301b"), 1, 1), 3);

        // Document limits and paragraph separators are handled explicitly.
        QCOMPARE(step(QStringLiteral("a😀b"), 0, -1), 0);
        QCOMPARE(step(QStringLiteral("a😀b"), 4, 1), 4);
        QCOMPARE(step(QStringLiteral("ab\ncd"), 2, 1), 3);
        QCOMPARE(step(QStringLiteral("ab\ncd"), 3, -1), 2);
        QCOMPARE(step(QStringLiteral("ab\ncd"), 5, 1), 5);
        QCOMPARE(step(QStringLiteral("😀\nb"), 2, 1), 3);
        QCOMPARE(step(QStringLiteral("😀\nb"), 3, -1), 2);
    }

    void savesAndOpensFromFooterButtons() {
        const QString mainQmlPath = QFINDTESTDATA("../src/Main.qml");
        QVERIFY(!mainQmlPath.isEmpty());

        // A vault without the seeded Welcome page: first-run auto-open must
        // not replace the blank untitled document this test saves from.
        QTemporaryDir vaultDir;
        QVERIFY(vaultDir.isValid());
        writeFile(vaultDir.filePath(QStringLiteral("Other.md")), "other");
        qputenv("NOTESMAX_VAULT_DIR", vaultDir.path().toUtf8());
        const auto restoreVaultEnv = qScopeGuard([] { qunsetenv("NOTESMAX_VAULT_DIR"); });

        Backend backend;
        QQmlEngine engine;
        engine.rootContext()->setContextProperty(QStringLiteral("backend"), &backend);
        QQmlComponent component(&engine, QUrl::fromLocalFile(mainQmlPath));
        QVERIFY2(component.isReady(), qPrintable(component.errorString()));
        QScopedPointer<QObject> window(component.create());
        QVERIFY2(window, qPrintable(component.errorString()));

        QVERIFY(window->findChild<QObject *>(QStringLiteral("sourceEditor")));
        QObject *previewView = window->findChild<QObject *>(QStringLiteral("previewView"));
        QVERIFY(previewView);
        QVERIFY(!previewView->property("visible").toBool());

        QObject *saveButton = window->findChild<QObject *>(QStringLiteral("saveButton"));
        QObject *openButton = window->findChild<QObject *>(QStringLiteral("openButton"));
        QVERIFY(saveButton);
        QVERIFY(openButton);

        QSignalSpy saveDialogSpy(&backend, &Backend::saveDialogRequested);
        QVERIFY(QMetaObject::invokeMethod(saveButton, "clicked"));
        QCOMPARE(saveDialogSpy.count(), 1);

        QSignalSpy openDialogSpy(&backend, &Backend::openDialogRequested);
        QVERIFY(QMetaObject::invokeMethod(openButton, "clicked"));
        QCOMPARE(openDialogSpy.count(), 1);
    }

    void portalFilePickerOpensSavesAndClosesOnDestroy() {
        if (QStandardPaths::findExecutable(QStringLiteral("dbus-daemon")).isEmpty())
            QSKIP("needs dbus-daemon for a private bus");

        QProcess daemon;
        daemon.start(QStringLiteral("dbus-daemon"),
                     {QStringLiteral("--session"), QStringLiteral("--print-address"),
                      QStringLiteral("--nofork")});
        QVERIFY(daemon.waitForReadyRead(5000));
        const QString address = QString::fromUtf8(daemon.readLine()).trimmed();
        QDBusConnection serviceBus =
            QDBusConnection::connectToBus(address, QStringLiteral("notesmax-portal-service"));
        QDBusConnection clientBus =
            QDBusConnection::connectToBus(address, QStringLiteral("notesmax-portal-client"));
        const auto cleanup = qScopeGuard([&] {
            QDBusConnection::disconnectFromBus(QStringLiteral("notesmax-portal-client"));
            QDBusConnection::disconnectFromBus(QStringLiteral("notesmax-portal-service"));
            daemon.kill();
            daemon.waitForFinished();
        });
        QVERIFY(serviceBus.isConnected() && clientBus.isConnected());
        QVERIFY(serviceBus.registerService(QStringLiteral("org.freedesktop.portal.Desktop")));

        FakePortalRequest request;
        FakePortalChooser chooser(serviceBus, clientBus.baseService(), &request);
        QVERIFY(serviceBus.registerObject(QStringLiteral("/org/freedesktop/portal/desktop"),
                                          &chooser, QDBusConnection::ExportAllSlots));

        const QByteArray expectedHome = QDir::homePath().toUtf8() + '\0';
        QTemporaryDir dir;
        QVERIFY(dir.isValid());
        const QString chosenOpen = dir.filePath(QStringLiteral("opened.md"));
        const QString chosenSave = dir.filePath(QStringLiteral("saved.md"));

        {
            PortalFilePicker picker(nullptr, clientBus);
            QSignalSpy openSpy(&picker, &PortalFilePicker::openSelected);
            QSignalSpy saveSpy(&picker, &PortalFilePicker::saveSelected);
            QSignalSpy cancelSpy(&picker, &PortalFilePicker::cancelled);
            QSignalSpy failSpy(&picker, &PortalFilePicker::failed);

            // Empty folder falls back to $HOME and passes modal/single/filters.
            picker.openFile(QString());
            QTRY_COMPARE(chooser.lastMethod, QStringLiteral("OpenFile"));
            QCOMPARE(chooser.lastTitle, QStringLiteral("Open File"));
            QCOMPARE(chooser.lastOptions.value(QStringLiteral("current_folder")).toByteArray(),
                     expectedHome);
            QCOMPARE(chooser.lastOptions.value(QStringLiteral("modal")).toBool(), true);
            QCOMPARE(chooser.lastOptions.value(QStringLiteral("multiple")).toBool(), false);
            QVERIFY(chooser.lastOptions.contains(QStringLiteral("filters")));
            QVERIFY(chooser.lastOptions.contains(QStringLiteral("current_filter")));
            chooser.respond(0, {{QStringLiteral("uris"),
                                 QStringList{QUrl::fromLocalFile(chosenOpen).toString()}}});
            QTRY_COMPARE(openSpy.count(), 1);
            QCOMPARE(openSpy.first().first().toUrl(), QUrl::fromLocalFile(chosenOpen));

            // Cancelling an open emits cancelled(false) without selecting a file.
            chooser.lastMethod.clear();
            picker.openFile(dir.path());
            QTRY_COMPARE(chooser.lastMethod, QStringLiteral("OpenFile"));
            QCOMPARE(chooser.lastOptions.value(QStringLiteral("current_folder")).toByteArray(),
                     dir.path().toUtf8() + '\0');
            chooser.respond(1);
            QTRY_COMPARE(cancelSpy.count(), 1);
            QCOMPARE(cancelSpy.last().first().toBool(), false);
            QCOMPARE(openSpy.count(), 1);

            // An empty URI list on success also counts as cancellation.
            chooser.lastMethod.clear();
            picker.openFile(dir.path());
            QTRY_COMPARE(chooser.lastMethod, QStringLiteral("OpenFile"));
            chooser.respond(0);
            QTRY_COMPARE(cancelSpy.count(), 2);
            QCOMPARE(cancelSpy.last().first().toBool(), false);

            // Save passes current_folder and current_name (with $HOME fallback for missing folders).
            chooser.lastMethod.clear();
            picker.saveFile(QUrl::fromLocalFile(dir.filePath(QStringLiteral("missing/draft.md"))));
            QTRY_COMPARE(chooser.lastMethod, QStringLiteral("SaveFile"));
            QCOMPARE(chooser.lastTitle, QStringLiteral("Save File"));
            QCOMPARE(chooser.lastOptions.value(QStringLiteral("current_folder")).toByteArray(),
                     expectedHome);
            QCOMPARE(chooser.lastOptions.value(QStringLiteral("current_name")).toString(),
                     QStringLiteral("draft.md"));
            chooser.respond(0, {{QStringLiteral("uris"),
                                 QStringList{QUrl::fromLocalFile(chosenSave).toString()}}});
            QTRY_COMPARE(saveSpy.count(), 1);
            QCOMPARE(saveSpy.first().first().toUrl(), QUrl::fromLocalFile(chosenSave));

            // Replacing a pending save with another save closes the old one without cancelling.
            chooser.lastMethod.clear();
            request.closed = false;
            picker.saveFile(QUrl::fromLocalFile(chosenSave));
            QTRY_COMPARE(chooser.lastMethod, QStringLiteral("SaveFile"));
            QCOMPARE(chooser.lastOptions.value(QStringLiteral("current_folder")).toByteArray(),
                     dir.path().toUtf8() + '\0');

            chooser.lastMethod.clear();
            picker.saveFile(QUrl::fromLocalFile(chosenSave));
            QCOMPARE(cancelSpy.count(), 2);
            QTRY_VERIFY(request.closed);
            QTRY_COMPARE(chooser.lastMethod, QStringLiteral("SaveFile"));

            // Replacing a pending save with an open closes it and emits cancelled(true).
            chooser.lastMethod.clear();
            request.closed = false;
            picker.openFile(dir.path());
            QCOMPARE(cancelSpy.count(), 3);
            QCOMPARE(cancelSpy.last().first().toBool(), true);
            QTRY_VERIFY(request.closed);
            QTRY_COMPARE(chooser.lastMethod, QStringLiteral("OpenFile"));
            chooser.respond(1);
            QTRY_COMPARE(cancelSpy.count(), 4);
            QCOMPARE(cancelSpy.last().first().toBool(), false);

            // Missing portal object emits failed(..., true) for a save without cancelled().
            serviceBus.unregisterObject(QStringLiteral("/org/freedesktop/portal/desktop"));
            picker.saveFile(QUrl::fromLocalFile(chosenSave));
            QTRY_COMPARE(failSpy.count(), 1);
            QCOMPARE(failSpy.last().at(0).toString(),
                     QStringLiteral("The desktop's file chooser (xdg-desktop-portal) is not available."));
            QCOMPARE(failSpy.last().at(1).toBool(), true);
            QCOMPARE(cancelSpy.count(), 4);

            // Re-register and leave a save request pending so destruction must close it.
            QVERIFY(serviceBus.registerObject(QStringLiteral("/org/freedesktop/portal/desktop"),
                                              &chooser, QDBusConnection::ExportAllSlots));
            chooser.lastMethod.clear();
            request.closed = false;
            picker.saveFile(QUrl::fromLocalFile(chosenSave));
            QTRY_COMPARE(chooser.lastMethod, QStringLiteral("SaveFile"));
        }
        QTRY_VERIFY(request.closed);
    }

    void wiresPortalFilePickerSignalsInMainWindow() {
        QTemporaryDir dir;
        QVERIFY(dir.isValid());
        const QString openPath = dir.filePath(QStringLiteral("note.md"));
        const QString savePath = dir.filePath(QStringLiteral("out.md"));
        writeFile(openPath, "from portal");

        const QString mainQmlPath = QFINDTESTDATA("../src/Main.qml");
        QVERIFY(!mainQmlPath.isEmpty());

        Backend backend;
        PortalFilePicker filePicker(nullptr, QDBusConnection(QStringLiteral("disconnected-test")));
        QQmlEngine engine;
        engine.rootContext()->setContextProperty(QStringLiteral("backend"), &backend);
        engine.rootContext()->setContextProperty(QStringLiteral("filePicker"), &filePicker);
        QQmlComponent component(&engine, QUrl::fromLocalFile(mainQmlPath));
        QVERIFY2(component.isReady(), qPrintable(component.errorString()));
        QScopedPointer<QObject> window(component.create());
        QVERIFY2(window, qPrintable(component.errorString()));

        // Selecting a file to open loads it and sets suggestedOpenDirectory.
        emit filePicker.openSelected(QUrl::fromLocalFile(openPath));
        QCOMPARE(backend.documentText(), QStringLiteral("from portal"));
        QCOMPARE(backend.suggestedOpenDirectory(), dir.path());

        // Selecting a file to save writes it.
        emit filePicker.saveSelected(QUrl::fromLocalFile(savePath));
        QCOMPARE(readFile(savePath), QByteArray("from portal"));

        // Cancelling or failing an open leaves pending save state untouched.
        window->setProperty("pendingAction", QStringLiteral("close"));
        window->setProperty("awaitingPendingSave", true);
        emit filePicker.cancelled(false);
        QCOMPARE(window->property("pendingAction").toString(), QStringLiteral("close"));
        QVERIFY(window->property("awaitingPendingSave").toBool());

        emit filePicker.failed(QStringLiteral("open failed"), false);
        QCOMPARE(window->property("pendingAction").toString(), QStringLiteral("close"));
        QVERIFY(window->property("awaitingPendingSave").toBool());
        QCOMPARE(backend.status(), QStringLiteral("open failed"));

        // Cancelling or failing a save clears pending close/open state and reports errors.
        emit filePicker.cancelled(true);
        QCOMPARE(window->property("pendingAction").toString(), QString());
        QVERIFY(!window->property("awaitingPendingSave").toBool());

        window->setProperty("pendingAction", QStringLiteral("close"));
        window->setProperty("awaitingPendingSave", true);
        emit filePicker.failed(QStringLiteral("portal unavailable"), true);
        QCOMPARE(window->property("pendingAction").toString(), QString());
        QVERIFY(!window->property("awaitingPendingSave").toBool());
        QCOMPARE(backend.status(), QStringLiteral("portal unavailable"));
    }

    void copiesRenderedHtml() {
        const QString mainQmlPath = QFINDTESTDATA("../src/Main.qml");
        QVERIFY(!mainQmlPath.isEmpty());

        Backend backend;
        QQmlEngine engine;
        engine.rootContext()->setContextProperty(QStringLiteral("backend"), &backend);
        QQmlComponent component(&engine, QUrl::fromLocalFile(mainQmlPath));
        QVERIFY2(component.isReady(), qPrintable(component.errorString()));
        QScopedPointer<QObject> window(component.create());
        QVERIFY2(window, qPrintable(component.errorString()));

        QObject *editor = window->findChild<QObject *>(QStringLiteral("sourceEditor"));
        QVERIFY(editor);
        editor->setProperty("text", QStringLiteral("# Title\n\nFirst **bold**.\n\nSecond."));
        backend.copyAsHtml();

        const QMimeData *mimeData = QGuiApplication::clipboard()->mimeData();
        QVERIFY(mimeData);
        QVERIFY(mimeData->hasHtml());
        const QString html = mimeData->html();
        QVERIFY(html.contains(QStringLiteral("<h1>")));
        QVERIFY(html.contains(QStringLiteral("<p>First ")));
        QVERIFY(html.contains(QStringLiteral("<body>")));
        QVERIFY(html.contains(QStringLiteral("font-weight:700;\">bold</span>")));
        QVERIFY(!html.contains(QStringLiteral("font-family")));
        QVERIFY(!html.contains(QStringLiteral("margin")));
        QCOMPARE(mimeData->text(), QStringLiteral("Title\nFirst bold.\nSecond."));
    }

    void flashesScrollBarOnlyWhenPaging() {
        const QString mainQmlPath = QFINDTESTDATA("../src/Main.qml");
        QVERIFY(!mainQmlPath.isEmpty());

        Backend backend;
        QQmlEngine engine;
        engine.rootContext()->setContextProperty(QStringLiteral("backend"), &backend);
        QQmlComponent component(&engine, QUrl::fromLocalFile(mainQmlPath));
        QVERIFY2(component.isReady(), qPrintable(component.errorString()));
        QScopedPointer<QObject> object(component.create());
        QVERIFY2(object, qPrintable(component.errorString()));
        auto *window = qobject_cast<QQuickWindow *>(object.data());
        QVERIFY(window);
        window->show();
        QVERIFY(QTest::qWaitForWindowExposed(window));

        QObject *editor = window->findChild<QObject *>(QStringLiteral("sourceEditor"));
        QObject *linger = window->findChild<QObject *>(QStringLiteral("scrollLinger"));
        QVERIFY(editor);
        QVERIFY(linger);

        QStringList lines;
        for (int i = 0; i < 300; ++i)
            lines << QStringLiteral("line %1").arg(i);
        editor->setProperty("text", lines.join(QLatin1Char('\n')));
        QVERIFY(QMetaObject::invokeMethod(editor, "forceActiveFocus"));
        QTRY_VERIFY(editor->property("activeFocus").toBool());

        // Writing past the bottom edge scrolls along, but leaves the bar hidden.
        editor->setProperty("cursorPosition", editor->property("length").toInt());
        QVERIFY(!linger->property("running").toBool());

        QTest::keyClick(window, Qt::Key_PageUp);
        QVERIFY(linger->property("running").toBool());

        QMetaObject::invokeMethod(linger, "stop");
        QTest::keyClick(window, Qt::Key_Home, Qt::ControlModifier);
        QVERIFY(linger->property("running").toBool());
        QCOMPARE(editor->property("cursorPosition").toInt(), 0);
    }

    void breaksLinesOnReturn() {
        const QString mainQmlPath = QFINDTESTDATA("../src/Main.qml");
        QVERIFY(!mainQmlPath.isEmpty());

        Backend backend;
        QQmlEngine engine;
        engine.rootContext()->setContextProperty(QStringLiteral("backend"), &backend);
        QQmlComponent component(&engine, QUrl::fromLocalFile(mainQmlPath));
        QVERIFY2(component.isReady(), qPrintable(component.errorString()));
        QScopedPointer<QObject> object(component.create());
        QVERIFY2(object, qPrintable(component.errorString()));

        auto *window = qobject_cast<QQuickWindow *>(object.data());
        QVERIFY(window);
        window->show();
        QVERIFY(QTest::qWaitForWindowExposed(window));

        QObject *editor = window->findChild<QObject *>(QStringLiteral("sourceEditor"));
        QVERIFY(editor);
        QMetaObject::invokeMethod(editor, "forceActiveFocus");
        QVERIFY(editor->property("activeFocus").toBool());

        auto text = [&] { return editor->property("text").toString(); };
        auto load = [&](const QString &content, int position) {
            editor->setProperty("text", content);
            editor->setProperty("cursorPosition", position);
        };
        auto returnKey = [&] { QTest::keyClick(window, Qt::Key_Return); };

        // Ending a paragraph leaves the blank line that separates it from the
        // next one.
        load(QStringLiteral("one\n\ntwo"), 8);
        returnKey();
        QCOMPARE(text(), QStringLiteral("one\n\ntwo\n\n"));

        // On a line that is already blank there is nothing to separate from,
        // so Return is worth one line, not two.
        load(QStringLiteral("one\n\ntwo"), 4);
        returnKey();
        QCOMPARE(text(), QStringLiteral("one\n\n\ntwo"));
        returnKey();
        QCOMPARE(text(), QStringLiteral("one\n\n\n\ntwo"));

        // An empty document is a blank line too.
        load(QString(), 0);
        returnKey();
        QCOMPARE(text(), QStringLiteral("\n"));

        // Whitespace left behind on a line still reads as blank.
        load(QStringLiteral("one\n  \ntwo"), 5);
        returnKey();
        QCOMPARE(text(), QStringLiteral("one\n \n \ntwo"));

        // A selection dragged right to left leaves the caret on the blank line
        // it began on, but the break lands on the line it leaves behind.
        load(QStringLiteral("one\n\ntwo"), 7);
        QMetaObject::invokeMethod(editor, "moveCursorSelection", Q_ARG(int, 4));
        returnKey();
        QCOMPARE(text(), QStringLiteral("one\n\n\no"));

        // A list carries its marker down, and an item left empty drops the
        // marker to end the list.
        load(QStringLiteral("- item"), 6);
        returnKey();
        QCOMPARE(text(), QStringLiteral("- item\n- "));
        returnKey();
        QCOMPARE(text(), QStringLiteral("- item\n\n"));

        // Selecting an item's text right-to-left and pressing Return removes
        // the selection along with the now-empty marker.
        load(QStringLiteral("- item"), 6);
        QMetaObject::invokeMethod(editor, "moveCursorSelection", Q_ARG(int, 2));
        returnKey();
        QCOMPARE(text(), QStringLiteral("\n"));

        // Selecting across lines from a list item acts on the selection's
        // start rather than the caret's line: emptying it leaves the list,
        // while keeping text continues it.
        load(QStringLiteral("- item\nsecond"), 2);
        QMetaObject::invokeMethod(editor, "moveCursorSelection", Q_ARG(int, 13));
        returnKey();
        QCOMPARE(text(), QStringLiteral("\n"));
        load(QStringLiteral("- item\nsecond"), 4);
        QMetaObject::invokeMethod(editor, "moveCursorSelection", Q_ARG(int, 13));
        returnKey();
        QCOMPARE(text(), QStringLiteral("- it\n- "));

        // Inside a code fence every line is its own, blank ones included.
        load(QStringLiteral("```\ncode\n```"), 8);
        returnKey();
        QCOMPARE(text(), QStringLiteral("```\ncode\n\n```"));
        returnKey();
        QCOMPARE(text(), QStringLiteral("```\ncode\n\n\n```"));

        // A four-backtick opening fence is only inside code past all four
        // backticks, not after the third.
        load(QStringLiteral("````md\ncode\n````"), 0);
        QVERIFY(!backend.insideFence(3));
        QVERIFY(backend.insideFence(4));
        // Out-of-range positions clamp to the document bounds cleanly.
        QVERIFY(!backend.insideFence(-5));
        QVERIFY(!backend.insideFence(999));
        QVERIFY(backend.emphasisSpanAt(-5, QStringLiteral("**")).isEmpty());
        QVERIFY(backend.linkUrlAt(999).isEmpty());
    }

    void fallsBackFromNonPositiveWindowGeometry() {
        QSettings settings;
        settings.setValue(QStringLiteral("window/width"), 0);
        settings.setValue(QStringLiteral("window/height"), -10);
        const auto cleanup = qScopeGuard([&settings] {
            settings.remove(QStringLiteral("window/width"));
            settings.remove(QStringLiteral("window/height"));
        });

        Backend backend;
        const QVariantMap geometry = backend.windowGeometry();
        QCOMPARE(geometry.value(QStringLiteral("width")).toInt(), 1280);
        QCOMPARE(geometry.value(QStringLiteral("height")).toInt(), 820);
    }

    void keepsWindowedGeometryWhenClosedFromFullscreen() {
        const QString mainQmlPath = QFINDTESTDATA("../src/Main.qml");
        QVERIFY(!mainQmlPath.isEmpty());

        QSettings settings;
        const auto cleanup = qScopeGuard([&settings] {
            settings.remove(QStringLiteral("window/x"));
            settings.remove(QStringLiteral("window/y"));
            settings.remove(QStringLiteral("window/width"));
            settings.remove(QStringLiteral("window/height"));
            settings.remove(QStringLiteral("window/maximized"));
        });

        Backend backend;
        backend.saveWindowGeometry(50, 60, 900, 650, false);

        {
            QQmlEngine engine;
            engine.rootContext()->setContextProperty(QStringLiteral("backend"), &backend);
            QQmlComponent component(&engine, QUrl::fromLocalFile(mainQmlPath));
            QVERIFY2(component.isReady(), qPrintable(component.errorString()));
            QScopedPointer<QObject> object(component.create());
            auto *window = qobject_cast<QQuickWindow *>(object.data());
            QVERIFY(window);
            window->setVisibility(QWindow::FullScreen);
            window->resize(1920, 1080);
            // Closing a window hides it before destruction; visibility is
            // Hidden by the time Component.onDestruction runs.
            window->hide();
            QCOMPARE(window->visibility(), QWindow::Hidden);
        }

        const QVariantMap saved = backend.windowGeometry();
        QCOMPARE(saved.value(QStringLiteral("width")).toInt(), 900);
        QCOMPARE(saved.value(QStringLiteral("height")).toInt(), 650);
        QCOMPARE(saved.value(QStringLiteral("maximized")).toBool(), false);
    }

    void nestsListItemsOnTab() {
        const QString mainQmlPath = QFINDTESTDATA("../src/Main.qml");
        QVERIFY(!mainQmlPath.isEmpty());

        Backend backend;
        QQmlEngine engine;
        engine.rootContext()->setContextProperty(QStringLiteral("backend"), &backend);
        QQmlComponent component(&engine, QUrl::fromLocalFile(mainQmlPath));
        QVERIFY2(component.isReady(), qPrintable(component.errorString()));
        QScopedPointer<QObject> object(component.create());
        QVERIFY2(object, qPrintable(component.errorString()));

        auto *window = qobject_cast<QQuickWindow *>(object.data());
        QVERIFY(window);
        window->show();
        QVERIFY(QTest::qWaitForWindowExposed(window));

        QObject *editor = window->findChild<QObject *>(QStringLiteral("sourceEditor"));
        QVERIFY(editor);
        QMetaObject::invokeMethod(editor, "forceActiveFocus");
        QVERIFY(editor->property("activeFocus").toBool());

        auto text = [&] { return editor->property("text").toString(); };
        auto caret = [&] { return editor->property("cursorPosition").toInt(); };
        auto load = [&](const QString &content, int position) {
            editor->setProperty("text", content);
            editor->setProperty("cursorPosition", position);
        };
        auto tabKey = [&] { QTest::keyClick(window, Qt::Key_Tab); };
        auto backtabKey = [&] { QTest::keyClick(window, Qt::Key_Backtab, Qt::ShiftModifier); };

        auto selection = [&] {
            return QStringLiteral("%1-%2@%3").arg(editor->property("selectionStart").toInt())
                                             .arg(editor->property("selectionEnd").toInt())
                                             .arg(caret());
        };

        // An item nests four spaces under the item above, the caret rides
        // along, and Shift+Tab puts it back.
        load(QStringLiteral("- one\n- two"), 11);
        tabKey();
        QCOMPARE(text(), QStringLiteral("- one\n    - two"));
        QCOMPARE(caret(), 15);
        backtabKey();
        QCOMPARE(text(), QStringLiteral("- one\n- two"));
        QCOMPARE(caret(), 11);

        // One undo takes a nesting back.
        tabKey();
        QMetaObject::invokeMethod(editor, "undo");
        QCOMPARE(text(), QStringLiteral("- one\n- two"));

        // Return carries an item's indentation onto the next as it is.
        load(QStringLiteral("\u00a0- a"), 4);
        QTest::keyClick(window, Qt::Key_Return);
        QCOMPARE(backend.documentText(), QStringLiteral("\u00a0- a\n\u00a0- "));

        // A line separator starts a line as a newline does, and stays one.
        load(QStringLiteral("- a\u2028- b"), 0);
        QMetaObject::invokeMethod(editor, "selectAll");
        tabKey();
        QCOMPARE(backend.documentText(), QStringLiteral("    - a\u2028    - b"));

        // The same step nests under ordered markers, the empty one Return
        // leaves included, and Shift+Tab steps back out one level.
        load(QStringLiteral("1. one"), 6);
        QTest::keyClick(window, Qt::Key_Return);
        tabKey();
        QCOMPARE(text(), QStringLiteral("1. one\n    2. "));
        load(QStringLiteral("10. a\n- b"), 9);
        tabKey();
        QCOMPARE(text(), QStringLiteral("10. a\n    - b"));
        load(QStringLiteral("1. a\n    - b\n        - c"), 24);
        backtabKey();
        QCOMPARE(text(), QStringLiteral("1. a\n    - b\n    - c"));

        // The first item nests all the same, an outermost one has nowhere to
        // go, and a tab-indented one comes out like a spaced one.
        load(QStringLiteral("- a"), 3);
        tabKey();
        QCOMPARE(text(), QStringLiteral("    - a"));
        backtabKey();
        backtabKey();
        QCOMPARE(text(), QStringLiteral("- a"));
        load(QStringLiteral("- a\n\t- b"), 8);
        backtabKey();
        QCOMPARE(text(), QStringLiteral("- a\n- b"));

        // A selection moves the items it touches together, keeping their
        // depth and its own direction, but not a line it only reaches the
        // start of.
        load(QStringLiteral("- a\n- b\n    - c\n- d"), 16);
        QMetaObject::invokeMethod(editor, "moveCursorSelection", Q_ARG(int, 4));
        tabKey();
        QCOMPARE(text(), QStringLiteral("- a\n    - b\n        - c\n- d"));
        QCOMPARE(selection(), QStringLiteral("8-24@8"));

        // Shift+Tab lifts every line by one step, no further than the
        // shallowest line goes, so the nesting within the selection is kept.
        load(QStringLiteral("- a\n  - b\n    - c"), 6);
        QMetaObject::invokeMethod(editor, "moveCursorSelection", Q_ARG(int, 17));
        backtabKey();
        QCOMPARE(text(), QStringLiteral("- a\n- b\n  - c"));
        load(QStringLiteral("- a\n    - b\n  - c"), 6);
        QMetaObject::invokeMethod(editor, "moveCursorSelection", Q_ARG(int, 17));
        backtabKey();
        QCOMPARE(text(), QStringLiteral("- a\n  - b\n- c"));
        load(QStringLiteral("    - a\n    - b"), 0);
        QMetaObject::invokeMethod(editor, "moveCursorSelection", Q_ARG(int, 10));
        backtabKey();
        QCOMPARE(text(), QStringLiteral("- a\n- b"));
        QCOMPARE(selection(), QStringLiteral("0-4@4"));
        load(QStringLiteral("- a\n \t- b\n    - c"), 4);
        QMetaObject::invokeMethod(editor, "moveCursorSelection", Q_ARG(int, 15));
        backtabKey();
        QCOMPARE(text(), QStringLiteral("- a\n- b\n- c"));

        // Indented continuation lines move with their item, but a paragraph
        // at the margin is no item, so Tab leaves the list alone.
        load(QStringLiteral("- a\n- b\n  more"), 4);
        QMetaObject::invokeMethod(editor, "moveCursorSelection", Q_ARG(int, 14));
        tabKey();
        QCOMPARE(text(), QStringLiteral("- a\n    - b\n      more"));
        load(QStringLiteral("- a\n- b\n\nParagraph"), 4);
        QMetaObject::invokeMethod(editor, "moveCursorSelection", Q_ARG(int, 18));
        tabKey();
        QVERIFY(!text().contains(QStringLiteral("    ")));

        // A fence indented under an item moves with it, but one that starts
        // the selection, or a selection running from a list into a code
        // fence, is left alone.
        load(QStringLiteral("- a\n- b\n  ```\n  code\n  ```"), 4);
        QMetaObject::invokeMethod(editor, "moveCursorSelection", Q_ARG(int, 26));
        tabKey();
        QCOMPARE(text(), QStringLiteral("- a\n    - b\n      ```\n      code\n      ```"));
        load(QStringLiteral("  ```\n  - x\n  ```"), 0);
        QMetaObject::invokeMethod(editor, "moveCursorSelection", Q_ARG(int, 17));
        tabKey();
        QVERIFY(!text().contains(QStringLiteral("    ")));
        load(QStringLiteral("- a\n  ```\n  - x\n  ```"), 0);
        QMetaObject::invokeMethod(editor, "moveCursorSelection", Q_ARG(int, 14));
        tabKey();
        QVERIFY(!text().contains(QStringLiteral("    ")));

        // Outside a list, on a rule, and inside a code fence, Tab types a tab.
        load(QStringLiteral("plain"), 5);
        tabKey();
        QCOMPARE(text(), QStringLiteral("plain\t"));
        load(QStringLiteral("\n- a"), 0);
        tabKey();
        QCOMPARE(text(), QStringLiteral("\t\n- a"));
        load(QStringLiteral("- a\n* * *"), 9);
        tabKey();
        QCOMPARE(text(), QStringLiteral("- a\n* * *\t"));
        load(QStringLiteral("```\n- a\n```"), 7);
        tabKey();
        QCOMPARE(text(), QStringLiteral("```\n- a\t\n```"));
    }

    void closesParagraphBreaksOnBackspace() {
        const QString mainQmlPath = QFINDTESTDATA("../src/Main.qml");
        QVERIFY(!mainQmlPath.isEmpty());

        Backend backend;
        QQmlEngine engine;
        engine.rootContext()->setContextProperty(QStringLiteral("backend"), &backend);
        QQmlComponent component(&engine, QUrl::fromLocalFile(mainQmlPath));
        QVERIFY2(component.isReady(), qPrintable(component.errorString()));
        QScopedPointer<QObject> object(component.create());
        QVERIFY2(object, qPrintable(component.errorString()));

        auto *window = qobject_cast<QQuickWindow *>(object.data());
        QVERIFY(window);
        window->show();
        QVERIFY(QTest::qWaitForWindowExposed(window));

        QObject *editor = window->findChild<QObject *>(QStringLiteral("sourceEditor"));
        QVERIFY(editor);
        QMetaObject::invokeMethod(editor, "forceActiveFocus");
        QVERIFY(editor->property("activeFocus").toBool());

        auto text = [&] { return editor->property("text").toString(); };
        auto caret = [&] { return editor->property("cursorPosition").toInt(); };
        auto load = [&](const QString &content, int position) {
            editor->setProperty("text", content);
            editor->setProperty("cursorPosition", position);
        };
        auto returnKey = [&] { QTest::keyClick(window, Qt::Key_Return); };
        auto backspaceKey = [&] { QTest::keyClick(window, Qt::Key_Backspace); };

        // Backspace at the head of a paragraph closes the whole break above
        // it, so the two paragraphs join in one press rather than two, and
        // the caret lands where they meet.
        load(QStringLiteral("one\n\ntwo"), 5);
        backspaceKey();
        QCOMPARE(text(), QStringLiteral("onetwo"));
        QCOMPARE(caret(), 3);

        // Ending a paragraph writes both breaks at once, and one Backspace
        // takes both back. A Return on the blank line of "one\n\n\ntwo" can
        // leave this very document with the caret in this very place, so it
        // is not provenance that decides here: it is that the gap is left
        // standing either way, and this is much the commoner press.
        load(QStringLiteral("one\n\ntwo"), 3);
        returnKey();
        QCOMPARE(text(), QStringLiteral("one\n\n\n\ntwo"));
        backspaceKey();
        QCOMPARE(text(), QStringLiteral("one\n\ntwo"));
        QCOMPARE(caret(), 3);

        // Which is what a Return inside a wide gap costs: the same rule reads
        // this as the paragraph-ending press it cannot be told apart from, so
        // the writer gets back one blank line fewer than they had. The gap
        // still separates the paragraphs, and one more Return returns it.
        load(QStringLiteral("one\n\n\n\ntwo"), 4);
        returnKey();
        QCOMPARE(text(), QStringLiteral("one\n\n\n\n\ntwo"));
        backspaceKey();
        QCOMPARE(text(), QStringLiteral("one\n\n\ntwo"));
        QCOMPARE(caret(), 3);

        // Return on a blank line writes a single break, so Backspace must
        // take back a single break too. Closing the pair behind the caret
        // would swallow the separator that was there beforehand and leave
        // the two paragraphs with nothing between them.
        load(QStringLiteral("one\n\ntwo"), 4);
        returnKey();
        QCOMPARE(text(), QStringLiteral("one\n\n\ntwo"));
        backspaceKey();
        QCOMPARE(text(), QStringLiteral("one\n\ntwo"));

        // The same holds however far the gap has grown: each Return is worth
        // one Backspace.
        load(QStringLiteral("one\n\ntwo"), 4);
        returnKey();
        returnKey();
        QCOMPARE(text(), QStringLiteral("one\n\n\n\ntwo"));
        backspaceKey();
        backspaceKey();
        QCOMPARE(text(), QStringLiteral("one\n\ntwo"));

        // A line with nothing but spaces on it is a blank line, and Return
        // above one writes a single break there too.
        load(QStringLiteral("one\n  \ntwo"), 4);
        returnKey();
        QCOMPARE(text(), QStringLiteral("one\n\n  \ntwo"));
        backspaceKey();
        QCOMPARE(text(), QStringLiteral("one\n  \ntwo"));

        // On the blank line a document ends with, the two Returns leave the
        // same text behind and no reading of it says which was pressed.
        // Backspace takes one break, because taking two would carry off the
        // line the document already ended with.
        load(QStringLiteral("one\n"), 4);
        returnKey();
        QCOMPARE(text(), QStringLiteral("one\n\n"));
        backspaceKey();
        QCOMPARE(text(), QStringLiteral("one\n"));

        // Which costs the paragraph that ends a document a second press,
        // and that is the whole of what it costs: nothing is lost on the
        // way through.
        load(QStringLiteral("one\n\ntwo"), 8);
        returnKey();
        QCOMPARE(text(), QStringLiteral("one\n\ntwo\n\n"));
        backspaceKey();
        QCOMPARE(text(), QStringLiteral("one\n\ntwo\n"));
        backspaceKey();
        QCOMPARE(text(), QStringLiteral("one\n\ntwo"));

        // An empty document is a blank line, so it takes two Returns to open
        // a gap and two Backspaces to close it again.
        load(QString(), 0);
        returnKey();
        returnKey();
        QCOMPARE(text(), QStringLiteral("\n\n"));
        backspaceKey();
        QCOMPARE(text(), QStringLiteral("\n"));
        backspaceKey();
        QCOMPARE(text(), QString());

        // A document holding nothing but spaces is a blank line as well, and
        // the spaces are text: they must still be there at the end of it.
        load(QStringLiteral("   "), 3);
        returnKey();
        returnKey();
        QCOMPARE(text(), QStringLiteral("   \n\n"));
        backspaceKey();
        backspaceKey();
        QCOMPARE(text(), QStringLiteral("   "));

        // Return at the very head of a document writes both breaks, since
        // the paragraph below it is not blank, and one Backspace takes them.
        load(QStringLiteral("two"), 0);
        returnKey();
        QCOMPARE(text(), QStringLiteral("\n\ntwo"));
        backspaceKey();
        QCOMPARE(text(), QStringLiteral("two"));
        QCOMPARE(caret(), 0);

        // Spaces left on the line above a break do not make the break any
        // less of one: Return between them and the paragraph below wrote
        // both of these, so Backspace still takes both.
        load(QStringLiteral("one\n  \n\ntwo"), 8);
        backspaceKey();
        QCOMPARE(text(), QStringLiteral("one\n  two"));
        QCOMPARE(caret(), 6);
    }

    void translatorFallsBackToEnglish() {
        QTemporaryDir dir;
        Translator translator(dir.path() + QStringLiteral("/language"), dir.path());
        QCOMPARE(translator.language(), QStringLiteral("en"));
        QVERIFY(translator.translate("Main", "Save").isNull());
    }

    void translatorFollowsTheLanguageFile() {
        QTemporaryDir dir;
        writeFile(dir.path() + QStringLiteral("/language"), "pt-BR\n");
        writeFile(dir.path() + QStringLiteral("/pt.json"), R"({"Save": "Guardar", "Open": "Abrir"})");
        writeFile(dir.path() + QStringLiteral("/pt-BR.json"), R"({"Save": "Salvar"})");

        Translator translator(dir.path() + QStringLiteral("/language"), dir.path());
        QCOMPARE(translator.language(), QStringLiteral("pt-BR"));
        QCOMPARE(translator.translate("Main", "Save"), QStringLiteral("Salvar"));
        QCOMPARE(translator.translate("Main", "Open"), QStringLiteral("Abrir"));
        QVERIFY(translator.translate("Main", "Quit").isNull());
    }

    void translatorPicksPluralForms() {
        QTemporaryDir dir;
        writeFile(dir.path() + QStringLiteral("/language"), "ru\n");
        writeFile(dir.path() + QStringLiteral("/en.json"), R"({"%n Words": {"one": "%n Word", "other": "%n Words"}})");
        writeFile(dir.path() + QStringLiteral("/ru.json"),
                  R"({"%n Words": {"one": "%n слово", "few": "%n слова", "many": "%n слов", "other": "%n слова"}})");

        Translator translator(dir.path() + QStringLiteral("/language"), dir.path());
        QCOMPARE(translator.translate("Main", "%n Words", nullptr, 21), QStringLiteral("%n слово"));
        QCOMPARE(translator.translate("Main", "%n Words", nullptr, 22), QStringLiteral("%n слова"));
        QCOMPARE(translator.translate("Main", "%n Words", nullptr, 25), QStringLiteral("%n слов"));
    }

    void translatorTakesEnglishPluralRulesForAnEnglishFallback() {
        // A counted string the catalog lacks shows its English forms, picked
        // by English rules: 21 is "one" in Russian, and 1 is "other" in Japanese.
        QTemporaryDir dir;
        writeFile(dir.path() + QStringLiteral("/en.json"), R"({"%n Words": {"one": "%n Word", "other": "%n Words"}})");
        writeFile(dir.path() + QStringLiteral("/ru.json"), R"({"Save": "Сохранить"})");
        writeFile(dir.path() + QStringLiteral("/ja.json"), R"({"Save": "保存"})");
        const auto restore = qScopeGuard([locale = QLocale(), direction = QGuiApplication::layoutDirection()] {
            QLocale::setDefault(locale);
            QGuiApplication::setLayoutDirection(direction);
        });

        writeFile(dir.path() + QStringLiteral("/language"), "ru\n");
        Translator russian(dir.path() + QStringLiteral("/language"), dir.path());
        QCOMPARE(russian.translate("Main", "%n Words", nullptr, 21), QStringLiteral("%n Words"));

        writeFile(dir.path() + QStringLiteral("/language"), "ja\n");
        Translator japanese(dir.path() + QStringLiteral("/language"), dir.path());
        QCOMPARE(japanese.translate("Main", "%n Words", nullptr, 1), QStringLiteral("%n Word"));
    }

    void translatorFollowsALanguageSwitch() {
        QTemporaryDir dir;
        const QString language = dir.path() + QStringLiteral("/language");
        // omarchy-language replaces the file, which drops it from a watch.
        const auto pick = [&](const QByteArray &code) {
            writeFile(dir.path() + QStringLiteral("/next"), code + "\n");
            QFile::remove(language);
            QVERIFY(QFile::rename(dir.path() + QStringLiteral("/next"), language));
        };
        pick("da");
        writeFile(dir.path() + QStringLiteral("/da.json"), R"({"Save": "Gem"})");
        writeFile(dir.path() + QStringLiteral("/ar.json"), R"({"Save": "حفظ"})");

        const auto restore = qScopeGuard([locale = QLocale(), direction = QGuiApplication::layoutDirection()] {
            QLocale::setDefault(locale);
            QGuiApplication::setLayoutDirection(direction);
        });
        Translator translator(language, dir.path());
        QCOMPARE(translator.translate("Main", "Save"), QStringLiteral("Gem"));

        pick("ar");
        QTRY_COMPARE(translator.language(), QStringLiteral("ar"));
        QCOMPARE(translator.translate("Main", "Save"), QStringLiteral("حفظ"));
        QCOMPARE(QGuiApplication::layoutDirection(), Qt::RightToLeft);

        pick("da");
        QTRY_COMPARE(translator.language(), QStringLiteral("da"));
        QCOMPARE(QGuiApplication::layoutDirection(), Qt::LeftToRight);
    }

    void englishCatalogMatchesTheSources() {
        // en.json is what translators work from: every text the sources
        // translate is in it, as itself or, when a count is passed, as its
        // English plural forms, and nothing else is.
        QStringList problems;
        const QMap<QString, bool> used = translatables(sourceFolder(), &problems);
        QVERIFY(used.value(QStringLiteral("%n Words")));
        const QJsonObject english = readCatalog(sourceFolder() + QStringLiteral("/i18n/en.json"), &problems);
        for (auto it = used.begin(); it != used.end(); ++it) {
            const QJsonValue value = english.value(it.key());
            if (value.isUndefined())
                problems << QStringLiteral("missing from en.json: ") + it.key();
            else if (it.value() && (value.toObject().keys() != QStringList{"one", "other"}
                                    || value.toObject().value("other").toString() != it.key()))
                problems << QStringLiteral("counted, so needs its one and other forms: ") + it.key();
            else if (!it.value() && value.toString() != it.key())
                problems << QStringLiteral("should be itself: ") + it.key();
        }
        for (const QString &key : english.keys())
            if (!used.contains(key))
                problems << QStringLiteral("in en.json but no source translates it: ") + key;
        QVERIFY2(problems.isEmpty(), qPrintable(problems.join(QLatin1Char('\n'))));
    }

    void catalogsMatchTheEnglishOne() {
        const QStringList problems = catalogProblems(sourceFolder() + QStringLiteral("/i18n"));
        QVERIFY2(problems.isEmpty(), qPrintable(problems.join(QLatin1Char('\n'))));
    }

    void catalogChecksCatchBrokenTranslations() {
        QTemporaryDir dir;
        writeFile(dir.filePath(QStringLiteral("en.json")),
                  R"({"Open %1": "Open %1", "&Cancel": "&Cancel", "&Discard": "&Discard", "&Save": "&Save",
                      "%n Words": {"one": "%n Word", "other": "%n Words"}})");
        writeFile(dir.filePath(QStringLiteral("pl.json")),
                  R"({"Open %1": "Otwórz", "%n Words": {"one": "%n słowo", "few": "%n słowa", "other": "%n słowa"}})");
        writeFile(dir.filePath(QStringLiteral("da.json")),
                  R"({"Open %1": "Åbn %1", "&Cancel": "&Annuller", "&Discard": "&Afvis", "&Save": "Gem"})");
        writeFile(dir.filePath(QStringLiteral("xx.json")), "{}");
        QStringList problems = catalogProblems(dir.path());
        problems.sort();
        QCOMPARE(problems, QStringList({QStringLiteral("da: &Discard: shares its access key"),
                                        QStringLiteral("da: &Save: needs an access key"),
                                        QStringLiteral("pl: %n Words: needs exactly the plural forms few, many, one, other"),
                                        QStringLiteral("pl: Open %1: has other placeholders than the English"),
                                        QStringLiteral("xx.json: not one of Omarchy's language codes")}));
    }

    void everyCatalogIsCompiledIn() {
        QFile resources(sourceFolder() + QStringLiteral("/resources.qrc"));
        QVERIFY(resources.open(QIODevice::ReadOnly));
        const QString listed = QString::fromUtf8(resources.readAll());
        QStringList left;
        for (const QString &name : QDir(sourceFolder() + QStringLiteral("/i18n"))
                 .entryList({QStringLiteral("*.json")}, QDir::Files))
            if (!listed.contains(QStringLiteral("<file>i18n/") + name + QStringLiteral("</file>")))
                left << name;
        QVERIFY2(left.isEmpty(), qPrintable(QStringLiteral("not in resources.qrc: ") + left.join(QStringLiteral(", "))));
    }

    void dialogButtonsTakeTheirAccessKeysFromTheTranslation() {
        QTemporaryDir dir;
        writeFile(dir.path() + QStringLiteral("/language"), "da\n");
        writeFile(dir.path() + QStringLiteral("/da.json"),
                  R"json({"&Cancel": "&Annuller", "&Discard": "&Kassér", "&Save": "Gem (&G)"})json");
        Translator translator(dir.path() + QStringLiteral("/language"), dir.path());
        QCoreApplication::installTranslator(&translator);
        const auto removeTranslator = qScopeGuard([&translator] {
            QCoreApplication::removeTranslator(&translator);
        });

        const QString dialogQmlPath = QFINDTESTDATA("../src/UnsavedChangesDialog.qml");
        QQmlEngine engine;
        QQmlComponent component(&engine);
        component.setData(R"QML(
            import QtQuick
            import QtQuick.Controls
            ApplicationWindow {
                width: 640
                height: 420
                visible: true
                UnsavedChangesDialog { objectName: "dialog"; containerWidth: 640; containerHeight: 420 }
            }
        )QML", QUrl::fromLocalFile(QFileInfo(dialogQmlPath).absolutePath() + QStringLiteral("/Harness.qml")));
        QScopedPointer<QObject> root(component.create());
        QVERIFY2(root, qPrintable(component.errorString()));
        auto *window = qobject_cast<QQuickWindow *>(root.data());
        QObject *dialog = root->findChild<QObject *>(QStringLiteral("dialog"));
        QVERIFY(window && dialog);

        QSignalSpy cancelSpy(dialog, SIGNAL(cancelRequested()));
        QSignalSpy discardSpy(dialog, SIGNAL(discardRequested()));
        QSignalSpy saveSpy(dialog, SIGNAL(saveRequested()));
        const auto press = [&](Qt::Key key) {
            QVERIFY(QMetaObject::invokeMethod(dialog, "open"));
            QTRY_VERIFY(dialog->property("opened").toBool());
            QTest::keyClick(window, key, Qt::AltModifier);
        };

        // The English keys are the translation's now.
        press(Qt::Key_C);
        QCOMPARE(cancelSpy.count(), 0);
        QTest::keyClick(window, Qt::Key_A, Qt::AltModifier);
        QTRY_COMPARE(cancelSpy.count(), 1);
        press(Qt::Key_K);
        QTRY_COMPARE(discardSpy.count(), 1);
        press(Qt::Key_G);
        QTRY_COMPARE(saveSpy.count(), 1);

        // The label shows without its marker, the key underlined.
        QQuickItem *save = nullptr;
        for (QQuickItem *item : root->findChildren<QQuickItem *>())
            if (item->property("mnemonicLabel").toString() == QStringLiteral("Gem (&G)"))
                save = item;
        QVERIFY(save);
        QCOMPARE(save->property("text").toString(), QStringLiteral("Gem (G)"));
        QCOMPARE(save->property("formattedText").toString(), QStringLiteral("Gem (<u>G</u>)"));
    }

    void unsavedChangesDialogPicksWithABareLetterOrAlt() {
        const QString dialogQmlPath = QFINDTESTDATA("../src/UnsavedChangesDialog.qml");
        QVERIFY(!dialogQmlPath.isEmpty());

        QQmlEngine engine;
        engine.addImportPath(QFileInfo(dialogQmlPath).absolutePath());
        QQmlComponent component(&engine);
        const QByteArray harness = R"QML(
            import QtQuick
            import QtQuick.Controls

            ApplicationWindow {
                width: 640
                height: 420
                visible: true

                UnsavedChangesDialog {
                    id: dialog
                    objectName: "unsavedChangesDialog"
                    containerWidth: parent.width
                    containerHeight: parent.height
                }
            }
        )QML";
        component.setData(harness, QUrl::fromLocalFile(
            QFileInfo(dialogQmlPath).absolutePath() + QStringLiteral("/ShortcutHarness.qml")));
        QVERIFY2(component.isReady(), qPrintable(component.errorString()));
        QScopedPointer<QObject> root(component.create());
        QVERIFY2(root, qPrintable(component.errorString()));

        auto *window = qobject_cast<QQuickWindow *>(root.data());
        QVERIFY(window);
        QObject *dialog = root->findChild<QObject *>(QStringLiteral("unsavedChangesDialog"));
        QVERIFY(dialog);

        QSignalSpy cancelSpy(dialog, SIGNAL(cancelRequested()));
        QSignalSpy discardSpy(dialog, SIGNAL(discardRequested()));
        QSignalSpy saveSpy(dialog, SIGNAL(saveRequested()));

        // There is nothing to type into, so the bare letter picks, and Alt
        // with it still does. A Ctrl chord is not the button's key.
        QVERIFY(QMetaObject::invokeMethod(dialog, "open"));
        QTRY_VERIFY(dialog->property("opened").toBool());
        QTest::keyClick(window, Qt::Key_C, Qt::ControlModifier);
        QCOMPARE(cancelSpy.count(), 0);
        QVERIFY(dialog->property("opened").toBool());

        const auto pick = [&](Qt::Key key, Qt::KeyboardModifiers modifiers, QSignalSpy &spy) {
            const int before = spy.count();
            QVERIFY(QMetaObject::invokeMethod(dialog, "open"));
            QTRY_VERIFY(dialog->property("opened").toBool());
            QTest::keyClick(window, key, modifiers);
            QTRY_COMPARE(spy.count(), before + 1);
            QVERIFY(!dialog->property("opened").toBool());
        };
        pick(Qt::Key_C, Qt::NoModifier, cancelSpy);
        pick(Qt::Key_D, Qt::NoModifier, discardSpy);
        pick(Qt::Key_S, Qt::NoModifier, saveSpy);
        pick(Qt::Key_C, Qt::AltModifier, cancelSpy);
        pick(Qt::Key_D, Qt::AltModifier, discardSpy);
        pick(Qt::Key_S, Qt::AltModifier, saveSpy);
        if (QTest::currentTestFailed())
            return;

        // With the dialog closed, the keys are inert.
        QTest::keyClick(window, Qt::Key_C);
        QTest::keyClick(window, Qt::Key_D);
        QTest::keyClick(window, Qt::Key_S);
        QTest::keyClick(window, Qt::Key_C, Qt::AltModifier);
        QTest::keyClick(window, Qt::Key_D, Qt::AltModifier);
        QTest::keyClick(window, Qt::Key_S, Qt::AltModifier);
        QCOMPARE(cancelSpy.count(), 2);
        QCOMPARE(discardSpy.count(), 2);
        QCOMPARE(saveSpy.count(), 2);
    }

    void unsavedChangesDialogTakesTheLetterFromTheEditor() {
        QTemporaryDir directory;
        QVERIFY(directory.isValid());
        const QString path = directory.filePath(QStringLiteral("notes.md"));
        writeFile(path, "on disk");

        const QString mainQmlPath = QFINDTESTDATA("../src/Main.qml");
        QVERIFY(!mainQmlPath.isEmpty());

        // An empty temp vault has no seeded Welcome page for first-run
        // auto-open to file the blank editor under: the document stays
        // genuinely untitled, as this test assumes.
        QTemporaryDir vaultDir;
        QVERIFY(vaultDir.isValid());
        qputenv("NOTESMAX_VAULT_DIR", vaultDir.path().toUtf8());
        const auto restoreVaultEnv = qScopeGuard([] { qunsetenv("NOTESMAX_VAULT_DIR"); });

        Backend backend;
        QQmlEngine engine;
        engine.rootContext()->setContextProperty(QStringLiteral("backend"), &backend);
        QQmlComponent component(&engine, QUrl::fromLocalFile(mainQmlPath));
        QVERIFY2(component.isReady(), qPrintable(component.errorString()));
        QScopedPointer<QObject> object(component.create());
        // A run that fails before Discard must not leave "draft" for the
        // next run's editor to recover.
        const auto forgetDraft = qScopeGuard([&backend] { backend.discardRecovery(); });
        auto *window = qobject_cast<QQuickWindow *>(object.data());
        QVERIFY(window);
        window->show();
        QVERIFY(QTest::qWaitForWindowExposed(window));
        QObject *editor = window->findChild<QObject *>(QStringLiteral("sourceEditor"));
        QObject *dialog = window->findChild<QObject *>(QStringLiteral("unsavedChangesDialog"));
        QVERIFY(editor && dialog);
        QSignalSpy cancelSpy(dialog, SIGNAL(cancelRequested()));
        QSignalSpy discardSpy(dialog, SIGNAL(discardRequested()));

        // The writer is typing when the prompt comes up.
        QMetaObject::invokeMethod(editor, "forceActiveFocus");
        QTRY_VERIFY(editor->property("activeFocus").toBool());
        for (char c : QByteArrayLiteral("draft"))
            QTest::keyClick(window, c);
        QCOMPARE(editor->property("text").toString(), QStringLiteral("draft"));
        QTRY_VERIFY(backend.modified());
        QVERIFY(QMetaObject::invokeMethod(window, "requestOpen",
                                          Q_ARG(QVariant, QUrl::fromLocalFile(path))));
        QTRY_VERIFY(dialog->property("opened").toBool());

        // The letter goes to the dialog, never into the text behind it.
        QTest::keyClick(window, Qt::Key_C);
        QTRY_COMPARE(cancelSpy.count(), 1);
        QVERIFY(!dialog->property("opened").toBool());
        QCOMPARE(editor->property("text").toString(), QStringLiteral("draft"));
        QCOMPARE(window->property("pendingAction").toString(), QString());

        QVERIFY(QMetaObject::invokeMethod(window, "requestOpen",
                                          Q_ARG(QVariant, QUrl::fromLocalFile(path))));
        QTRY_VERIFY(dialog->property("opened").toBool());
        QTest::keyClick(window, Qt::Key_D);
        QTRY_COMPARE(discardSpy.count(), 1);
        QTRY_COMPARE(editor->property("text").toString(), QStringLiteral("on disk"));
    }

    void scalesTextWithDesktopTextSize() {
        const QString mainQmlPath = QFINDTESTDATA("../src/Main.qml");
        QVERIFY(!mainQmlPath.isEmpty());

        Backend backend;
        QQmlEngine engine;
        engine.rootContext()->setContextProperty(QStringLiteral("backend"), &backend);
        QQmlComponent component(&engine, QUrl::fromLocalFile(mainQmlPath));
        QVERIFY2(component.isReady(), qPrintable(component.errorString()));
        QScopedPointer<QObject> window(component.create());
        QVERIFY2(window, qPrintable(component.errorString()));

        QObject *editor = window->findChild<QObject *>(QStringLiteral("sourceEditor"));
        QVERIFY(editor);
        QCOMPARE(editor->property("font").value<QFont>().pixelSize(), 20);

        // `omarchy display text size 16` sets the GNOME factor to 16/12.
        backend.setDesktopTextScale(16.0 / 12.0);
        QCOMPARE(window->property("editorFontPixelSize").toInt(), 27);
        QCOMPARE(editor->property("font").value<QFont>().pixelSize(), 27);

        backend.setDesktopTextScale(9.0 / 12.0);
        QCOMPARE(window->property("editorFontPixelSize").toInt(), 15);
        QCOMPARE(editor->property("font").value<QFont>().pixelSize(), 15);
    }

    void stepsTextSizeOnTopOfTheDesktopScale() {
        Backend backend;
        QSignalSpy textScaleSpy(&backend, &Backend::textScaleChanged);
        backend.setDesktopTextScale(1.5);
        QCOMPARE(backend.textScale(), 1.5);

        backend.increaseTextSize();
        QCOMPARE(backend.textScale(), 1.5 * 1.1);
        backend.decreaseTextSize();
        backend.decreaseTextSize();
        QCOMPARE(backend.textScale(), 1.5 * 0.9);

        // The ends of the ladder hold instead of running away.
        for (int step = 0; step < 8; ++step)
            backend.decreaseTextSize();
        QCOMPARE(backend.textScale(), 1.5 * 0.5);
        const int settledCount = textScaleSpy.count();
        backend.decreaseTextSize();
        QCOMPARE(textScaleSpy.count(), settledCount);

        // A new window picks the size back up.
        Backend reopened;
        QCOMPARE(reopened.textScale(), 0.5);

        for (int step = 0; step < 20; ++step)
            backend.increaseTextSize();
        QCOMPARE(backend.textScale(), 1.5 * 3.0);
        QCOMPARE(Backend().textScale(), 3.0);
        const int maximumCount = textScaleSpy.count();
        backend.increaseTextSize();
        QCOMPARE(textScaleSpy.count(), maximumCount);

        backend.resetTextSize();
        QCOMPARE(backend.textScale(), 1.5);
        QCOMPARE(Backend().textScale(), 1.0);
    }

    void banksTouchpadScrollBeforeChangingTextSize() {
        const QString mainQmlPath = QFINDTESTDATA("../src/Main.qml");
        QVERIFY(!mainQmlPath.isEmpty());

        Backend backend;
        QQmlEngine engine;
        engine.rootContext()->setContextProperty(QStringLiteral("backend"), &backend);
        QQmlComponent component(&engine, QUrl::fromLocalFile(mainQmlPath));
        QVERIFY2(component.isReady(), qPrintable(component.errorString()));
        QScopedPointer<QObject> window(component.create());
        QVERIFY2(window, qPrintable(component.errorString()));

        QObject *scroll = window->findChild<QObject *>(QStringLiteral("editorScroll"));
        QVERIFY(scroll);

        const auto scrollBy = [scroll](int angle, int pixels) {
            const QVariant wheel = QVariantMap{
                {QStringLiteral("angleDelta"), QVariantMap{{QStringLiteral("y"), angle}}},
                {QStringLiteral("pixelDelta"), QVariantMap{{QStringLiteral("y"), pixels}}}};
            QVERIFY(QMetaObject::invokeMethod(scroll, "zoomByWheel", Q_ARG(QVariant, wheel)));
        };

        // A touchpad trickles in pixels: a nudge is not a whole step yet. Its
        // events carry a synthesized angleDelta as well, as Wayland sends them.
        scrollBy(240, 20);
        scrollBy(240, 20);
        QCOMPARE(backend.textScale(), 1.0);
        scrollBy(240, 20);
        QCOMPARE(backend.textScale(), 1.1);

        // A wheel notch is one step, and reversing drops the banked remainder.
        scrollBy(-120, 0);
        QCOMPARE(backend.textScale(), 1.0);

        backend.resetTextSize();
    }

    void growsTextFromEitherPlusKey() {
        const QString mainQmlPath = QFINDTESTDATA("../src/Main.qml");
        QVERIFY(!mainQmlPath.isEmpty());

        Backend backend;
        QQmlEngine engine;
        engine.rootContext()->setContextProperty(QStringLiteral("backend"), &backend);
        QQmlComponent component(&engine, QUrl::fromLocalFile(mainQmlPath));
        QVERIFY2(component.isReady(), qPrintable(component.errorString()));
        QScopedPointer<QObject> object(component.create());
        QQuickWindow *window = qobject_cast<QQuickWindow *>(object.data());
        QVERIFY(window);
        window->show();
        QVERIFY(QTest::qWaitForWindowExposed(window));

        // Qt resolves a shifted = to Ctrl++ rather than to Ctrl+=, and a layout
        // that puts + on its own key never produces Ctrl+= at all.
        QTest::keyClick(window, Qt::Key_Plus, Qt::ControlModifier);
        QCOMPARE(backend.textScale(), 1.1);
        QTest::keyClick(window, Qt::Key_Equal, Qt::ControlModifier);
        QCOMPARE(backend.textScale(), 1.25);
        QTest::keyClick(window, Qt::Key_Minus, Qt::ControlModifier);
        QCOMPARE(backend.textScale(), 1.1);

        // Exercise the actual reset binding as well as zooming out below 100%.
        QTest::keyClick(window, Qt::Key_0, Qt::ControlModifier);
        QCOMPARE(backend.textScale(), 1.0);
        QTest::keyClick(window, Qt::Key_Minus, Qt::ControlModifier);
        QCOMPARE(backend.textScale(), 0.9);
        QTest::keyClick(window, Qt::Key_0, Qt::ControlModifier);
        QCOMPARE(backend.textScale(), 1.0);
    }

    void keepsTextColumnInsideNarrowWindows() {
        const QString mainQmlPath = QFINDTESTDATA("../src/Main.qml");
        QVERIFY(!mainQmlPath.isEmpty());

        Backend backend;
        QQmlEngine engine;
        engine.rootContext()->setContextProperty(QStringLiteral("backend"), &backend);
        QQmlComponent component(&engine, QUrl::fromLocalFile(mainQmlPath));
        QVERIFY2(component.isReady(), qPrintable(component.errorString()));
        QScopedPointer<QObject> window(component.create());
        QVERIFY2(window, qPrintable(component.errorString()));

        QObject *editor = window->findChild<QObject *>(QStringLiteral("sourceEditor"));
        QVERIFY(editor);
        QObject *viewport = editor->parent();
        QVERIFY(viewport);

        // A resize reaches the window through its platform window, so the
        // bindings only see the new width once the events are delivered.
        const int minimumWidth = window->property("minimumWidth").toInt();
        window->setProperty("width", minimumWidth);
        QCoreApplication::processEvents();
        QCOMPARE(window->property("width").toInt(), minimumWidth);
        QVERIFY(editor->property("x").toInt() > 0);

        // A tiling compositor resizes below the minimum the window asks for.
        window->setProperty("width", 394);
        QCoreApplication::processEvents();
        QCOMPARE(window->property("width").toInt(), 394);
        QVERIFY(editor->property("width").toInt()
                <= viewport->property("width").toInt());
        QVERIFY(editor->property("x").toInt() >= 0);
    }

    void shortcutsDialogHasNoBindingLoop() {
        const QString mainQmlPath = QFINDTESTDATA("../src/Main.qml");
        QVERIFY(!mainQmlPath.isEmpty());

        // Material's Dialog derives implicitWidth from its content item; a bare
        // Label assigned as contentItem feeds back into that binding and QML
        // reports a binding loop for the dialog on every launch.
        BindingLoopCounter bindingLoops;

        Backend backend;
        QQmlEngine engine;
        engine.rootContext()->setContextProperty(QStringLiteral("backend"), &backend);
        QQmlComponent component(&engine, QUrl::fromLocalFile(mainQmlPath));
        QVERIFY2(component.isReady(), qPrintable(component.errorString()));
        QScopedPointer<QObject> window(component.create());
        QVERIFY2(window, qPrintable(component.errorString()));

        QObject *dialog = window->findChild<QObject *>(QStringLiteral("shortcutsDialog"));
        QVERIFY(dialog);
        QVERIFY(QMetaObject::invokeMethod(dialog, "open"));
        QTRY_VERIFY(dialog->property("opened").toBool());
        QCOMPARE(dialog->property("implicitWidth").toReal() > 0, true);

        QCOMPARE(bindingLoops.count(), 0);
    }

    void shortcutReferenceFitsTheWindow_data() {
        QTest::addColumn<int>("windowWidth");
        QTest::addColumn<qreal>("scale");
        QTest::newRow("standard") << 1280 << qreal(1);
        QTest::newRow("narrow") << 394 << qreal(1);
        QTest::newRow("small-text") << 720 << qreal(0.5);
        QTest::newRow("large-text") << 720 << qreal(3);
        QTest::newRow("narrow-large-text") << 394 << qreal(3);
    }

    void shortcutReferenceFitsTheWindow() {
        QFETCH(int, windowWidth);
        QFETCH(qreal, scale);
        const QString mainQmlPath = QFINDTESTDATA("../src/Main.qml");
        Backend backend;
        backend.setDesktopTextScale(scale);
        QQmlEngine engine;
        engine.rootContext()->setContextProperty(QStringLiteral("backend"), &backend);
        QQmlComponent component(&engine, QUrl::fromLocalFile(mainQmlPath));
        QScopedPointer<QObject> object(component.create());
        QVERIFY2(object, qPrintable(component.errorString()));
        auto *window = qobject_cast<QQuickWindow *>(object.data());
        QVERIFY(window);
        window->setMinimumWidth(0);
        window->setWidth(windowWidth);
        window->setHeight(520);
        window->show();
        QVERIFY(QTest::qWaitForWindowExposed(window));
        window->requestActivate();
        QTRY_VERIFY(window->isActive());
        QObject *dialog = window->findChild<QObject *>(QStringLiteral("shortcutsDialog"));
        QVERIFY(dialog);

        // All aliases open the dialog, and Escape closes it without changing text size.
        for (auto key : {Qt::Key_Slash, Qt::Key_Question, Qt::Key_F1}) {
            QTest::keyClick(window, key, key == Qt::Key_F1 ? Qt::NoModifier : Qt::ControlModifier);
            QTRY_VERIFY(dialog->property("opened").toBool());
            QTest::keyClick(window, Qt::Key_Minus, Qt::ControlModifier);
            QCOMPARE(backend.textScale(), scale);
            QVERIFY(dialog->property("x").toReal() >= 0);
            QVERIFY(dialog->property("y").toReal() >= 0);
            QVERIFY(dialog->property("x").toReal() + dialog->property("width").toReal()
                    <= window->width());
            QVERIFY(dialog->property("y").toReal() + dialog->property("height").toReal()
                    <= window->height());
            auto *grid = dialog->findChild<QQuickItem *>(QStringLiteral("shortcutsGrid"));
            QVERIFY(grid);
            QCoreApplication::processEvents();
            for (auto *row : grid->childItems()) {
                if (!row->inherits("QQuickRowLayout")) continue;
                QVERIFY(row->x() + row->width() <= grid->width() + 1);
                for (auto *label : row->childItems())
                    QVERIFY(label->x() + label->width() <= row->width() + 1);
            }
            QTest::keyClick(window, Qt::Key_Escape);
            QTRY_VERIFY(!dialog->property("visible").toBool());
        }
    }

    // B103: at 720px with the sidebar open there is no readable inline
    // room left in the footer row, so the one status label moves to a
    // chip above the footer; at 1280px it sits inline again.
    // footerStatusChipMode/inlineWidth are readable root properties.
    // wordCountLabel has no objectName, so chip non-overlap with it is
    // asserted as the chip's bottom staying above the footer band the
    // word count is anchored in (bottomMargin 10).
    void narrowStatusChipAt720SidebarOpen() {
        const QString mainQmlPath = QFINDTESTDATA("../src/Main.qml");
        QVERIFY(!mainQmlPath.isEmpty());

        Backend backend;
        QQmlEngine engine;
        engine.rootContext()->setContextProperty(QStringLiteral("backend"), &backend);
        QQmlComponent component(&engine, QUrl::fromLocalFile(mainQmlPath));
        QVERIFY2(component.isReady(), qPrintable(component.errorString()));
        QScopedPointer<QObject> rootObj(component.create());
        QVERIFY2(rootObj, qPrintable(component.errorString()));
        auto *window = qobject_cast<QQuickWindow *>(rootObj.data());
        QVERIFY(window);
        window->setMinimumWidth(0);
        window->setWidth(720);
        window->setHeight(820);
        window->show();
        QVERIFY(QTest::qWaitForWindowExposed(window));
        window->setWidth(720);
        window->setProperty("sidebarOpen", true);
        QTRY_COMPARE(window->width(), 720);
        QTRY_VERIFY(window->property("sidebarOpen").toBool());

        auto *slot = window->findChild<QQuickItem *>(QStringLiteral("footerStatusSlot"));
        auto *statusLabel = window->findChild<QQuickItem *>(QStringLiteral("statusLabel"));
        QVERIFY(slot && statusLabel);

        backend.setStatus(QStringLiteral("Saved probe.md"));
        QCOMPARE(backend.status(), QStringLiteral("Saved probe.md"));
        QTRY_VERIFY(slot->property("visible").toBool());
        QTRY_VERIFY(statusLabel->property("visible").toBool());
        QCOMPARE(statusLabel->property("text").toString(), backend.status());

        // Chip mode: inline room below the readable minimum, and the
        // slot is a panel above the footer (left at sidebarWidth + 12,
        // bottom above the footer band), not in the footer row.
        QTRY_VERIFY(window->property("footerStatusChipMode").toBool());
        QTRY_VERIFY(window->property("footerStatusInlineWidth").toInt()
                    < window->property("footerStatusMinInlineWidth").toInt());
        const qreal sidebarWidth = window->property("sidebarWidth").toReal();
        const qreal footerHeight = window->property("footerHeight").toReal();
        QTRY_VERIFY(slot->property("x").toReal() >= sidebarWidth + 11
                    && slot->property("x").toReal() <= sidebarWidth + 13);
        QTRY_VERIFY(slot->property("width").toReal()
                        > window->property("footerStatusMinInlineWidth").toReal()
                    && slot->property("x").toReal() + slot->property("width").toReal()
                        <= window->width() + 1);
        QTRY_VERIFY(slot->property("y").toReal() + slot->property("height").toReal()
                        <= window->height() - footerHeight + 1
                    && slot->property("y").toReal() < window->height() - footerHeight);
        QTRY_VERIFY(statusLabel->property("width").toReal() > 0
                    && statusLabel->property("width").toReal()
                        <= slot->property("width").toReal() + 1);
        const qreal chipHeight = slot->property("height").toReal();
        QVERIFY(chipHeight > 0);

        // Wide again: inline mode, slot width follows the inline
        // binding, back in the footer row after the footer buttons,
        // short of the word count the inline width reserves room for.
        window->setWidth(1280);
        window->setProperty("sidebarOpen", true);
        QTRY_COMPARE(window->width(), 1280);
        QTRY_VERIFY(!window->property("footerStatusChipMode").toBool());
        QTRY_VERIFY(window->property("footerStatusInlineWidth").toInt()
                    >= window->property("footerStatusMinInlineWidth").toInt());
        QTRY_VERIFY(slot->property("visible").toBool());
        QCOMPARE(statusLabel->property("text").toString(), backend.status());
        QTRY_VERIFY(slot->property("width").toReal()
                        >= window->property("footerStatusInlineWidth").toReal() - 1
                    && slot->property("width").toReal()
                        <= window->property("footerStatusInlineWidth").toReal() + 1);
        QTRY_VERIFY(slot->property("x").toReal()
                        > window->property("sidebarWidth").toReal());
        QTRY_VERIFY(slot->property("x").toReal() + slot->property("width").toReal()
                        < window->width());
        QTRY_VERIFY(slot->property("y").toReal() + slot->property("height").toReal()
                        > window->height() - window->property("footerHeight").toReal()
                    && slot->property("y").toReal() + slot->property("height").toReal()
                        <= window->height());
        QTRY_VERIFY(slot->property("height").toReal() < chipHeight);
        QTRY_VERIFY(statusLabel->property("width").toReal() > 0
                    && statusLabel->property("width").toReal()
                        <= slot->property("width").toReal() + 1);
    }

    void remembersLastSaveDirectory() {
        QTemporaryDir saveDirectory;
        QVERIFY(saveDirectory.isValid());

        const QString savedPath = saveDirectory.filePath(QStringLiteral("first.md"));
        Backend savedDocument;
        savedDocument.saveAs(QUrl::fromLocalFile(savedPath));

        Backend nextDocument;
        QSignalSpy saveDialogSpy(&nextDocument, &Backend::saveDialogRequested);
        nextDocument.saveAsDialog();
        QCOMPARE(saveDialogSpy.count(), 1);

        const QUrl suggestedUrl = saveDialogSpy.takeFirst().constFirst().toUrl();
        QCOMPARE(QFileInfo(suggestedUrl.toLocalFile()).absolutePath(),
                 saveDirectory.path());
        QCOMPARE(QFileInfo(suggestedUrl.toLocalFile()).fileName(),
                 QStringLiteral("Untitled.md"));

        QSettings().setValue(QStringLiteral("file/lastSaveDirectory"),
                             saveDirectory.filePath(QStringLiteral("missing")));
        Backend fallbackDocument;
        QSignalSpy fallbackDialogSpy(&fallbackDocument, &Backend::saveDialogRequested);
        fallbackDocument.saveAsDialog();
        const QUrl fallbackUrl = fallbackDialogSpy.takeFirst().constFirst().toUrl();
        // Missing last-save directory falls back to the vault, not home.
        QCOMPARE(QFileInfo(fallbackUrl.toLocalFile()).absolutePath(),
                 QDir(fallbackDocument.vault()->vaultDir()).absolutePath());
    }

    void savesTheCharactersItOpened() {
        QTemporaryDir directory;
        QVERIFY(directory.isValid());
        const QString path = directory.filePath(QStringLiteral("spaces.md"));
        // A non-breaking space and a line separator, which plain text
        // export turns into a space and a newline.
        const QByteArray original("prix\xc2\xa0" "10\nfirst\xe2\x80\xa8second\n");
        writeFile(path, original);

        Backend backend;
        QScopedPointer<QObject> editor(makeEditor(backend));
        QVERIFY(editor);
        backend.open(QUrl::fromLocalFile(path));
        QVERIFY(!backend.modified());

        QTextCursor cursor(backend.m_document);
        cursor.movePosition(QTextCursor::End);
        cursor.insertText(QStringLiteral("more"));
        QVERIFY(backend.editorTextChanged());
        cursor.deletePreviousChar();
        cursor.deletePreviousChar();
        cursor.deletePreviousChar();
        cursor.deletePreviousChar();
        QVERIFY(backend.editorTextChanged());
        // Back to what was opened, so nothing is unsaved.
        QVERIFY(!backend.modified());

        cursor.insertText(QStringLiteral("more"));
        QVERIFY(backend.editorTextChanged());
        backend.save();
        QCOMPARE(readFile(path), original + "more");
    }

    void autoSavesTitledDocumentsAfterEdits() {
        QTemporaryDir directory;
        QVERIFY(directory.isValid());
        const QString path = directory.filePath(QStringLiteral("draft.md"));

        Backend backend;
        QScopedPointer<QObject> editor(makeEditor(backend));
        QVERIFY(editor);

        // Give the document a home on disk, then edit it without saving again.
        backend.saveAs(QUrl::fromLocalFile(path));
        QSignalSpy savedSpy(&backend, &Backend::saveSucceeded);
        editor->setProperty("text", QStringLiteral("auto-saved body"));
        QVERIFY(backend.editorTextChanged());

        // The debounced timer should flush to disk with no manual save.
        QTRY_VERIFY(savedSpy.count() >= 1);
        QVERIFY(!backend.modified());

        QFile written(path);
        QVERIFY(written.open(QIODevice::ReadOnly | QIODevice::Text));
        QCOMPARE(QString::fromUtf8(written.readAll()),
                 QStringLiteral("auto-saved body"));
    }

    void doesNotAutoSaveUntitledDocuments() {
        Backend backend;
        QScopedPointer<QObject> editor(makeEditor(backend));
        QVERIFY(editor);

        QSignalSpy savedSpy(&backend, &Backend::saveSucceeded);
        QSignalSpy saveDialogSpy(&backend, &Backend::saveDialogRequested);
        editor->setProperty("text", QStringLiteral("nameless draft"));
        QVERIFY(backend.editorTextChanged());

        // Wait past the auto-save debounce: an untitled draft must never auto-save
        // or silently raise the save picker. Crash recovery still covers it.
        QTest::qWait(1800);
        QCOMPARE(savedSpy.count(), 0);
        QCOMPARE(saveDialogSpy.count(), 0);
        QVERIFY(backend.modified());
        // Leave no draft behind for the next test's backend to recover.
        backend.discardRecovery();
    }

    void holdsAutoSaveWhenTheFileChangesElsewhere() {
        QTemporaryDir directory;
        QVERIFY(directory.isValid());
        const QString path = directory.filePath(QStringLiteral("shared.md"));

        Backend backend;
        QScopedPointer<QObject> editor(makeEditor(backend));
        QVERIFY(editor);
        backend.saveAs(QUrl::fromLocalFile(path));
        QSignalSpy externalChangeSpy(&backend, &Backend::externalChangeDetected);

        // Another program writes while our auto-save is pending.
        editor->setProperty("text", QStringLiteral("mine"));
        QVERIFY(backend.editorTextChanged());
        writeFile(path, "theirs");

        // Their version survives the debounce, and further typing.
        QTRY_VERIFY(externalChangeSpy.count() >= 1);
        editor->setProperty("text", QStringLiteral("mine, still typing"));
        QVERIFY(backend.editorTextChanged());
        QTest::qWait(1200);
        QCOMPARE(readFile(path), QByteArray("theirs"));
        QVERIFY(backend.modified());

        // Keeping our version is a choice to overwrite, so auto-save resumes.
        backend.keepExternalVersion();
        QTRY_COMPARE(readFile(path), QByteArray("mine, still typing"));
        QVERIFY(!backend.modified());
    }

    void checksTheFileBeforeEachAutoSave() {
        QTemporaryDir directory;
        QVERIFY(directory.isValid());
        const QString path = directory.filePath(QStringLiteral("unwatched.md"));

        Backend backend;
        QScopedPointer<QObject> editor(makeEditor(backend));
        QVERIFY(editor);
        backend.saveAs(QUrl::fromLocalFile(path));
        QSignalSpy externalChangeSpy(&backend, &Backend::externalChangeDetected);

        // Change the file without the watcher seeing it, then let auto-save run.
        writeFileUnwatched(backend, path, "theirs");
        editor->setProperty("text", QStringLiteral("mine"));
        QVERIFY(backend.editorTextChanged());

        QTRY_VERIFY(externalChangeSpy.count() >= 1);
        QTest::qWait(700);
        QCOMPARE(readFile(path), QByteArray("theirs"));
        QVERIFY(backend.modified());
        backend.discardRecovery();
    }

    void resumesAutoSaveOnlyAfterAnExplicitSave() {
        QTemporaryDir directory;
        QVERIFY(directory.isValid());
        const QString path = directory.filePath(QStringLiteral("dismissed.md"));

        Backend backend;
        QScopedPointer<QObject> editor(makeEditor(backend));
        QVERIFY(editor);
        backend.saveAs(QUrl::fromLocalFile(path));
        QSignalSpy externalChangeSpy(&backend, &Backend::externalChangeDetected);

        writeFile(path, "theirs");
        QTRY_VERIFY(externalChangeSpy.count() >= 1);

        // The prompt is dismissed (Escape): neither reload nor keep is chosen.
        editor->setProperty("text", QStringLiteral("mine"));
        QVERIFY(backend.editorTextChanged());
        QTest::qWait(1200);
        QCOMPARE(readFile(path), QByteArray("theirs"));

        // A manual save is refused while the external change is unresolved:
        // the guard reopens the conflict instead of clobbering "theirs".
        backend.save();
        QCOMPARE(readFile(path), QByteArray("theirs"));

        // Keeping our version (adopting theirs as the baseline) is the
        // explicit resolution that resumes auto-save.
        backend.keepExternalVersion();
        editor->setProperty("text", QStringLiteral("mine, auto-saved again"));
        QVERIFY(backend.editorTextChanged());
        QTRY_COMPARE(readFile(path), QByteArray("mine, auto-saved again"));
    }

    void resumesAutoSaveAfterReloading() {
        QTemporaryDir directory;
        QVERIFY(directory.isValid());
        const QString path = directory.filePath(QStringLiteral("reloaded.md"));

        Backend backend;
        QScopedPointer<QObject> editor(makeEditor(backend));
        QVERIFY(editor);
        backend.saveAs(QUrl::fromLocalFile(path));
        QSignalSpy externalChangeSpy(&backend, &Backend::externalChangeDetected);

        writeFile(path, "theirs");
        QTRY_VERIFY(externalChangeSpy.count() >= 1);
        backend.reloadFromDisk();
        QCOMPARE(editor->property("text").toString(), QStringLiteral("theirs"));

        editor->setProperty("text", QStringLiteral("theirs, edited"));
        QVERIFY(backend.editorTextChanged());
        QTRY_COMPARE(readFile(path), QByteArray("theirs, edited"));
    }

    void externalMergeCleanAndConflict() {
        // Clean merge: disjoint line edits on both sides land together.
        {
            QTemporaryDir directory;
            QVERIFY(directory.isValid());
            const QString path = directory.filePath(QStringLiteral("merged.md"));
            writeFile(path, QByteArray("alpha\nbravo\ncharlie\ndelta"));

            Backend backend;
            QScopedPointer<QObject> editor(makeEditor(backend));
            QVERIFY(editor);
            backend.open(QUrl::fromLocalFile(path));
            QVERIFY(!backend.modified());
            QSignalSpy externalChangeSpy(&backend, &Backend::externalChangeDetected);

            editor->setProperty("text", QStringLiteral("alpha mine\nbravo\ncharlie\ndelta"));
            QVERIFY(backend.editorTextChanged());
            writeFile(path, QByteArray("alpha\nbravo\ncharlie theirs\ndelta"));
            QTRY_VERIFY(externalChangeSpy.count() >= 1);

            backend.applyExternalMerged();

            const QByteArray expected("alpha mine\nbravo\ncharlie theirs\ndelta");
            QCOMPARE(readFile(path), expected);
            QCOMPARE(backend.documentText(), QString::fromUtf8(expected));
            QVERIFY(!backend.modified());
        }

        // Conflict: both sides rewrote the same line, so the saved file
        // carries both versions between conflict markers to resolve.
        {
            QTemporaryDir directory;
            QVERIFY(directory.isValid());
            const QString path = directory.filePath(QStringLiteral("conflicted.md"));
            writeFile(path, QByteArray("alpha\nbravo\ncharlie\ndelta"));

            Backend backend;
            QScopedPointer<QObject> editor(makeEditor(backend));
            QVERIFY(editor);
            backend.open(QUrl::fromLocalFile(path));
            QVERIFY(!backend.modified());
            QSignalSpy externalChangeSpy(&backend, &Backend::externalChangeDetected);

            editor->setProperty("text", QStringLiteral("alpha\nbravo mine\ncharlie\ndelta"));
            QVERIFY(backend.editorTextChanged());
            writeFile(path, QByteArray("alpha\nbravo theirs\ncharlie\ndelta"));
            QTRY_VERIFY(externalChangeSpy.count() >= 1);

            backend.applyExternalMerged();

            const QString saved = QString::fromUtf8(readFile(path));
            QVERIFY(saved.contains(QStringLiteral("<<<<<<< Your version")));
            QVERIFY(saved.contains(QStringLiteral(">>>>>>> External version")));
            QVERIFY(saved.contains(QStringLiteral("bravo mine")));
            QVERIFY(saved.contains(QStringLiteral("bravo theirs")));
            QCOMPARE(saved, QStringLiteral("alpha\n<<<<<<< Your version\nbravo mine\n"
                                           "=======\nbravo theirs\n>>>>>>> External version\n"
                                           "charlie\ndelta"));
            QCOMPARE(backend.documentText(), saved);
            QVERIFY(!backend.modified());
        }
    }

    void saveExternalCopyWritesTheirsWithoutTouchingEditor() {
        QTemporaryDir directory;
        QVERIFY(directory.isValid());
        const QString path = directory.filePath(QStringLiteral("notes.md"));

        Backend backend;
        QScopedPointer<QObject> editor(makeEditor(backend));
        QVERIFY(editor);
        backend.saveAs(QUrl::fromLocalFile(path));
        QSignalSpy externalChangeSpy(&backend, &Backend::externalChangeDetected);

        editor->setProperty("text", QStringLiteral("my version"));
        QVERIFY(backend.editorTextChanged());
        writeFile(path, "their version");
        QTRY_VERIFY(externalChangeSpy.count() >= 1);

        const QString editorBefore = backend.documentText();
        const bool modifiedBefore = backend.modified();
        QVERIFY(modifiedBefore);

        backend.saveExternalCopy();

        const QString firstCopy =
            directory.filePath(QStringLiteral("notes (external copy).md"));
        QVERIFY(QFileInfo::exists(firstCopy));
        QCOMPARE(readFile(firstCopy), QByteArray("their version"));
        QCOMPARE(readFile(path), QByteArray("their version"));
        QCOMPARE(backend.documentText(), editorBefore);
        QCOMPARE(backend.modified(), modifiedBefore);

        // A second copy must not replace the first; it takes the next name.
        backend.saveExternalCopy();

        const QString secondCopy =
            directory.filePath(QStringLiteral("notes (external copy 2).md"));
        QVERIFY(QFileInfo::exists(secondCopy));
        QCOMPARE(readFile(secondCopy), QByteArray("their version"));
        QCOMPARE(backend.documentText(), editorBefore);
        QCOMPARE(backend.modified(), modifiedBefore);

        backend.discardRecovery();
    }

    // Saving writes UTF-8 with plain line endings, so a file holding anything
    // else is only rewritten by an explicit save, never by typing.
    void keepsOtherEncodingsAndLineEndingsOutOfAutoSave() {
        QTemporaryDir directory;
        QVERIFY(directory.isValid());
        const QList<QByteArray> originals{QByteArray("one\r\ntwo\r\n"),
                                          QByteArray("caf\xe9\n"),
                                          QByteArray("\xEF\xBB\xBFhello\n")};
        for (const QByteArray &original : originals) {
            const QString path = directory.filePath(QStringLiteral("kept.md"));
            writeFile(path, original);

            Backend backend;
            QScopedPointer<QObject> editor(makeEditor(backend));
            QVERIFY(editor);
            backend.open(QUrl::fromLocalFile(path));
            QVERIFY(backend.status().contains(QStringLiteral("Auto-save is off")));

            editor->setProperty("text", QStringLiteral("changed\n"));
            QVERIFY(backend.editorTextChanged());
            QVERIFY(!backend.m_autoSaveTimer.isActive());
            QTest::qWait(700);
            QCOMPARE(readFile(path), original);

            // Keeping our version over an outside edit does not lift it either.
            backend.keepExternalVersion();
            QVERIFY(!backend.m_autoSaveTimer.isActive());

            // An explicit save still writes.
            backend.save();
            QCOMPARE(readFile(path), QByteArray("changed\n"));
        }
    }

    void holdsAutoSaveWhileTheWriterDecides() {
        QTemporaryDir directory;
        QVERIFY(directory.isValid());
        const QString path = directory.filePath(QStringLiteral("deciding.md"));

        Backend backend;
        QScopedPointer<QObject> editor(makeEditor(backend));
        QVERIFY(editor);
        backend.saveAs(QUrl::fromLocalFile(path));
        QSignalSpy savedSpy(&backend, &Backend::saveSucceeded);

        // Closing right after typing opens the unsaved-changes prompt.
        editor->setProperty("text", QStringLiteral("undecided"));
        QVERIFY(backend.editorTextChanged());
        backend.holdAutoSave(true);
        QTest::qWait(1200);
        QCOMPARE(savedSpy.count(), 0);
        QCOMPARE(readFile(path), QByteArray());

        // Cancel lets auto-save carry on.
        backend.holdAutoSave(false);
        QTRY_COMPARE(readFile(path), QByteArray("undecided"));
    }

    void startsANamedFileThatIsNotThereYet() {
        QTemporaryDir directory;
        QVERIFY(directory.isValid());
        const QString path = directory.filePath(QStringLiteral("new.md"));

        Backend backend;
        QScopedPointer<QObject> editor(makeEditor(backend));
        QVERIFY(editor);
        QSignalSpy externalSpy(&backend, &Backend::externalChangeDetected);

        backend.openOrStartFile(QUrl::fromLocalFile(path));
        QCOMPARE(backend.fileName(), QStringLiteral("new.md"));
        QCOMPARE(backend.status(), QStringLiteral("New file new.md"));
        QVERIFY(!backend.modified());
        QVERIFY(!QFileInfo::exists(path));

        // Typing does not auto-save the file into existence.
        editor->setProperty("text", QStringLiteral("first words"));
        QVERIFY(backend.editorTextChanged());
        QVERIFY(backend.modified());
        QTest::qWait(800);
        QVERIFY(!QFileInfo::exists(path));

        // The first save lands on the name given, without asking for one.
        QSignalSpy saveAsSpy(&backend, &Backend::saveDialogRequested);
        backend.save();
        QCOMPARE(saveAsSpy.count(), 0);
        QCOMPARE(readFile(path), QByteArray("first words"));
        QVERIFY(!backend.modified());

        // From then on it is an ordinary file, auto-saved like any other.
        editor->setProperty("text", QStringLiteral("more words"));
        QVERIFY(backend.editorTextChanged());
        QTRY_COMPARE(readFile(path), QByteArray("more words"));
        QCOMPARE(externalSpy.count(), 0);
    }

    void refusesANewFileInAMissingFolder() {
        QTemporaryDir directory;
        QVERIFY(directory.isValid());
        const QString path = directory.filePath(QStringLiteral("missing/new.md"));

        Backend backend;
        QScopedPointer<QObject> editor(makeEditor(backend));
        QVERIFY(editor);
        backend.openOrStartFile(QUrl::fromLocalFile(path));
        QCOMPARE(backend.status(), QStringLiteral("Could not open new.md."));
        QVERIFY(backend.fileName() != QStringLiteral("new.md"));
    }

    void namesARelativeFileByItsFullPath() {
        QTemporaryDir directory;
        QVERIFY(directory.isValid());
        const QString previous = QDir::currentPath();
        QVERIFY(QDir::setCurrent(directory.path()));

        Backend backend;
        backend.openOrStartFile(QUrl::fromLocalFile(QStringLiteral("relative.md")));
        QDir::setCurrent(previous);

        // A recovery draft written later must not depend on the directory.
        QCOMPARE(backend.fileUrl().toLocalFile(),
                 QDir(directory.path()).absoluteFilePath(QStringLiteral("relative.md")));
    }

    void saysWhenARecoveredDraftKeepsAFileFromOpening() {
        QTemporaryDir directory;
        QVERIFY(directory.isValid());
        const QString path = directory.filePath(QStringLiteral("asked.md"));
        writeFile(path, "on disk");

        Backend backend;
        QScopedPointer<QObject> editor(makeEditor(backend));
        QVERIFY(editor);
        // As after restoring a draft: the window holds unsaved text.
        editor->setProperty("text", QStringLiteral("recovered"));
        QVERIFY(backend.editorTextChanged());

        backend.openOrStartFile(QUrl::fromLocalFile(path));
        QCOMPARE(backend.status(),
                 QStringLiteral("Recovered unsaved changes; asked.md was not opened."));
        QCOMPARE(editor->property("text").toString(), QStringLiteral("recovered"));
        backend.discardRecovery();
    }

    void dropsAPendingCloseWhenItsSaveFails() {
        const QString mainQmlPath = QFINDTESTDATA("../src/Main.qml");
        QVERIFY(!mainQmlPath.isEmpty());

        Backend backend;
        QQmlEngine engine;
        engine.rootContext()->setContextProperty(QStringLiteral("backend"), &backend);
        QQmlComponent component(&engine, QUrl::fromLocalFile(mainQmlPath));
        QVERIFY2(component.isReady(), qPrintable(component.errorString()));
        QScopedPointer<QObject> window(component.create());
        QVERIFY2(window, qPrintable(component.errorString()));

        // The writer chose Save in the close prompt, and the save failed.
        window->setProperty("pendingAction", QStringLiteral("close"));
        window->setProperty("awaitingPendingSave", true);
        QSignalSpy failedSpy(&backend, &Backend::saveFailed);
        backend.saveAs(QUrl::fromLocalFile(QStringLiteral("/nonexistent-dir/x.md")));
        QCOMPARE(failedSpy.count(), 1);

        // A later save, such as an auto-save, must not close the window.
        QCOMPARE(window->property("pendingAction").toString(), QString());
        QVERIFY(!window->property("awaitingPendingSave").toBool());
    }

    void savesInAFolderItCannotWriteNewFilesIn() {
        QTemporaryDir directory;
        QVERIFY(directory.isValid());
        const QString path = directory.filePath(QStringLiteral("shared.md"));
        writeFile(path, "before");
        QFile::setPermissions(directory.path(), QFile::ReadOwner | QFile::ExeOwner);

        Backend backend;
        QScopedPointer<QObject> editor(makeEditor(backend));
        QVERIFY(editor);
        backend.open(QUrl::fromLocalFile(path));
        editor->setProperty("text", QStringLiteral("after"));
        QVERIFY(backend.editorTextChanged());
        backend.save();
        QFile::setPermissions(directory.path(),
                              QFile::ReadOwner | QFile::WriteOwner | QFile::ExeOwner);

        QVERIFY(!backend.modified());
        QCOMPARE(readFile(path), QByteArray("after"));
    }

    void removesARecoveryDraftItCannotRead() {
        Backend backend;
        const QString draft = backend.m_recoveryPath;
        QVERIFY(!draft.isEmpty());
        writeFile(draft, "not json");

        // Attaching the document is when a draft is restored.
        QScopedPointer<QObject> editor(makeEditor(backend));
        QVERIFY(editor);
        QVERIFY(!QFileInfo::exists(draft));
        QVERIFY(!backend.modified());
    }

    void keepsWatchingAFileReplacedFromOutside() {
        QTemporaryDir directory;
        QVERIFY(directory.isValid());
        const QString path = directory.filePath(QStringLiteral("watched.md"));
        writeFile(path, "first");

        Backend backend;
        QScopedPointer<QObject> editor(makeEditor(backend));
        QVERIFY(editor);
        backend.open(QUrl::fromLocalFile(path));
        QSignalSpy externalSpy(&backend, &Backend::externalChangeDetected);

        // Editors and sync tools often replace a file rather than write into it.
        const QString replacement = directory.filePath(QStringLiteral("replacement"));
        writeFile(replacement, "second");
        QVERIFY(QFile::remove(path));
        QVERIFY(QFile::rename(replacement, path));
        QTRY_VERIFY(externalSpy.count() >= 1);
        QTRY_VERIFY(backend.m_fileWatcher.files().contains(path));
    }

    void keepsTheWritersTextWhenTheChangeDialogIsDismissed() {
        QQmlEngine engine;
        QQmlComponent component(&engine);
        component.setData("import QtQuick\nimport QtQuick.Controls\nApplicationWindow {"
                          " property alias dialog: dialog\n"
                          " ExternalChangeDialog { id: dialog } }",
                          QUrl::fromLocalFile(QFINDTESTDATA("../src/Main.qml")));
        QVERIFY2(component.isReady(), qPrintable(component.errorString()));
        QScopedPointer<QObject> window(component.create());
        QVERIFY(window);
        QObject *dialog = window->property("dialog").value<QObject *>();
        QVERIFY(dialog);
        QSignalSpy keepSpy(dialog, SIGNAL(keepRequested()));
        QSignalSpy reloadSpy(dialog, SIGNAL(reloadRequested()));

        // Escape closes it without a choice. Keeping over a changed file
        // would let auto-save write the editor's text over the outside edit.
        QVERIFY(QMetaObject::invokeMethod(dialog, "open"));
        QTRY_VERIFY(dialog->property("opened").toBool());
        QVERIFY(QMetaObject::invokeMethod(dialog, "close"));
        QTRY_VERIFY(!dialog->property("visible").toBool());
        QCOMPARE(keepSpy.count(), 0);
        QCOMPARE(reloadSpy.count(), 0);

        // A removed file's text is kept as unsaved, so it is not lost on close.
        QVERIFY(dialog->setProperty("deleted", true));
        QVERIFY(QMetaObject::invokeMethod(dialog, "open"));
        QTRY_VERIFY(dialog->property("opened").toBool());
        QVERIFY(QMetaObject::invokeMethod(dialog, "close"));
        QTRY_COMPARE(keepSpy.count(), 1);
        QCOMPARE(reloadSpy.count(), 0);
    }

    void externalChangeDialogIgnoresABareLetter() {
        QQmlEngine engine;
        QQmlComponent component(&engine);
        component.setData("import QtQuick\nimport QtQuick.Controls\nApplicationWindow {"
                          " width: 640; height: 420; visible: true\n"
                          " property alias dialog: dialog\n"
                          " ExternalChangeDialog { id: dialog; locallyModified: true } }",
                          QUrl::fromLocalFile(QFINDTESTDATA("../src/Main.qml")));
        QVERIFY2(component.isReady(), qPrintable(component.errorString()));
        QScopedPointer<QObject> object(component.create());
        auto *window = qobject_cast<QQuickWindow *>(object.data());
        QVERIFY(window);
        QVERIFY(QTest::qWaitForWindowExposed(window));
        QObject *dialog = window->property("dialog").value<QObject *>();
        QVERIFY(dialog);
        QSignalSpy keepSpy(dialog, SIGNAL(keepRequested()));
        QSignalSpy reloadSpy(dialog, SIGNAL(reloadRequested()));

        // It comes up on its own, often mid-sentence, and Reload throws the
        // writer's changes away, so the next letter typed must not choose.
        QVERIFY(QMetaObject::invokeMethod(dialog, "open"));
        QTRY_VERIFY(dialog->property("opened").toBool());
        for (char c : QByteArrayLiteral("rk"))
            QTest::keyClick(window, c);
        QTest::keyClick(window, Qt::Key_R, Qt::AltModifier);
        QTest::keyClick(window, Qt::Key_K, Qt::AltModifier);
        QVERIFY(dialog->property("opened").toBool());
        QCOMPARE(keepSpy.count(), 0);
        QCOMPARE(reloadSpy.count(), 0);
    }

    void opensAnExistingFileFromTheCommandLine() {
        QTemporaryDir directory;
        QVERIFY(directory.isValid());
        const QString path = directory.filePath(QStringLiteral("notes.md"));
        writeFile(path, "already here");

        Backend backend;
        QScopedPointer<QObject> editor(makeEditor(backend));
        QVERIFY(editor);
        backend.openOrStartFile(QUrl::fromLocalFile(path));
        QCOMPARE(editor->property("text").toString(), QStringLiteral("already here"));
        QCOMPARE(backend.status(), QStringLiteral("Opened notes.md"));
    }

    void keepsDiscardedChangesOutOfTheFile() {
        QTemporaryDir directory;
        QVERIFY(directory.isValid());
        const QString path = directory.filePath(QStringLiteral("draft.md"));

        Backend backend;
        QScopedPointer<QObject> editor(makeEditor(backend));
        QVERIFY(editor);
        editor->setProperty("text", QStringLiteral("original"));
        QVERIFY(backend.editorTextChanged());
        backend.saveAs(QUrl::fromLocalFile(path));

        // The writer edits, then picks Discard to open a file that fails.
        backend.holdAutoSave(true);
        editor->setProperty("text", QStringLiteral("changes to throw away"));
        QVERIFY(backend.editorTextChanged());
        backend.discardRecovery();
        backend.open(QUrl::fromLocalFile(directory.filePath(QStringLiteral("missing.md"))));
        backend.holdAutoSave(false);

        QTest::qWait(800);
        QCOMPARE(readFile(path), QByteArray("original"));
    }

    void forgetsTheSavedTextWhenTheFileChangedUnseen() {
        QTemporaryDir directory;
        QVERIFY(directory.isValid());
        const QString path = directory.filePath(QStringLiteral("draft.md"));

        Backend backend;
        QScopedPointer<QObject> editor(makeEditor(backend));
        QVERIFY(editor);
        editor->setProperty("text", QStringLiteral("original"));
        QVERIFY(backend.editorTextChanged());
        backend.saveAs(QUrl::fromLocalFile(path));

        // The file changes without the watcher noticing; the pre-save check
        // catches it.
        QSignalSpy externalSpy(&backend, &Backend::externalChangeDetected);
        writeFileUnwatched(backend, path, "theirs");
        editor->setProperty("text", QStringLiteral("mine"));
        QVERIFY(backend.editorTextChanged());
        QTRY_VERIFY(externalSpy.count() >= 1);

        // Undoing back to the old text is not a return to what is on disk.
        editor->setProperty("text", QStringLiteral("original"));
        QVERIFY(backend.editorTextChanged());
        QVERIFY(backend.modified());
        backend.discardRecovery();
    }

    void doesNotAutoSaveARecoveredDraftOverItsFile() {
        QTemporaryDir directory;
        QVERIFY(directory.isValid());
        const QString path = directory.filePath(QStringLiteral("recovered.md"));
        const QUrl url = QUrl::fromLocalFile(path);

        {
            // A session that ends without saving leaves a recovery draft.
            Backend crashed;
            QScopedPointer<QObject> editor(makeEditor(crashed));
            QVERIFY(editor);
            crashed.saveAs(url);
            editor->setProperty("text", QStringLiteral("draft"));
            crashed.m_autoSaveSuspended = true; // stand in for a crash before auto-save
            QVERIFY(crashed.editorTextChanged());
            QTest::qWait(1000);
        }
        QCOMPARE(readFile(path), QByteArray());

        // The file moves on before Omawrite comes back.
        writeFile(path, "newer on disk");

        // Earlier tests may have left drafts of their own; claim until ours.
        for (int attempt = 0; attempt < 100; ++attempt) {
            Backend restored;
            QScopedPointer<QObject> editor(makeEditor(restored));
            QVERIFY(editor);
            if (restored.fileUrl() != url) {
                restored.discardRecovery();
                continue;
            }

            QCOMPARE(editor->property("text").toString(), QStringLiteral("draft"));
            editor->setProperty("text", QStringLiteral("draft, edited"));
            QVERIFY(restored.editorTextChanged());
            QTest::qWait(1200);
            QCOMPARE(readFile(path), QByteArray("newer on disk"));
            QVERIFY(restored.modified());

            restored.save();
            QCOMPARE(readFile(path), QByteArray("draft, edited"));
            return;
        }
        QFAIL("The recovery draft was not restored.");
    }

    void revertsEmptyDocumentToCleanState() {
        Backend backend;
        QQuickTextDocument *quickDocument = attachTextEdit(&backend);
        QVERIFY(quickDocument);

        QVERIFY(!backend.modified());

        quickDocument->textDocument()->setPlainText(QStringLiteral("hello"));
        QVERIFY(backend.editorTextChanged());
        QVERIFY(backend.modified());

        quickDocument->textDocument()->setPlainText(QString());
        QVERIFY(backend.editorTextChanged());
        QVERIFY(!backend.modified());
    }

    void revertsSavedDocumentToCleanState() {
        QTemporaryDir directory;
        QVERIFY(directory.isValid());

        const QString path = directory.filePath(QStringLiteral("doc.md"));
        QFile file(path);
        QVERIFY(file.open(QIODevice::WriteOnly | QIODevice::Text));
        QCOMPARE(file.write("hello"), qint64(5));
        file.close();

        Backend backend;
        QQuickTextDocument *quickDocument = attachTextEdit(&backend);
        QVERIFY(quickDocument);

        backend.open(QUrl::fromLocalFile(path));
        QVERIFY(!backend.modified());

        quickDocument->textDocument()->setPlainText(QStringLiteral("hello world"));
        QVERIFY(backend.editorTextChanged());
        QVERIFY(backend.modified());

        quickDocument->textDocument()->setPlainText(QStringLiteral("hello"));
        QVERIFY(backend.editorTextChanged());
        QVERIFY(!backend.modified());
    }

    void keepsADocumentUnsavedAfterItsFileDisappears() {
        QTemporaryDir directory;
        QVERIFY(directory.isValid());

        const QString path = directory.filePath(QStringLiteral("gone.md"));
        QFile file(path);
        QVERIFY(file.open(QIODevice::WriteOnly | QIODevice::Text));
        QCOMPARE(file.write("hello"), qint64(5));
        file.close();

        Backend backend;
        QQuickTextDocument *quickDocument = attachTextEdit(&backend);
        QVERIFY(quickDocument);

        QSignalSpy externalChangeSpy(&backend, &Backend::externalChangeDetected);
        backend.open(QUrl::fromLocalFile(path));
        QVERIFY(!backend.modified());

        QVERIFY(QFile::remove(path));
        QTRY_COMPARE(externalChangeSpy.count(), 1);

        // The writer can dismiss the dialog without picking a version, so the
        // text the deleted file used to hold is not a saved state to return to.
        quickDocument->textDocument()->setPlainText(QStringLiteral("hello world"));
        QVERIFY(backend.editorTextChanged());
        quickDocument->textDocument()->setPlainText(QStringLiteral("hello"));
        QVERIFY(backend.editorTextChanged());
        QVERIFY(backend.modified());

        // Nor is emptying it: an empty document only reads as clean while there
        // is no file behind it.
        quickDocument->textDocument()->setPlainText(QString());
        QVERIFY(backend.editorTextChanged());
        QVERIFY(backend.modified());
    }

    void treatsAFileRemovedAndWrittenAgainAsChanged() {
        QTemporaryDir directory;
        QVERIFY(directory.isValid());
        const QString path = directory.filePath(QStringLiteral("replaced.md"));
        writeFile(path, "hello");

        Backend backend;
        QScopedPointer<QObject> editor(makeEditor(backend));
        QVERIFY(editor);
        backend.open(QUrl::fromLocalFile(path));
        QSignalSpy externalChangeSpy(&backend, &Backend::externalChangeDetected);

        // The watcher sees the file gone before it is written again.
        QVERIFY(QFile::remove(path));
        QTest::qWait(30);
        writeFile(path, "theirs");
        QTRY_COMPARE(externalChangeSpy.count(), 1);
        QCOMPARE(externalChangeSpy.first().at(0).toBool(), false);

        // The new file is watched, so later edits are noticed too.
        writeFile(path, "theirs, again");
        QTRY_COMPARE(externalChangeSpy.count(), 2);
        backend.reloadFromDisk();
        QCOMPARE(editor->property("text").toString(), QStringLiteral("theirs, again"));
    }

    void noticesARemovedFileComingBack() {
        QTemporaryDir directory;
        QVERIFY(directory.isValid());
        const QString path = directory.filePath(QStringLiteral("back.md"));
        writeFile(path, "hello");

        Backend backend;
        QScopedPointer<QObject> editor(makeEditor(backend));
        QVERIFY(editor);
        backend.open(QUrl::fromLocalFile(path));
        QSignalSpy externalChangeSpy(&backend, &Backend::externalChangeDetected);

        QVERIFY(QFile::remove(path));
        QTRY_COMPARE(externalChangeSpy.count(), 1);
        QCOMPARE(externalChangeSpy.last().at(0).toBool(), true);

        writeFile(path, "theirs");
        QTRY_COMPARE(externalChangeSpy.count(), 2);
        QCOMPARE(externalChangeSpy.last().at(0).toBool(), false);

        // And removed again before the writer answers.
        QVERIFY(QFile::remove(path));
        QTRY_COMPARE(externalChangeSpy.count(), 3);
        QCOMPARE(externalChangeSpy.last().at(0).toBool(), true);
    }

    void hidesReloadWhileTheFileIsRemoved() {
        const QString dialogPath = QFINDTESTDATA("../src/ExternalChangeDialog.qml");
        QVERIFY(!dialogPath.isEmpty());
        QQmlEngine engine;
        QQmlComponent component(&engine);
        component.setData("import QtQuick\n"
                          "Window {\n"
                          "    width: 600; height: 400; visible: true\n"
                          "    property alias dialog: dialog\n"
                          "    ExternalChangeDialog { id: dialog; deleted: true }\n"
                          "}\n",
                          QUrl::fromLocalFile(QFileInfo(dialogPath).dir().filePath(
                              QStringLiteral("Harness.qml"))));
        QScopedPointer<QObject> window(component.create());
        QVERIFY2(window, qPrintable(component.errorString()));
        QObject *dialog = window->property("dialog").value<QObject *>();
        QVERIFY(dialog);
        QVERIFY(QMetaObject::invokeMethod(dialog, "open"));
        QTRY_VERIFY(dialog->property("opened").toBool());
        QObject *reload = dialog->findChild<QObject *>(QStringLiteral("reloadButton"));
        QVERIFY(reload);

        QVERIFY(!reload->property("visible").toBool());
        dialog->setProperty("deleted", false);
        QVERIFY(reload->property("visible").toBool());

        // Removed while Reload has the focus: Enter keeps the text instead.
        QVERIFY(QMetaObject::invokeMethod(reload, "forceActiveFocus"));
        QTRY_VERIFY(reload->property("activeFocus").toBool());
        dialog->setProperty("deleted", true);
        QObject *keep = dialog->findChild<QObject *>(QStringLiteral("keepButton"));
        QVERIFY(keep);
        QTRY_VERIFY(keep->property("activeFocus").toBool());
    }

    void aiFetchesModelsAndPersistsSettings() {
        QTcpServer server;
        QVERIFY(server.listen(QHostAddress::LocalHost, 0));

        QString seenAuth;
        QString seenPath;
        QObject::connect(&server, &QTcpServer::newConnection, &server, [&]() {
            QTcpSocket *sock = server.nextPendingConnection();
            auto *buf = new QByteArray();
            QObject::connect(sock, &QTcpSocket::readyRead, sock, [sock, buf, &seenAuth, &seenPath]() {
                buf->append(sock->readAll());
                const int headerEnd = buf->indexOf("\r\n\r\n");
                if (headerEnd < 0)
                    return;
                const QString headers = QString::fromUtf8(buf->left(headerEnd));
                const QStringList lines = headers.split(QStringLiteral("\r\n"));
                if (!lines.isEmpty()) {
                    const QStringList parts = lines.first().split(QLatin1Char(' '));
                    if (parts.size() >= 2)
                        seenPath = parts.at(1);
                }
                for (const QString &line : lines) {
                    if (line.startsWith(QStringLiteral("Authorization:"), Qt::CaseInsensitive))
                        seenAuth = line.mid(14).trimmed();
                }

                const QByteArray payload = R"({"data":[{"id":"gpt-4o-mini"},{"id":"claude-3.5-haiku"},{"id":"gpt-4o-mini"}]})";
                const QByteArray response =
                    "HTTP/1.1 200 OK\r\n"
                    "Content-Type: application/json\r\n"
                    "Connection: close\r\n"
                    "Content-Length: " + QByteArray::number(payload.size()) + "\r\n\r\n" + payload;
                sock->write(response);
                sock->flush();
                sock->disconnectFromHost();
                delete buf;
            });
        });

        const QString baseUrl = QStringLiteral("http://127.0.0.1:%1/v1").arg(server.serverPort());
        Backend backend;
        AiCompleter *ai = backend.ai();
        QVERIFY(ai);

        ai->fetchModels(baseUrl, QStringLiteral("sk-test-key"));
        QTRY_COMPARE(ai->fetchingModels(), false);
        QCOMPARE(seenPath, QStringLiteral("/v1/models"));
        QCOMPARE(seenAuth, QStringLiteral("Bearer sk-test-key"));
        QCOMPARE(ai->fetchError(), QString());
        QCOMPARE(ai->availableModels(),
                 QStringList({QStringLiteral("claude-3.5-haiku"), QStringLiteral("gpt-4o-mini")}));

        ai->configure(true, baseUrl + QStringLiteral("/"), QStringLiteral("sk-test-key"),
                      QStringLiteral("gpt-4o-mini"));
        QVERIFY(ai->active());
        QCOMPARE(ai->baseUrl(), baseUrl);

        // Fresh instance reloads persisted settings cleanly.
        AiCompleter reloaded;
        QCOMPARE(reloaded.enabled(), true);
        QCOMPARE(reloaded.baseUrl(), baseUrl);
        QCOMPARE(reloaded.apiKey(), QStringLiteral("sk-test-key"));
        QCOMPARE(reloaded.model(), QStringLiteral("gpt-4o-mini"));
        QVERIFY(reloaded.active());

        // Clear AI settings so later tests stay unaffected.
        ai->configure(false, QStringLiteral("https://api.openai.com/v1"), QString(), QString());
    }

    void aiGhostTextTabAcceptsFullAndCtrlRightAcceptsWordByWord() {
        QTcpServer server;
        QVERIFY(server.listen(QHostAddress::LocalHost, 0));

        int completionRequests = 0;
        QString seenModel;
        QString completionReply = QStringLiteral("fox jumps over the lazy dog.");

        QObject::connect(&server, &QTcpServer::newConnection, &server, [&]() {
            QTcpSocket *sock = server.nextPendingConnection();
            auto *buf = new QByteArray();
            QObject::connect(sock, &QTcpSocket::readyRead, sock,
                             [sock, buf, &completionRequests, &seenModel, &completionReply]() {
                buf->append(sock->readAll());
                const int headerEnd = buf->indexOf("\r\n\r\n");
                if (headerEnd < 0)
                    return;
                const QString headers = QString::fromUtf8(buf->left(headerEnd));
                if (headers.startsWith(QStringLiteral("GET "))) {
                    const QByteArray payload = R"({"data":[{"id":"fast-writer-model"}]})";
                    const QByteArray response =
                        "HTTP/1.1 200 OK\r\n"
                        "Content-Type: application/json\r\n"
                        "Connection: close\r\n"
                        "Content-Length: " + QByteArray::number(payload.size()) + "\r\n\r\n" + payload;
                    sock->write(response);
                    sock->flush();
                    sock->disconnectFromHost();
                    delete buf;
                    return;
                }
                int contentLength = 0;
                for (const QString &line : headers.split(QStringLiteral("\r\n"))) {
                    if (line.startsWith(QStringLiteral("Content-Length:"), Qt::CaseInsensitive))
                        contentLength = line.mid(15).trimmed().toInt();
                }
                const QByteArray body = buf->mid(headerEnd + 4);
                if (body.size() < contentLength)
                    return;

                ++completionRequests;
                const QJsonObject reqObj = QJsonDocument::fromJson(body).object();
                seenModel = reqObj.value(QStringLiteral("model")).toString();
                if (reqObj.contains(QStringLiteral("temperature"))
                        || reqObj.contains(QStringLiteral("max_tokens"))
                        || reqObj.contains(QStringLiteral("reasoning_effort")))
                    seenModel = QStringLiteral("UNEXPECTED_PARAM");

                const QJsonObject respObj{
                    {QStringLiteral("choices"), QJsonArray{
                        QJsonObject{{QStringLiteral("message"), QJsonObject{
                            {QStringLiteral("role"), QStringLiteral("assistant")},
                            {QStringLiteral("content"), completionReply},
                        }}},
                    }},
                };
                const QByteArray payload = QJsonDocument(respObj).toJson(QJsonDocument::Compact);
                const QByteArray response =
                    "HTTP/1.1 200 OK\r\n"
                    "Content-Type: application/json\r\n"
                    "Connection: close\r\n"
                    "Content-Length: " + QByteArray::number(payload.size()) + "\r\n\r\n" + payload;
                sock->write(response);
                sock->flush();
                sock->disconnectFromHost();
                delete buf;
            });
        });

        const QString baseUrl = QStringLiteral("http://127.0.0.1:%1/v1").arg(server.serverPort());

        // An empty temp vault has no seeded Welcome page for first-run
        // auto-open to file the blank editor under: the document stays
        // genuinely untitled, as this test assumes.
        QTemporaryDir vaultDir;
        QVERIFY(vaultDir.isValid());
        qputenv("NOTESMAX_VAULT_DIR", vaultDir.path().toUtf8());
        const auto restoreVaultEnv = qScopeGuard([] { qunsetenv("NOTESMAX_VAULT_DIR"); });

        Backend backend;
        backend.ai()->setDebounceMs(15);
        backend.ai()->configure(true, baseUrl, QStringLiteral("sk-inline"),
                                QStringLiteral("fast-writer-model"));

        const QString mainQmlPath = QFINDTESTDATA("../src/Main.qml");
        QVERIFY(!mainQmlPath.isEmpty());
        QQmlEngine engine;
        engine.rootContext()->setContextProperty(QStringLiteral("backend"), &backend);
        QQmlComponent component(&engine, QUrl::fromLocalFile(mainQmlPath));
        QVERIFY2(component.isReady(), qPrintable(component.errorString()));
        QScopedPointer<QObject> rootObj(component.create());
        QVERIFY2(rootObj, qPrintable(component.errorString()));
        auto *window = qobject_cast<QQuickWindow *>(rootObj.data());
        QVERIFY(window);
        window->show();
        QVERIFY(QTest::qWaitForWindowExposed(window));

        auto *editor = window->findChild<QQuickItem *>(QStringLiteral("sourceEditor"));
        QVERIFY(editor);
        QVERIFY(QMetaObject::invokeMethod(editor, "forceActiveFocus"));
        QTRY_VERIFY(editor->hasActiveFocus());

        const auto typeText = [window](const QByteArray &text) {
            for (char ch : text)
                QTest::keyClick(window, ch);
        };

        typeText("The quick brown ");
        QTRY_COMPARE(backend.ai()->suggestion(), QStringLiteral("fox jumps over the lazy dog."));
        QCOMPARE(completionRequests, 1);
        QCOMPARE(seenModel, QStringLiteral("fast-writer-model"));

        auto *ghostText = window->findChild<QQuickItem *>(QStringLiteral("aiGhostText"));
        QVERIFY(ghostText);
        QTRY_VERIFY(ghostText->property("visible").toBool());
        QVERIFY(ghostText->property("text").toString().startsWith(QStringLiteral("fox")));

        // Typing matching prefix consumes ghost text with zero extra network call.
        typeText("fo");
        QCOMPARE(backend.ai()->suggestion(), QStringLiteral("x jumps over the lazy dog."));
        QCOMPARE(completionRequests, 1);

        // Ctrl+Right accepts next word chunk ("x"), then next (" jumps").
        QTest::keyClick(window, Qt::Key_Right, Qt::ControlModifier);
        QCOMPARE(backend.documentText(), QStringLiteral("The quick brown fox"));
        QCOMPARE(backend.ai()->suggestion(), QStringLiteral(" jumps over the lazy dog."));
        QCOMPARE(completionRequests, 1);

        QTest::keyClick(window, Qt::Key_Right, Qt::ControlModifier);
        QCOMPARE(backend.documentText(), QStringLiteral("The quick brown fox jumps"));
        QCOMPARE(backend.ai()->suggestion(), QStringLiteral(" over the lazy dog."));
        QCOMPARE(completionRequests, 1);

        // Tab accepts the full remaining suggestion in one shot.
        QTest::keyClick(window, Qt::Key_Tab);
        QCOMPARE(backend.documentText(), QStringLiteral("The quick brown fox jumps over the lazy dog."));
        QCOMPARE(backend.ai()->hasSuggestion(), false);

        // Escape dismisses an active suggestion cleanly.
        completionReply = QStringLiteral(" And it stayed warm.");
        QTest::keyClick(window, Qt::Key_Space, Qt::ControlModifier);
        QTRY_COMPARE(backend.ai()->suggestion(), QStringLiteral(" And it stayed warm."));
        QTest::keyClick(window, Qt::Key_Escape);
        QCOMPARE(backend.ai()->hasSuggestion(), false);

        // Bare Right arrow at end of line accepts the full suggestion.
        completionReply = QStringLiteral(" All day long.");
        QTest::keyClick(window, Qt::Key_Space, Qt::ControlModifier);
        QTRY_COMPARE(backend.ai()->suggestion(), QStringLiteral(" All day long."));
        QTest::keyClick(window, Qt::Key_Right);
        QCOMPARE(backend.documentText(),
                 QStringLiteral("The quick brown fox jumps over the lazy dog. All day long."));
        QCOMPARE(backend.ai()->hasSuggestion(), false);

        // Moving mouse right accepts the suggestion; moving mouse left undoes it or dismisses!
        completionReply = QStringLiteral(" Every single time.");
        QTest::keyClick(window, Qt::Key_Space, Qt::ControlModifier);
        QTRY_COMPARE(backend.ai()->suggestion(), QStringLiteral(" Every single time."));
        const QPointF editorOrigin = editor->mapToScene(QPointF(0, 0));
        const int y = qRound(editorOrigin.y() + 24);
        const int x0 = qRound(editorOrigin.x() + 140);
        // Move left while suggestion is visible -> dismisses without inserting.
        QTest::mouseMove(window, QPoint(x0, y));
        QTest::mouseMove(window, QPoint(x0 - 50, y));
        QTest::mouseMove(window, QPoint(x0 - 110, y));
        QTRY_COMPARE(backend.ai()->hasSuggestion(), false);
        QCOMPARE(backend.documentText(),
                 QStringLiteral("The quick brown fox jumps over the lazy dog. All day long."));
        // Wait out cooldown, trigger again, move right -> accepts!
        QTest::qWait(480);
        QTest::keyClick(window, Qt::Key_Space, Qt::ControlModifier);
        QTRY_COMPARE(backend.ai()->suggestion(), QStringLiteral(" Every single time."));
        // The flick gate drops moves while the suggestion is provisional, and
        // a swallowed first move leaves only 70px of the 80px traverse.
        QTRY_VERIFY(!backend.ai()->provisional());
        completionReply = QString();
        const auto flickRightAccept = [&]() {
            QTest::mouseMove(window, QPoint(x0 - 100, y));
            QTest::mouseMove(window, QPoint(x0 - 40, y));
            QTest::mouseMove(window, QPoint(x0 + 30, y));
        };
        flickRightAccept();
        // Re-traverse if the first attempt was swallowed (provisional gate or
        // the 450ms flick window): waiting past the window makes the next
        // first move start a fresh traverse.
        for (int attempt = 0;
             attempt < 3
             && backend.documentText()
                    != QStringLiteral("The quick brown fox jumps over the lazy dog. "
                                      "All day long. Every single time.");
             ++attempt) {
            QTest::qWait(500);
            QTRY_VERIFY(!backend.ai()->provisional());
            flickRightAccept();
        }
        QTRY_COMPARE(backend.documentText(),
                     QStringLiteral("The quick brown fox jumps over the lazy dog. All day long. Every single time."));
        QCOMPARE(backend.ai()->hasSuggestion(), false);
        // Wait out accept cooldown, then move left -> undoes the accepted AI suggestion!
        QTest::qWait(420);
        QTest::mouseMove(window, QPoint(x0 + 20, y));
        QTest::mouseMove(window, QPoint(x0 - 40, y));
        QTest::mouseMove(window, QPoint(x0 - 100, y));
        QTRY_COMPARE(backend.documentText(),
                     QStringLiteral("The quick brown fox jumps over the lazy dog. All day long."));

        backend.ai()->configure(false, QStringLiteral("https://api.openai.com/v1"), QString(), QString());
    }

    // F2 (GHOSTF2AMEND Variant B): the flick anchor seeded during a
    // provisional stream must be cleared by onProvisionalChanged when
    // the stream settles, before any new mouse move — otherwise the
    // first post-final traverse inherits the stale anchor and accepts.
    void aiGhostFlickAnchorResetsOnProvisionalCleared() {
        QTcpServer server;
        QVERIFY(server.listen(QHostAddress::LocalHost, 0));

        int completionRequests = 0;
        QTcpSocket *heldSock = nullptr;
        QObject::connect(&server, &QTcpServer::newConnection, &server, [&]() {
            QTcpSocket *sock = server.nextPendingConnection();
            auto *buf = new QByteArray();
            QObject::connect(sock, &QTcpSocket::readyRead, sock,
                             [sock, buf, &completionRequests, &heldSock]() {
                buf->append(sock->readAll());
                const int headerEnd = buf->indexOf("\r\n\r\n");
                if (headerEnd < 0)
                    return;
                const QString headers = QString::fromUtf8(buf->left(headerEnd));
                if (headers.startsWith(QStringLiteral("GET "))) {
                    const QByteArray payload = R"({"data":[]})";
                    const QByteArray response =
                        "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nConnection: close\r\n"
                        "Content-Length: " + QByteArray::number(payload.size()) + "\r\n\r\n" + payload;
                    sock->write(response);
                    sock->flush();
                    sock->disconnectFromHost();
                    delete buf;
                    return;
                }
                int contentLength = 0;
                for (const QString &line : headers.split(QStringLiteral("\r\n"))) {
                    if (line.startsWith(QStringLiteral("Content-Length:"), Qt::CaseInsensitive))
                        contentLength = line.mid(15).trimmed().toInt();
                }
                if (buf->mid(headerEnd + 4).size() < contentLength)
                    return;
                const int requestNumber = ++completionRequests;
                if (requestNumber == 1) {
                    const QJsonObject respObj{
                        {QStringLiteral("choices"), QJsonArray{
                            QJsonObject{{QStringLiteral("message"), QJsonObject{
                                {QStringLiteral("role"), QStringLiteral("assistant")},
                                {QStringLiteral("content"), QStringLiteral("fox jumps over the lazy dog.")},
                            }}},
                        }},
                    };
                    const QByteArray payload = QJsonDocument(respObj).toJson(QJsonDocument::Compact);
                    const QByteArray response =
                        "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nConnection: close\r\n"
                        "Content-Length: " + QByteArray::number(payload.size()) + "\r\n\r\n" + payload;
                    sock->write(response);
                    sock->flush();
                    sock->disconnectFromHost();
                    delete buf;
                    return;
                }
                // Request 2: held stream — first chunk now, rest on release.
                sock->write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n");
                sock->write(R"(data: {"choices":[{"delta":{"content":"still streaming"}}]})" "\n\n");
                sock->flush();
                heldSock = sock;
                delete buf;
            });
        });

        const auto releaseHeldStream = [&]() {
            QVERIFY(heldSock);
            heldSock->write(R"(data: {"choices":[{"delta":{"content":" onward"}}]})" "\n\n");
            heldSock->flush();
            heldSock->write("data: [DONE]\n\n");
            heldSock->flush();
            heldSock->disconnectFromHost();
            heldSock = nullptr;
        };

        const QString baseUrl = QStringLiteral("http://127.0.0.1:%1/v1").arg(server.serverPort());

        QTemporaryDir vaultDir;
        QVERIFY(vaultDir.isValid());
        qputenv("NOTESMAX_VAULT_DIR", vaultDir.path().toUtf8());
        const auto restoreVaultEnv = qScopeGuard([] { qunsetenv("NOTESMAX_VAULT_DIR"); });

        Backend backend;
        backend.ai()->setDebounceMs(15);
        backend.ai()->configure(true, baseUrl, QStringLiteral("sk-inline"),
                                QStringLiteral("fast-writer-model"));
        backend.ai()->setMouseFlickAccept(true);

        const QString mainQmlPath = QFINDTESTDATA("../src/Main.qml");
        QVERIFY(!mainQmlPath.isEmpty());
        QQmlEngine engine;
        engine.rootContext()->setContextProperty(QStringLiteral("backend"), &backend);
        QQmlComponent component(&engine, QUrl::fromLocalFile(mainQmlPath));
        QVERIFY2(component.isReady(), qPrintable(component.errorString()));
        QScopedPointer<QObject> rootObj(component.create());
        QVERIFY2(rootObj, qPrintable(component.errorString()));
        auto *window = qobject_cast<QQuickWindow *>(rootObj.data());
        QVERIFY(window);
        window->show();
        QVERIFY(QTest::qWaitForWindowExposed(window));
        window->resize(1280, 800);

        auto *editor = window->findChild<QQuickItem *>(QStringLiteral("sourceEditor"));
        QVERIFY(editor);
        QVERIFY(QMetaObject::invokeMethod(editor, "forceActiveFocus"));
        QTRY_VERIFY(editor->hasActiveFocus());

        const auto typeText = [window](const QByteArray &text) {
            for (char ch : text)
                QTest::keyClick(window, ch);
        };

        // Leg 0: undoable accept by Tab (no flick cooldown is burned).
        typeText("The quick brown ");
        QTRY_COMPARE(backend.ai()->suggestion(), QStringLiteral("fox jumps over the lazy dog."));
        QTRY_VERIFY(!backend.ai()->provisional());
        QCOMPARE(completionRequests, 1);
        QTest::keyClick(window, Qt::Key_Tab);
        QCOMPARE(backend.documentText(), QStringLiteral("The quick brown fox jumps over the lazy dog."));
        QCOMPARE(editor->property("lastAiAcceptText").toString(),
                 QStringLiteral("fox jumps over the lazy dog."));
        QCOMPARE(editor->property("lastAiAcceptEnd").toInt(),
                 QStringLiteral("The quick brown fox jumps over the lazy dog.").size());
        QVERIFY(backend.ai()->mouseFlickAccept());
        const double flickCooldownBefore = editor->property("aiFlickCooldownUntil").toDouble();
        QCOMPARE(flickCooldownBefore, 0.0);

        // Leg 1: held provisional ghost at the same caret.
        QTest::keyClick(window, Qt::Key_Space, Qt::ControlModifier);
        QTRY_COMPARE(backend.ai()->suggestion(), QStringLiteral(" still streaming"));
        QVERIFY(backend.ai()->provisional());
        QCOMPARE(completionRequests, 2);
        auto *ghostLayer = window->findChild<QQuickItem *>(QStringLiteral("aiGhostLayer"));
        QVERIFY(ghostLayer);
        QTRY_VERIFY(ghostLayer->property("activeGhost").toBool());
        QTRY_VERIFY(editor->property("width").toDouble() > 380);

        const QPointF editorOrigin = editor->mapToScene(QPointF(0, 0));
        const int y = qRound(editorOrigin.y() + 24);
        const int x0 = qRound(editorOrigin.x() + 140);

        // Variant B: seed the flick state a provisional traverse leaves.
        editor->setProperty("aiFlickStartX", 140.0);
        editor->setProperty("aiFlickStartY", 24.0);
        editor->setProperty("aiFlickLastX", 190.0);
        editor->setProperty("aiFlickDir", 1);
        editor->setProperty("aiFlickStartMs",
                            static_cast<double>(QDateTime::currentMSecsSinceEpoch()));
        QCOMPARE(editor->property("aiFlickStartX").toDouble(), 140.0);
        QCOMPARE(editor->property("aiFlickDir").toInt(), 1);
        QVERIFY(editor->property("aiFlickStartMs").toDouble() > 0.0);

        // Settle with zero mouse events; F2 clears the anchor directly.
        releaseHeldStream();
        QTRY_COMPARE(backend.ai()->suggestion(), QStringLiteral(" still streaming onward"));
        QTRY_VERIFY(!backend.ai()->provisional());
        QTRY_VERIFY(!backend.ai()->loading());
        QVERIFY(ghostLayer->property("activeGhost").toBool());
        QCOMPARE(editor->property("aiFlickStartX").toDouble(), -1.0);
        QCOMPARE(editor->property("aiFlickStartY").toDouble(), -1.0);
        QCOMPARE(editor->property("aiFlickLastX").toDouble(), -1.0);
        QCOMPARE(editor->property("aiFlickDir").toInt(), 0);
        QCOMPARE(editor->property("aiFlickStartMs").toDouble(), 0.0);

        // One post-final move only re-anchors (dx vs reset anchor is nil).
        QTest::mouseMove(window, QPoint(x0 + 140, y));
        QCOMPARE(backend.documentText(), QStringLiteral("The quick brown fox jumps over the lazy dog."));
        QVERIFY(backend.ai()->hasSuggestion());
        QCOMPARE(backend.ai()->suggestion(), QStringLiteral(" still streaming onward"));
        QCOMPARE(editor->property("aiFlickCooldownUntil").toDouble(), flickCooldownBefore);
        QCOMPARE(editor->property("lastAiAcceptText").toString(),
                 QStringLiteral("fox jumps over the lazy dog."));
        QCOMPARE(editor->property("aiFlickStartX").toDouble(), 280.0);

        // Positive control: a fresh >=80px traverse accepts.
        QTest::mouseMove(window, QPoint(x0 + 230, y));
        QTRY_COMPARE(backend.documentText(),
                     QStringLiteral("The quick brown fox jumps over the lazy dog. still streaming onward"));
        QCOMPARE(backend.ai()->hasSuggestion(), false);
        QVERIFY(editor->property("aiFlickCooldownUntil").toDouble() > flickCooldownBefore);

        backend.ai()->configure(false, QStringLiteral("https://api.openai.com/v1"), QString(), QString());
    }

    void aiSanitizesOverlapsReasoningTagsAndSentenceCap() {
        QCOMPARE(AiCompleter::sanitizeSuggestion(
                     QStringLiteral("<think>hmm</think> going to the store. Then we walked home."),
                     QStringLiteral("I was "), QString()),
                 QStringLiteral("going to the store."));

        QCOMPARE(AiCompleter::sanitizeSuggestion(
                     QStringLiteral("brown fox jumps"),
                     QStringLiteral("The quick brown "), QString()),
                 QStringLiteral("fox jumps"));

        QCOMPARE(AiCompleter::sanitizeSuggestion(
                     QStringLiteral(" fast and smooth"),
                     QStringLiteral("typing"), QStringLiteral(" and smooth")),
                 QStringLiteral(" fast"));

        QCOMPARE(AiCompleter::extractNextWordChunk(QStringLiteral(" the, quick.")),
                 QStringLiteral(" the,"));
        QCOMPARE(AiCompleter::extractNextWordChunk(QStringLiteral(" quick.")),
                 QStringLiteral(" quick."));

        // Missing leading space after a completed word is fixed automatically, while mid-word suffixes stay attached.
        QCOMPARE(AiCompleter::sanitizeSuggestion(
                     QStringLiteral("are you doing"),
                     QStringLiteral("how"), QString()),
                 QStringLiteral(" are you doing"));
        QCOMPARE(AiCompleter::sanitizeSuggestion(
                     QStringLiteral("ing a note"),
                     QStringLiteral("I am writ"), QString()),
                 QStringLiteral("ing a note"));

        // Em dashes and en dashes are replaced cleanly (ASD-STE100 plain style).
        QCOMPARE(AiCompleter::sanitizeSuggestion(
                     QStringLiteral("works — very fast"),
                     QStringLiteral("this "), QString()),
                 QStringLiteral("works, very fast"));

        // /models reasoning effort discovery selects lowest allowed effort else none (empty).
        QHash<QString, QString> efforts;
        const QByteArray modelsJson = R"({
            "data": [
                {"id": "m-low", "reasoning_efforts": ["high", "medium", "low"]},
                {"id": "m-min", "reasoning": {"supported_efforts": ["low", "minimal"]}},
                {"id": "m-none", "supported_reasoning_efforts": ["none", "low"]},
                {"id": "m-plain"}
            ]
        })";
        QString parseErr;
        const QStringList parsed = AiCompleter::parseModelsResponse(modelsJson, &parseErr, &efforts);
        QCOMPARE(parseErr, QString());
        QCOMPARE(parsed.size(), 4);
        QCOMPARE(efforts.value(QStringLiteral("m-low")), QStringLiteral("low"));
        QCOMPARE(efforts.value(QStringLiteral("m-min")), QStringLiteral("minimal"));
        QCOMPARE(efforts.value(QStringLiteral("m-none")), QStringLiteral("none"));
        QCOMPARE(efforts.contains(QStringLiteral("m-plain")), false);
    }

    void aiSettingsDialogLaysOutWithoutOverlap() {
        Backend backend;
        const QString mainQmlPath = QFINDTESTDATA("../src/Main.qml");
        QVERIFY(!mainQmlPath.isEmpty());
        QQmlEngine engine;
        engine.rootContext()->setContextProperty(QStringLiteral("backend"), &backend);
        QQmlComponent component(&engine, QUrl::fromLocalFile(mainQmlPath));
        QVERIFY2(component.isReady(), qPrintable(component.errorString()));
        QScopedPointer<QObject> rootObj(component.create());
        QVERIFY2(rootObj, qPrintable(component.errorString()));
        auto *window = qobject_cast<QQuickWindow *>(rootObj.data());
        QVERIFY(window);
        window->resize(1024, 768);
        window->show();
        QVERIFY(QTest::qWaitForWindowExposed(window));

        auto *dialog = window->findChild<QObject *>(QStringLiteral("aiSettingsDialog"));
        QVERIFY(dialog);
        QVERIFY(QMetaObject::invokeMethod(dialog, "open"));
        QTRY_VERIFY(dialog->property("opened").toBool());

        auto *header = dialog->property("header").value<QQuickItem *>();
        auto *content = dialog->property("contentItem").value<QQuickItem *>();
        auto *footer = dialog->property("footer").value<QQuickItem *>();
        QVERIFY(header && content && footer);

        const QRectF headerRect = header->mapRectToScene(header->boundingRect());
        const QRectF contentRect = content->mapRectToScene(content->boundingRect());
        const QRectF footerRect = footer->mapRectToScene(footer->boundingRect());

        QVERIFY2(headerRect.height() >= 40,
                 qPrintable(QStringLiteral("header height=%1").arg(headerRect.height())));
        QVERIFY2(footerRect.height() >= 40,
                 qPrintable(QStringLiteral("footer height=%1").arg(footerRect.height())));
        QVERIFY2(headerRect.bottom() <= contentRect.top() + 0.5,
                 qPrintable(QStringLiteral("header bottom=%1 overlaps content top=%2")
                                .arg(headerRect.bottom()).arg(contentRect.top())));
        QVERIFY2(contentRect.bottom() <= footerRect.top() + 0.5,
                 qPrintable(QStringLiteral("content bottom=%1 overlaps footer top=%2")
                                .arg(contentRect.bottom()).arg(footerRect.top())));
        QVERIFY2(contentRect.height() >= 300,
                 qPrintable(QStringLiteral("content height=%1").arg(contentRect.height())));

        // Controls button inside the AI dialog switches to the shortcuts/controls guide.
        auto *controlsButton = dialog->findChild<QQuickItem *>(QStringLiteral("aiControlsButton"));
        auto *shortcutsDialog = window->findChild<QObject *>(QStringLiteral("shortcutsDialog"));
        QVERIFY(controlsButton && shortcutsDialog);
        QVERIFY(QMetaObject::invokeMethod(controlsButton, "clicked"));
        QTRY_VERIFY(shortcutsDialog->property("opened").toBool());
        QVERIFY(QMetaObject::invokeMethod(shortcutsDialog, "close"));
        QTRY_VERIFY(!shortcutsDialog->property("visible").toBool());

        // Footer '?' button also opens the controls/shortcuts guide directly.
        auto *helpButton = window->findChild<QQuickItem *>(QStringLiteral("helpButton"));
        QVERIFY(helpButton);
        QVERIFY(QMetaObject::invokeMethod(helpButton, "clicked"));
        QTRY_VERIFY(shortcutsDialog->property("opened").toBool());
        QVERIFY(QMetaObject::invokeMethod(shortcutsDialog, "close"));
        QTRY_VERIFY(!shortcutsDialog->property("visible").toBool());

        // Re-open AI dialog, fill fields, click Save with a real mouse click, and verify it saves & closes.
        backend.ai()->setEnabled(true);
        QVERIFY(QMetaObject::invokeMethod(dialog, "open"));
        QTRY_VERIFY(dialog->property("opened").toBool());
        auto *baseUrlInput = dialog->findChild<QQuickItem *>(QStringLiteral("aiBaseUrlInput"));
        auto *apiKeyInput = dialog->findChild<QQuickItem *>(QStringLiteral("aiApiKeyInput"));
        auto *modelInput = dialog->findChild<QQuickItem *>(QStringLiteral("aiModelInput"));
        auto *mouseToggle = dialog->findChild<QQuickItem *>(QStringLiteral("aiMouseFlickToggle"));
        auto *saveButton = dialog->findChild<QQuickItem *>(QStringLiteral("aiSaveButton"));
        QVERIFY(baseUrlInput && apiKeyInput && modelInput && mouseToggle && saveButton);

        baseUrlInput->setProperty("text", QStringLiteral("https://openrouter.ai/api/v1"));
        apiKeyInput->setProperty("text", QStringLiteral("sk-or-test-123"));
        modelInput->setProperty("text", QStringLiteral("openai/gpt-4o-mini"));

        const QPoint togglePt = mouseToggle->mapToScene(
            QPointF(mouseToggle->width() / 2.0, mouseToggle->height() / 2.0)).toPoint();
        QTest::mouseClick(window, Qt::LeftButton, Qt::NoModifier, togglePt);

        const QPoint savePt = saveButton->mapToScene(
            QPointF(saveButton->width() / 2.0, saveButton->height() / 2.0)).toPoint();
        QTest::mouseClick(window, Qt::LeftButton, Qt::NoModifier, savePt);

        QTRY_VERIFY(!dialog->property("visible").toBool());
        QCOMPARE(backend.ai()->baseUrl(), QStringLiteral("https://openrouter.ai/api/v1"));
        QCOMPARE(backend.ai()->apiKey(), QStringLiteral("sk-or-test-123"));
        QCOMPARE(backend.ai()->model(), QStringLiteral("openai/gpt-4o-mini"));
        QCOMPARE(backend.ai()->mouseFlickAccept(), false);
        QCOMPARE(backend.ai()->active(), true);

        backend.ai()->setMouseFlickAccept(true);
        backend.ai()->configure(false, QStringLiteral("https://api.openai.com/v1"), QString(), QString());
    }

    void builtInThemesAndSwirlBuckBackdropPersist() {
        QSettings().remove(QStringLiteral("appearance/theme"));
        QSettings().remove(QStringLiteral("appearance/wallpaper"));

        QTemporaryDir cleanHome;
        QVERIFY(cleanHome.isValid());
        const QByteArray oldHome = qgetenv("HOME");
        qputenv("HOME", cleanHome.path().toUtf8());
        auto restoreHome = qScopeGuard([&]() { qputenv("HOME", oldHome); });

        Backend backend;
        QVERIFY(backend.availableThemes().size() >= 15);
        QCOMPARE(backend.themeId(), QStringLiteral("swirl-buck"));
        QCOMPARE(backend.darkMode(), true);
        QCOMPARE(backend.themeWallpaper(), true);
        QCOMPARE(backend.themeBackground(), QStringLiteral("#141216"));

        backend.setThemeId(QStringLiteral("flexoki-light"));
        QCOMPARE(backend.themeId(), QStringLiteral("flexoki-light"));
        QCOMPARE(backend.darkMode(), false);
        QCOMPARE(backend.themeBackground(), QStringLiteral("#fffcf0"));
        QCOMPARE(backend.themeWallpaper(), false);

        backend.setThemeWallpaper(true);
        QCOMPARE(backend.themeWallpaper(), true);

        Backend reloaded;
        QCOMPARE(reloaded.themeId(), QStringLiteral("flexoki-light"));
        QCOMPARE(reloaded.darkMode(), false);
        QCOMPARE(reloaded.themeWallpaper(), true);

        QSettings().remove(QStringLiteral("appearance/theme"));
        QSettings().remove(QStringLiteral("appearance/wallpaper"));
    }

    void renderedHeadingsTagsWikilinksTasksQuotes() {
        QTextDocument document;
        QFont baseFont(QStringLiteral("Monospace"));
        baseFont.setPixelSize(20);
        document.setDefaultFont(baseFont);
        document.setTextWidth(600);
        document.setPlainText(
            QStringLiteral("# Title One\n\n"
                           "Text with #evergreen tag and [[Welcome]] link\n\n"
                           "- [x] done thing\n"
                           "- [ ] open thing\n\n"
                           "> quoted words here\n\n"
                           "## Second Heading\n"));
        MarkdownHighlighter highlighter(&document);
        highlighter.setTheme(false, QStringLiteral("#101010"), QStringLiteral("#eeeeee"),
                             QStringLiteral("#428bca"), QStringLiteral("#1d1d1d"));
        document.documentLayout()->documentSize();

        const auto formatAt = [&document](int lineIdx, const QString &needle) {
            const QTextBlock block = document.findBlockByNumber(lineIdx);
            const int off = block.text().indexOf(needle);
            if (off < 0)
                return QTextCharFormat();
            for (const QTextLayout::FormatRange &range : block.layout()->formats()) {
                if (off >= range.start && off < range.start + range.length)
                    return range.format;
            }
            return QTextCharFormat();
        };

        // Scaled headings from the pixel-sized editor font.
        QCOMPARE(formatAt(0, QStringLiteral("Title")).font().pixelSize(), 34);
        QCOMPARE(formatAt(9, QStringLiteral("Second")).font().pixelSize(), 28);

        // Tags take the accent colour; wikilinks are accent + underlined.
        QCOMPARE(formatAt(2, QStringLiteral("#evergreen")).foreground().color(),
                 QColor(QStringLiteral("#428bca")));
        const QTextCharFormat wikiFormat = formatAt(2, QStringLiteral("Welcome"));
        QCOMPARE(wikiFormat.foreground().color(), QColor(QStringLiteral("#428bca")));
        QVERIFY(wikiFormat.fontUnderline());

        // Completed task text is struck through; open task text is not.
        QVERIFY(formatAt(4, QStringLiteral("done thing")).fontStrikeOut());
        QVERIFY(!formatAt(5, QStringLiteral("open thing")).fontStrikeOut());

        // Quotes use a blended foreground, not the old marker grey.
        QVERIFY(formatAt(7, QStringLiteral("quoted")).foreground().color()
                != QColor(QStringLiteral("#4f525a")));
    }

    void renderedTableFormats() {
        QTextDocument document;
        document.setPlainText(QStringLiteral("| Name | Value |\n"
                                               "| --- | --- |\n"
                                               "| alpha | 1 |\n"
                                               "| beta | 2 |"));
        MarkdownHighlighter highlighter(&document);
        highlighter.setTheme(true, QStringLiteral("#101010"), QStringLiteral("#eeeeee"),
                             QStringLiteral("#5584aa"), QStringLiteral("#23372b"));
        document.documentLayout()->documentSize();

        // Multi-block form of highlightedFormats: formats per character, per block.
        const auto formatsForBlock = [&document](int blockNumber) {
            const QTextBlock block = document.findBlockByNumber(blockNumber);
            QList<QTextCharFormat> formats(block.text().length());
            for (const QTextLayout::FormatRange &range : block.layout()->formats()) {
                for (int i = range.start; i < range.start + range.length; ++i)
                    formats[i] = range.format;
            }
            return formats;
        };
        const auto formatAt = [&document](int blockNumber, const QString &needle) {
            const QTextBlock block = document.findBlockByNumber(blockNumber);
            const int off = block.text().indexOf(needle);
            if (off < 0)
                return QTextCharFormat();
            for (const QTextLayout::FormatRange &range : block.layout()->formats()) {
                if (off >= range.start && off < range.start + range.length)
                    return range.format;
            }
            return QTextCharFormat();
        };
        const auto pipePositions = [&document](int blockNumber) {
            const QString text = document.findBlockByNumber(blockNumber).text();
            QList<int> pipes;
            for (int i = 0; i < text.size(); ++i) {
                if (text.at(i) == QLatin1Char('|'))
                    pipes.append(i);
            }
            return pipes;
        };

        // Header cells are bold on a panel background; header pipes hide off-caret.
        const QTextCharFormat headerCell = formatAt(0, QStringLiteral("Name"));
        QCOMPARE(headerCell.fontWeight(), int(QFont::Bold));
        QVERIFY(headerCell.hasProperty(QTextFormat::BackgroundBrush));
        QVERIFY(headerCell.background().color().isValid());
        QVERIFY(headerCell.background().color() != QColor(QStringLiteral("#101010")));
        QVERIFY(!pipePositions(0).isEmpty());
        for (int pipe : pipePositions(0))
            QCOMPARE(formatsForBlock(0).at(pipe).fontPointSize(), 1.0);

        // The separator row is hidden off-caret, whole line.
        for (const QTextCharFormat &format : formatsForBlock(1))
            QCOMPARE(format.fontPointSize(), 1.0);

        // Data-row pipes hide off-caret; the cell text itself stays plain.
        for (int blockNumber : {2, 3}) {
            QVERIFY(!pipePositions(blockNumber).isEmpty());
            for (int pipe : pipePositions(blockNumber))
                QCOMPARE(formatsForBlock(blockNumber).at(pipe).fontPointSize(), 1.0);
        }
        QVERIFY(formatAt(2, QStringLiteral("alpha")).fontWeight() != QFont::Bold);
        QVERIFY(formatAt(3, QStringLiteral("beta")).fontWeight() != QFont::Bold);

        // On the caret line the pipes show faded instead of hidden.
        const QTextBlock dataBlock = document.findBlockByNumber(2);
        highlighter.setCaret(dataBlock.position()
                             + dataBlock.text().indexOf(QStringLiteral("alpha")));
        for (int pipe : pipePositions(2)) {
            const QTextCharFormat pipeFormat = formatsForBlock(2).at(pipe);
            QVERIFY(pipeFormat.fontPointSize() != 1.0);
            QVERIFY(pipeFormat.foreground().color().alphaF() < 1.0);
        }

        // The separator stays hidden while the caret is on a data row, and
        // moving the caret onto the header fades its pipes without losing
        // the header cells' bold panel.
        QCOMPARE(formatsForBlock(1).constFirst().fontPointSize(), 1.0);
        const QTextBlock headerBlock = document.findBlockByNumber(0);
        highlighter.setCaret(headerBlock.position()
                             + headerBlock.text().indexOf(QStringLiteral("Name")));
        for (int pipe : pipePositions(0)) {
            const QTextCharFormat pipeFormat = formatsForBlock(0).at(pipe);
            QVERIFY(pipeFormat.fontPointSize() != 1.0);
            QVERIFY(pipeFormat.foreground().color().alphaF() < 1.0);
        }
        QCOMPARE(formatAt(0, QStringLiteral("Name")).fontWeight(), int(QFont::Bold));
        QVERIFY(formatAt(0, QStringLiteral("Name")).hasProperty(QTextFormat::BackgroundBrush));
        for (int pipe : pipePositions(2))
            QCOMPARE(formatsForBlock(2).at(pipe).fontPointSize(), 1.0);
    }

    void vaultSearchTagsBacklinksAndRecent() {
        QTemporaryDir vaultDir;
        QVERIFY(vaultDir.isValid());
        qputenv("NOTESMAX_VAULT_DIR", vaultDir.path().toUtf8());
        const auto restoreEnv = qScopeGuard([] { qunsetenv("NOTESMAX_VAULT_DIR"); });

        const QDir root(vaultDir.path());
        QVERIFY(root.mkpath(QStringLiteral("Inbox")));
        QVERIFY(root.mkpath(QStringLiteral("Ideas")));
        const auto writePage = [&root](const QString &rel, const QString &content) {
            QFile file(root.filePath(rel));
            QVERIFY(file.open(QIODevice::WriteOnly | QIODevice::Truncate));
            file.write(content.toUtf8());
            file.close();
        };
        writePage(QStringLiteral("Inbox/Gamma.md"), QStringLiteral("# Gamma\n\nplain body\n"));
        QTest::qWait(5);
        writePage(QStringLiteral("Inbox/Alpha.md"),
                  QStringLiteral("# Alpha\n\n#ideas #project/x\nBody mentions [[Beta]] and unicornword.\n"));
        QTest::qWait(5);
        writePage(QStringLiteral("Ideas/Beta.md"),
                  QStringLiteral("# Beta\n\nLinks back [[Alpha]]\nAnother #ideas note\n"));

        VaultManager vault;
        vault.refresh();

        const auto pathsOf = [](const QVariantList &list) {
            QStringList out;
            for (const QVariant &entry : list)
                out << entry.toMap().value(QStringLiteral("path")).toString();
            out.sort();
            return out;
        };
        const auto pathsInOrder = [](const QVariantList &list) {
            QStringList out;
            for (const QVariant &entry : list)
                out << entry.toMap().value(QStringLiteral("path")).toString();
            return out;
        };

        const QVariantList bodyHit = vault.searchPages(QStringLiteral("unicornword"));
        QCOMPARE(pathsOf(bodyHit), QStringList({QStringLiteral("Inbox/Alpha.md")}));
        QVERIFY(bodyHit.first().toMap().value(QStringLiteral("snippet")).toString()
                    .contains(QStringLiteral("unicornword"), Qt::CaseInsensitive));

        QCOMPARE(pathsOf(vault.searchPages(QStringLiteral("ideas"))),
                 QStringList({QStringLiteral("Ideas/Beta.md"), QStringLiteral("Inbox/Alpha.md")}));
        QCOMPARE(pathsOf(vault.pagesForTag(QStringLiteral("ideas"))),
                 QStringList({QStringLiteral("Ideas/Beta.md"), QStringLiteral("Inbox/Alpha.md")}));
        QCOMPARE(pathsOf(vault.backlinksFor(QStringLiteral("Inbox/Alpha.md"))),
                 QStringList({QStringLiteral("Ideas/Beta.md")}));
        QCOMPARE(pathsOf(vault.outgoingLinksFor(QStringLiteral("Ideas/Beta.md"))),
                 QStringList({QStringLiteral("Inbox/Alpha.md")}));
        QCOMPARE(pathsInOrder(vault.recentPages(2)),
                 QStringList({QStringLiteral("Ideas/Beta.md"), QStringLiteral("Inbox/Alpha.md")}));

        bool sawIdeasTag = false;
        for (const QVariant &entry : vault.tags()) {
            const QVariantMap map = entry.toMap();
            if (map.value(QStringLiteral("tag")).toString() == QStringLiteral("#ideas")) {
                sawIdeasTag = true;
                QCOMPARE(map.value(QStringLiteral("count")).toInt(), 2);
            }
        }
        QVERIFY(sawIdeasTag);

        // An NFD-accented tag mints whole: the combining mark continues the
        // tag instead of truncating it at the mark ("cafe", not "café").
        const QString nfdTag = QStringLiteral("cafe") + QChar(0x0301);
        writePage(QStringLiteral("Inbox/NfdTag.md"),
                  QStringLiteral("# NfdTag\nBody #") + nfdTag + QStringLiteral(" note\n"));
        QTest::qWait(5);
        vault.refresh();
        bool sawNfdTag = false;
        for (const QVariant &entry : vault.tags()) {
            if (entry.toMap().value(QStringLiteral("tag")).toString()
                == QStringLiteral("#") + nfdTag) {
                sawNfdTag = true;
            }
        }
        QVERIFY(sawNfdTag);
        QCOMPARE(pathsOf(vault.pagesForTag(nfdTag)),
                 QStringList({QStringLiteral("Inbox/NfdTag.md")}));

        // A supplementary-plane combining mark (U+E0100, surrogate pair)
        // likewise continues the tag instead of truncating it.
        const QString astralMark = QString() + QChar(0xDB40) + QChar(0xDD00);
        const QString astralTag = QStringLiteral("cafe") + astralMark;
        writePage(QStringLiteral("Inbox/AstralTag.md"),
                  QStringLiteral("# AstralTag\nBody #") + astralTag + QStringLiteral(" note\n"));
        QTest::qWait(5);
        vault.refresh();
        QCOMPARE(pathsOf(vault.pagesForTag(astralTag)),
                 QStringList({QStringLiteral("Inbox/AstralTag.md")}));

        // Supplementary-plane rows (SUPPIMPL §7.2): mid-tag, Mc,
        // consecutive, BMP-to-astral, trim-at-pair, separator edge,
        // astral-cannot-start, non-mark truncation, astral-letter
        // residual (Option A), EOF-adjacent pair, and tag-scope search.
        const auto astral = [](char32_t cp) {
            return QString(QChar::highSurrogate(cp)) + QChar::lowSurrogate(cp);
        };
        const QString vs17 = astral(0xE0100);
        const QString vs18 = astral(0xE0101);
        const QString bassa = astral(0x16AF0);
        const QString musicalMc = astral(0x1D165);
        const QString grin = astral(0x1F600);
        const QString deseret = astral(0x10400);
        const QString cjk = astral(0x20000);
        const auto suppPage = [&](const QString &name, const QString &bodyTag) {
            writePage(QStringLiteral("Inbox/") + name + QStringLiteral(".md"),
                      QStringLiteral("# ") + name + QStringLiteral("\nBody #") + bodyTag
                          + QStringLiteral(" end\n"));
            QTest::qWait(5);
            vault.refresh();
            return QStringLiteral("Inbox/") + name + QStringLiteral(".md");
        };
        const auto sawTag = [&](const QString &tag) {
            for (const QVariant &entry : vault.tags()) {
                if (entry.toMap().value(QStringLiteral("tag")).toString()
                    == QStringLiteral("#") + tag)
                    return true;
            }
            return false;
        };
        {
            const QString page = suppPage(QStringLiteral("SuppS2"), QStringLiteral("ta") + bassa + QStringLiteral("ra"));
            QCOMPARE(pathsOf(vault.pagesForTag(QStringLiteral("ta") + bassa + QStringLiteral("ra"))), QStringList({page}));
            QVERIFY(sawTag(QStringLiteral("ta") + bassa + QStringLiteral("ra")));
        }
        {
            const QString page = suppPage(QStringLiteral("SuppS3"), QStringLiteral("cafe") + musicalMc);
            QCOMPARE(pathsOf(vault.pagesForTag(QStringLiteral("cafe") + musicalMc)), QStringList({page}));
            QVERIFY(sawTag(QStringLiteral("cafe") + musicalMc));
        }
        {
            const QString page = suppPage(QStringLiteral("SuppS4"), QStringLiteral("a") + vs17 + vs18);
            QCOMPARE(pathsOf(vault.pagesForTag(QStringLiteral("a") + vs17 + vs18)), QStringList({page}));
        }
        {
            const QString both = QStringLiteral("cafe") + QChar(0x0301) + vs17;
            const QString page = suppPage(QStringLiteral("SuppS4b"), both);
            QCOMPARE(pathsOf(vault.pagesForTag(both)), QStringList({page}));
        }
        {
            const QString page = suppPage(QStringLiteral("SuppS5"), QStringLiteral("cafe") + vs17 + QStringLiteral("-"));
            QVERIFY(pathsOf(vault.pagesForTag(QStringLiteral("cafe") + vs17)).contains(page));
        }
        {
            const QString page = suppPage(QStringLiteral("SuppS7"), QStringLiteral("a-") + vs17);
            QCOMPARE(pathsOf(vault.pagesForTag(QStringLiteral("a-") + vs17)), QStringList({page}));
        }
        {
            const QString page = suppPage(QStringLiteral("SuppS6"), vs17 + QStringLiteral("cafe #ok"));
            QCOMPARE(pathsOf(vault.pagesForTag(vs17 + QStringLiteral("cafe"))), QStringList());
            QVERIFY(pathsOf(vault.pagesForTag(QStringLiteral("ok"))).contains(page));
        }
        {
            const QString page = suppPage(QStringLiteral("SuppS9"),
                                          QStringLiteral("ab") + grin + QStringLiteral("cd"));
            QVERIFY(pathsOf(vault.pagesForTag(QStringLiteral("ab"))).contains(page));
            QCOMPARE(pathsOf(vault.pagesForTag(QStringLiteral("ab") + grin + QStringLiteral("cd"))),
                     QStringList());
        }
        {
            const QString page = suppPage(QStringLiteral("SuppS10"),
                                          QStringLiteral("ab") + deseret + QStringLiteral("cd"));
            QVERIFY(pathsOf(vault.pagesForTag(QStringLiteral("ab"))).contains(page));
            const QString cjkPage = suppPage(QStringLiteral("SuppS10b"), cjk + QStringLiteral(" x"));
            QCOMPARE(pathsOf(vault.pagesForTag(cjk)), QStringList());
            QVERIFY(!pathsOf(vault.pagesForTag(cjk)).contains(cjkPage));
        }
        {
            writePage(QStringLiteral("Inbox/SuppEof.md"),
                      QStringLiteral("# SuppEof\nBody #") + astralTag);
            QTest::qWait(5);
            vault.refresh();
            QVERIFY(pathsOf(vault.pagesForTag(astralTag)).contains(QStringLiteral("Inbox/SuppEof.md")));
        }
        {
            const QVariantList tagHits = vault.searchPages(QStringLiteral("tag:") + astralTag);
            QVERIFY(pathsOf(tagHits).contains(QStringLiteral("Inbox/AstralTag.md")));
            bool matchedInTag = false;
            for (const QVariant &entry : tagHits) {
                const QVariantMap map = entry.toMap();
                if (map.value(QStringLiteral("path")).toString() == QStringLiteral("Inbox/AstralTag.md"))
                    matchedInTag = map.value(QStringLiteral("matchedIn")).toString() == QStringLiteral("tag");
            }
            QVERIFY(matchedInTag);
        }

        // Pinned divergence: a lone combining mark hits the vault fast
        // path (raw contains) while the NFC editor matcher misses it;
        // the finder misses and the raw-line snippet (O3a) shows the
        // containing line.
        const QString loneMark = QString(QChar(0x0301));
        QCOMPARE(MarkdownHighlighter::findMatches(QStringLiteral("a") + loneMark, loneMark),
                 QList<int>());
        const QVariantList markHits = vault.searchPages(loneMark);
        QVERIFY(pathsOf(markHits).contains(QStringLiteral("Inbox/NfdTag.md")));
        for (const QVariant &entry : markHits) {
            const QVariantMap map = entry.toMap();
            if (map.value(QStringLiteral("path")).toString() == QStringLiteral("Inbox/NfdTag.md"))
                QCOMPARE(map.value(QStringLiteral("snippet")).toString(),
                         QStringLiteral("Body #cafe") + loneMark + QStringLiteral(" note"));
        }

        // Body-only pin: a page whose only mark is in body text (no tag)
        // is still returned by the fast path, with the raw line as snippet.
        const QString markOnlyBody = QStringLiteral("# MarkOnly\nbody a") + loneMark + QStringLiteral(" end\n");
        writePage(QStringLiteral("Inbox/MarkOnly.md"), markOnlyBody);
        QTest::qWait(5);
        vault.refresh();
        QVERIFY(pathsOf(vault.searchPages(loneMark)).contains(QStringLiteral("Inbox/MarkOnly.md")));
        QCOMPARE(MarkdownHighlighter::findMatches(markOnlyBody, loneMark), QList<int>());

        // Snippet-term preference (O3b): entry lookup by path; mark queries
        // hit many accumulated pages, so never exact pathsOf equality here.
        const auto entryOf = [](const QVariantList &list, const QString &path) {
            for (const QVariant &entry : list) {
                const QVariantMap map = entry.toMap();
                if (map.value(QStringLiteral("path")).toString() == path)
                    return map;
            }
            return QVariantMap();
        };

        // T1 isolated body pin: body-only mark hit, raw-line snippet.
        {
            const QVariantMap markOnly = entryOf(vault.searchPages(loneMark),
                                                 QStringLiteral("Inbox/MarkOnly.md"));
            QVERIFY(!markOnly.isEmpty());
            QCOMPARE(markOnly.value(QStringLiteral("matchedIn")).toString(), QStringLiteral("body"));
            QCOMPARE(markOnly.value(QStringLiteral("snippet")).toString(),
                     QStringLiteral("body a") + loneMark + QStringLiteral(" end"));
        }

        writePage(QStringLiteral("Inbox/MultiTerm.md"),
                  QStringLiteral("# MultiTerm\nzebraword a") + loneMark + QStringLiteral("\n"));
        QTest::qWait(5);
        vault.refresh();
        {
            const QVariantMap multi = entryOf(vault.searchPages(loneMark + QStringLiteral(" zebraword")),
                                              QStringLiteral("Inbox/MultiTerm.md"));
            QVERIFY(!multi.isEmpty());
            QCOMPARE(multi.value(QStringLiteral("matchedIn")).toString(), QStringLiteral("body"));
            QCOMPARE(multi.value(QStringLiteral("snippet")).toString(),
                     QStringLiteral("zebraword a") + loneMark);
        }

        // D1 query-order pin: under O3a the first term's raw line wins
        // (the lone-mark term snippets its containing line), not the
        // zebraword line the O3b-only stage produced.
        writePage(QStringLiteral("Inbox/MultiLine.md"),
                  QStringLiteral("# MultiLine\na") + loneMark + QStringLiteral(" leadline\nzebraword secondline\n"));
        QTest::qWait(5);
        vault.refresh();
        {
            const QVariantMap multiLine = entryOf(vault.searchPages(loneMark + QStringLiteral(" zebraword")),
                                                  QStringLiteral("Inbox/MultiLine.md"));
            QVERIFY(!multiLine.isEmpty());
            QCOMPARE(multiLine.value(QStringLiteral("snippet")).toString(),
                     QStringLiteral("a") + loneMark + QStringLiteral(" leadline"));
            const QVariantMap reversed = entryOf(vault.searchPages(QStringLiteral("zebraword ") + loneMark),
                                                 QStringLiteral("Inbox/MultiLine.md"));
            QVERIFY(!reversed.isEmpty());
            QCOMPARE(reversed.value(QStringLiteral("snippet")).toString(),
                     QStringLiteral("zebraword secondline"));
        }

        // Title fallback boundary: a scoped title term matching via the
        // page name (body mark-free, so no snippet term is claimed) keeps
        // the title fallback. (A heading-borne mark would sit in the body
        // text too and claim a body snippet instead — see BothMark below.)
        writePage(QStringLiteral("Inbox/TitleFallback.md"),
                  QStringLiteral("# HeadingText\nplainbodytext\n"));
        QTest::qWait(5);
        vault.refresh();
        {
            const QVariantMap titleMark = entryOf(vault.searchPages(QStringLiteral("title:TitleFallback")),
                                                  QStringLiteral("Inbox/TitleFallback.md"));
            QVERIFY(!titleMark.isEmpty());
            QCOMPARE(titleMark.value(QStringLiteral("matchedIn")).toString(), QStringLiteral("title"));
            QCOMPARE(titleMark.value(QStringLiteral("snippet")).toString(), QStringLiteral("HeadingText"));
        }

        // T2 raw-line window >160: ellipsis arithmetic on the raw offset.
        writePage(QStringLiteral("Inbox/LoneLong.md"),
                  QStringLiteral("# LoneLong\n") + QString(100, QLatin1Char('x')) + QStringLiteral(" a")
                      + loneMark + QStringLiteral(" ") + QString(100, QLatin1Char('y')) + QStringLiteral("\n"));
        QTest::qWait(5);
        vault.refresh();
        {
            const QVariantMap loneLong = entryOf(vault.searchPages(loneMark),
                                                 QStringLiteral("Inbox/LoneLong.md"));
            QVERIFY(!loneLong.isEmpty());
            const QString snippet = loneLong.value(QStringLiteral("snippet")).toString();
            QCOMPARE(snippet.size(), 166);
            QCOMPARE(snippet.at(63), QChar(0x0301));
            QVERIFY(snippet.startsWith(QStringLiteral("...")));
            QVERIFY(snippet.endsWith(QStringLiteral("...")));
        }

        // T3 aligned controls: finder hits snippet the original line.
        QCOMPARE(MarkdownHighlighter::findMatches(markOnlyBody, QStringLiteral("a") + loneMark),
                 QList<int>({16}));
        QCOMPARE(MarkdownHighlighter::findMatches(markOnlyBody, QString(QChar(0x00E1))),
                 QList<int>({16}));
        {
            const QVariantMap aligned = entryOf(vault.searchPages(QStringLiteral("a") + loneMark),
                                                QStringLiteral("Inbox/MarkOnly.md"));
            QVERIFY(!aligned.isEmpty());
            QCOMPARE(aligned.value(QStringLiteral("snippet")).toString(),
                     QStringLiteral("body a") + loneMark + QStringLiteral(" end"));
            // Composed á needle: raw indexOf misses the NFD body, so only
            // the finder path can snippet this line (raw-only mutant dies).
            const QVariantMap composed = entryOf(vault.searchPages(QString(QChar(0x00E1))),
                                                 QStringLiteral("Inbox/MarkOnly.md"));
            QVERIFY(!composed.isEmpty());
            QCOMPARE(composed.value(QStringLiteral("snippet")).toString(),
                     QStringLiteral("body a") + loneMark + QStringLiteral(" end"));
        }

        // T4 non-composing contrast: q+mark does not compose, finder hits.
        writePage(QStringLiteral("Inbox/ContrastQ.md"),
                  QStringLiteral("# ContrastQ\nq") + loneMark + QStringLiteral(" tail\n"));
        QTest::qWait(5);
        vault.refresh();
        QCOMPARE(MarkdownHighlighter::findMatches(QStringLiteral("q") + loneMark, loneMark),
                 QList<int>({1}));
        {
            const QVariantMap contrast = entryOf(vault.searchPages(loneMark),
                                                 QStringLiteral("Inbox/ContrastQ.md"));
            QVERIFY(!contrast.isEmpty());
            QCOMPARE(contrast.value(QStringLiteral("matchedIn")).toString(), QStringLiteral("body"));
            QCOMPARE(contrast.value(QStringLiteral("snippet")).toString(),
                     QStringLiteral("q") + loneMark + QStringLiteral(" tail"));
        }

        // T5 NFC-body asymmetry: precomposed á body misses the raw probe.
        writePage(QStringLiteral("Inbox/NfcBody.md"),
                  QStringLiteral("# NfcBody\n") + QString(QChar(0x00E1)) + QStringLiteral(" end\n"));
        QTest::qWait(5);
        vault.refresh();
        QVERIFY(!pathsOf(vault.searchPages(loneMark)).contains(QStringLiteral("Inbox/NfcBody.md")));
        QCOMPARE(MarkdownHighlighter::findMatches(QString(QChar(0x00E1)) + QStringLiteral(" end"), loneMark),
                 QList<int>());

        // T6 mark-leading needle: finder misses, raw line snippets.
        writePage(QStringLiteral("Inbox/MarkLead.md"),
                  QStringLiteral("# MarkLead\na") + loneMark + QStringLiteral("b end\n"));
        QTest::qWait(5);
        vault.refresh();
        QCOMPARE(MarkdownHighlighter::findMatches(QStringLiteral("a") + loneMark + QStringLiteral("b end"),
                                                  loneMark + QStringLiteral("b")),
                 QList<int>());
        {
            const QVariantMap markLead = entryOf(vault.searchPages(loneMark + QStringLiteral("b")),
                                                 QStringLiteral("Inbox/MarkLead.md"));
            QVERIFY(!markLead.isEmpty());
            QCOMPARE(markLead.value(QStringLiteral("matchedIn")).toString(), QStringLiteral("body"));
            QCOMPARE(markLead.value(QStringLiteral("snippet")).toString(),
                     QStringLiteral("a") + loneMark + QStringLiteral("b end"));
        }

        // T9 negation discriminator: the raw boolean is untouched by O3.
        QVERIFY(pathsOf(vault.searchPages(QStringLiteral("zebraword")))
                    .contains(QStringLiteral("Inbox/MultiTerm.md")));
        QVERIFY(!pathsOf(vault.searchPages(QStringLiteral("zebraword -") + loneMark))
                     .contains(QStringLiteral("Inbox/MultiTerm.md")));

        // T11 scoped term claims the body snippet: title matches via the
        // mark-bearing page name, body line carries the mark, so the
        // scoped term claims the snippet slot and the title fallback is
        // suppressed exactly as before O3.
        writePage(QStringLiteral("Inbox/A") + loneMark + QStringLiteral("Both.md"),
                  QStringLiteral("# HeadingWord\na") + loneMark + QStringLiteral(" bodyline\n"));
        QTest::qWait(5);
        vault.refresh();
        {
            const QVariantMap both = entryOf(vault.searchPages(QStringLiteral("title:") + loneMark),
                                             QStringLiteral("Inbox/A") + loneMark + QStringLiteral("Both.md"));
            QVERIFY(!both.isEmpty());
            QCOMPARE(both.value(QStringLiteral("matchedIn")).toString(), QStringLiteral("title"));
            QCOMPARE(both.value(QStringLiteral("snippet")).toString(),
                     QStringLiteral("a") + loneMark + QStringLiteral(" bodyline"));
        }

        // History snapshots capture pre-edit bytes and restore brings them back.
        vault.snapshotForHistory(QStringLiteral("Inbox/Alpha.md"));
        const QVariantList hist = vault.pageHistory(QStringLiteral("Inbox/Alpha.md"));
        QCOMPARE(hist.size(), 1);
        const QString versionId = hist.first().toMap().value(QStringLiteral("id")).toString();
        QVERIFY(!versionId.isEmpty());
        writePage(QStringLiteral("Inbox/Alpha.md"),
                  QStringLiteral("# Alpha\n\nrewritten without the old body\n"));
        QVERIFY(vault.restoreVersion(QStringLiteral("Inbox/Alpha.md"), versionId));
        QFile restoredFile(root.filePath(QStringLiteral("Inbox/Alpha.md")));
        QVERIFY(restoredFile.open(QIODevice::ReadOnly));
        QVERIFY(QString::fromUtf8(restoredFile.readAll()).contains(QStringLiteral("unicornword")));
        QVERIFY(vault.pageHistory(QStringLiteral("Inbox/Alpha.md")).size() >= 2);

        // Wikilink resolution: path form, bare name, heading form, missing.
        QCOMPARE(vault.resolveWikilink(QStringLiteral("Ideas/Beta"), QStringLiteral("Inbox/Alpha.md")),
                 QStringLiteral("Ideas/Beta.md"));
        QCOMPARE(vault.resolveWikilink(QStringLiteral("Beta#Heading"), QStringLiteral("Inbox/Alpha.md")),
                 QStringLiteral("Ideas/Beta.md"));
        QCOMPARE(vault.resolveWikilink(QStringLiteral("Nope"), QStringLiteral("Inbox/Alpha.md")),
                 QString());
    }

    void vaultGraphDataShape() {
        const auto restoreEnv = qScopeGuard([] { qunsetenv("NOTESMAX_VAULT_DIR"); });

        // Empty vault (existing-but-empty dir: refresh seeds nothing):
        // one map holding empty node and edge arrays.
        {
            QTemporaryDir emptyVaultDir;
            QVERIFY(emptyVaultDir.isValid());
            qputenv("NOTESMAX_VAULT_DIR", emptyVaultDir.path().toUtf8());

            VaultManager emptyVault;
            const QVariantList emptyGraph = emptyVault.graphData();
            QCOMPARE(emptyGraph.size(), 1);
            const QVariantMap emptyMap = emptyGraph.first().toMap();
            QVERIFY(emptyMap.value(QStringLiteral("nodes")).toList().isEmpty());
            QVERIFY(emptyMap.value(QStringLiteral("edges")).toList().isEmpty());
        }

        QTemporaryDir vaultDir;
        QVERIFY(vaultDir.isValid());
        qputenv("NOTESMAX_VAULT_DIR", vaultDir.path().toUtf8());

        const QDir root(vaultDir.path());
        QVERIFY(root.mkpath(QStringLiteral("Inbox")));
        QVERIFY(root.mkpath(QStringLiteral("Ideas")));
        const auto writePage = [&root](const QString &rel, const QString &content) {
            QFile file(root.filePath(rel));
            QVERIFY(file.open(QIODevice::WriteOnly | QIODevice::Truncate));
            file.write(content.toUtf8());
            file.close();
        };
        // Alpha links Beta twice (dedupe), Gamma once, itself (self-link
        // excluded) and a missing page (unresolved, omitted).
        writePage(QStringLiteral("Inbox/Alpha.md"),
                  QStringLiteral("# Alpha\n\nSee [[Beta]] and again [[Beta]], plus [[Gamma]], "
                                 "myself [[Alpha]] and [[MissingPage]].\n"));
        writePage(QStringLiteral("Ideas/Beta.md"),
                  QStringLiteral("# Beta\n\nLinks back [[Alpha]].\n"));
        writePage(QStringLiteral("Inbox/Gamma.md"),
                  QStringLiteral("# Gamma\n\nNo outgoing links.\n"));

        VaultManager vault;
        vault.refresh();

        const QVariantList graph = vault.graphData();
        QCOMPARE(graph.size(), 1);
        const QVariantMap graphMap = graph.first().toMap();
        const QVariantList nodes = graphMap.value(QStringLiteral("nodes")).toList();
        const QVariantList edges = graphMap.value(QStringLiteral("edges")).toList();
        QCOMPARE(nodes.size(), 3);

        QHash<QString, QVariantMap> nodeByPath;
        for (const QVariant &node : nodes)
            nodeByPath.insert(node.toMap().value(QStringLiteral("path")).toString(), node.toMap());
        QCOMPARE(nodeByPath.size(), 3);

        const QVariantMap alpha = nodeByPath.value(QStringLiteral("Inbox/Alpha.md"));
        QCOMPARE(alpha.value(QStringLiteral("title")).toString(), QStringLiteral("Alpha"));
        QCOMPARE(alpha.value(QStringLiteral("collection")).toString(), QStringLiteral("Inbox"));
        QCOMPARE(alpha.value(QStringLiteral("linksOut")).toInt(), 2);
        QCOMPARE(alpha.value(QStringLiteral("linksIn")).toInt(), 1);

        const QVariantMap beta = nodeByPath.value(QStringLiteral("Ideas/Beta.md"));
        QCOMPARE(beta.value(QStringLiteral("title")).toString(), QStringLiteral("Beta"));
        QCOMPARE(beta.value(QStringLiteral("collection")).toString(), QStringLiteral("Ideas"));
        QCOMPARE(beta.value(QStringLiteral("linksOut")).toInt(), 1);
        QCOMPARE(beta.value(QStringLiteral("linksIn")).toInt(), 1);

        const QVariantMap gamma = nodeByPath.value(QStringLiteral("Inbox/Gamma.md"));
        QCOMPARE(gamma.value(QStringLiteral("title")).toString(), QStringLiteral("Gamma"));
        QCOMPARE(gamma.value(QStringLiteral("linksOut")).toInt(), 0);
        QCOMPARE(gamma.value(QStringLiteral("linksIn")).toInt(), 1);

        QStringList edgeList;
        for (const QVariant &edge : edges) {
            const QVariantMap map = edge.toMap();
            const QString source = map.value(QStringLiteral("source")).toString();
            const QString target = map.value(QStringLiteral("target")).toString();
            QVERIFY(source != target);
            edgeList << source + QStringLiteral("->") + target;
        }
        edgeList.sort();
        QCOMPARE(edgeList, QStringList({QStringLiteral("Ideas/Beta.md->Inbox/Alpha.md"),
                                        QStringLiteral("Inbox/Alpha.md->Ideas/Beta.md"),
                                        QStringLiteral("Inbox/Alpha.md->Inbox/Gamma.md")}));
    }

    // B107 depth/case caps (scanVault): kMaxPageSegments=8 segments and
    // case-sensitive ".md" only, for daemon-walk parity. An 8-segment
    // page indexes (with folder/depth from its segments); 9-segment and
    // .MD pages are excluded from scan, collections and search.
    void vaultScanDepthAndCaseCaps() {
        QTemporaryDir vaultDir;
        QVERIFY(vaultDir.isValid());
        qputenv("NOTESMAX_VAULT_DIR", vaultDir.path().toUtf8());
        const auto restoreEnv = qScopeGuard([] { qunsetenv("NOTESMAX_VAULT_DIR"); });

        const QDir root(vaultDir.path());
        const auto writePage = [&root](const QString &rel, const QString &content) {
            const QString path = root.filePath(rel);
            QVERIFY(QDir().mkpath(QFileInfo(path).absolutePath()));
            QFile file(path);
            QVERIFY(file.open(QIODevice::WriteOnly | QIODevice::Truncate));
            file.write(content.toUtf8());
            file.close();
        };
        writePage(QStringLiteral("Col/TopPage.md"), QStringLiteral("# TopPage\n\ntopbodytoken\n"));
        writePage(QStringLiteral("Col/Sub/NestedPage.md"),
                  QStringLiteral("# NestedPage\n\nnestedbodytoken\n"));
        writePage(QStringLiteral("Col/Sub/Deeper/DeepPage.md"),
                  QStringLiteral("# DeepPage\n\ndeepbodytoken\n"));
        // 8 segments: Col + 6 folders + file -- the cap, still indexed.
        writePage(QStringLiteral("Col/D1/D2/D3/D4/D5/D6/DeepEight.md"),
                  QStringLiteral("# DeepEight\n\ndeepcap8token\n"));
        // 9 segments: over the cap (its D7 dir is never descended).
        writePage(QStringLiteral("Col/D1/D2/D3/D4/D5/D6/D7/DeepNine.md"),
                  QStringLiteral("# DeepNine\n\ndeepcap9token\n"));
        // Uppercase suffix: the scan's ".md" check is case-sensitive.
        writePage(QStringLiteral("Col/Upper.MD"), QStringLiteral("# Upper\n\nuppercasetoken9\n"));

        VaultManager vault;
        vault.refresh();

        const auto pathsOf = [](const QVariantList &list) {
            QStringList out;
            for (const QVariant &entry : list)
                out << entry.toMap().value(QStringLiteral("path")).toString();
            out.sort();
            return out;
        };

        QCOMPARE(pathsOf(vault.searchPages(QStringLiteral("deepcap8token"))),
                 QStringList({QStringLiteral("Col/D1/D2/D3/D4/D5/D6/DeepEight.md")}));
        QVERIFY(vault.searchPages(QStringLiteral("deepcap9token")).isEmpty());
        QVERIFY(vault.searchPages(QStringLiteral("uppercasetoken9")).isEmpty());
        QVERIFY(vault.searchPages(QStringLiteral("DeepNine")).isEmpty());

        QVariantMap colCollection;
        for (const QVariant &entry : vault.collections()) {
            if (entry.toMap().value(QStringLiteral("name")).toString() == QStringLiteral("Col"))
                colCollection = entry.toMap();
        }
        QVERIFY(!colCollection.isEmpty());
        const QVariantList pages = colCollection.value(QStringLiteral("pages")).toList();
        QCOMPARE(pathsOf(pages),
                 QStringList({QStringLiteral("Col/D1/D2/D3/D4/D5/D6/DeepEight.md"),
                              QStringLiteral("Col/Sub/Deeper/DeepPage.md"),
                              QStringLiteral("Col/Sub/NestedPage.md"),
                              QStringLiteral("Col/TopPage.md")}));

        const auto pageByPath = [&pages](const QString &path) {
            for (const QVariant &entry : pages) {
                const QVariantMap map = entry.toMap();
                if (map.value(QStringLiteral("path")).toString() == path)
                    return map;
            }
            return QVariantMap();
        };
        const QVariantMap top = pageByPath(QStringLiteral("Col/TopPage.md"));
        QCOMPARE(top.value(QStringLiteral("folder")).toString(), QString());
        QCOMPARE(top.value(QStringLiteral("depth")).toInt(), 0);
        const QVariantMap nested = pageByPath(QStringLiteral("Col/Sub/NestedPage.md"));
        QCOMPARE(nested.value(QStringLiteral("folder")).toString(), QStringLiteral("Sub"));
        QCOMPARE(nested.value(QStringLiteral("depth")).toInt(), 1);
        const QVariantMap deeper = pageByPath(QStringLiteral("Col/Sub/Deeper/DeepPage.md"));
        QCOMPARE(deeper.value(QStringLiteral("folder")).toString(), QStringLiteral("Sub/Deeper"));
        QCOMPARE(deeper.value(QStringLiteral("depth")).toInt(), 2);
        const QVariantMap deepEight = pageByPath(QStringLiteral("Col/D1/D2/D3/D4/D5/D6/DeepEight.md"));
        QCOMPARE(deepEight.value(QStringLiteral("title")).toString(), QStringLiteral("DeepEight"));
        QCOMPARE(deepEight.value(QStringLiteral("folder")).toString(),
                 QStringLiteral("D1/D2/D3/D4/D5/D6"));
        QCOMPARE(deepEight.value(QStringLiteral("depth")).toInt(), 6);
    }

    // B30 fence-aware rename: links inside fenced code blocks are code
    // samples, not links. renamePage must rewrite only outside-fence
    // segments and copy fence segments (delimiters, info strings,
    // interiors) byte-for-byte (rewriteBody, vaultmanager.cpp).
    void renamePagePreservesFencedLinks() {
        const auto restoreEnv = qScopeGuard([] { qunsetenv("NOTESMAX_VAULT_DIR"); });
        const auto writePage = [](const QDir &root, const QString &rel, const QString &content) {
            QFile file(root.filePath(rel));
            QVERIFY(file.open(QIODevice::WriteOnly | QIODevice::Truncate));
            file.write(content.toUtf8());
            file.close();
        };
        const auto freshVault = [&writePage](QTemporaryDir &dir, const QString &linkRel,
                                             const QString &linkBody) {
            QVERIFY(dir.isValid());
            qputenv("NOTESMAX_VAULT_DIR", dir.path().toUtf8());
            const QDir root(dir.path());
            QVERIFY(root.mkpath(QStringLiteral("Inbox")));
            writePage(root, QStringLiteral("Inbox/Old.md"), QStringLiteral("# Old\n"));
            writePage(root, linkRel, linkBody);
        };

        // Backtick fence: wikilink and markdown link inside preserved,
        // the same links outside rewritten.
        {
            QTemporaryDir dir;
            freshVault(dir, QStringLiteral("Inbox/Link.md"),
                       QStringLiteral("# Link\n\nOutside [[Old]] and [md](Old.md).\n\n"
                                      "```\n[[Old]] and [md](Old.md)\n```\n\nAfter [[Old]].\n"));
            VaultManager vault;
            QVERIFY(vault.renamePage(QStringLiteral("Inbox/Old.md"), QStringLiteral("New")));
            QVERIFY(QFileInfo::exists(dir.filePath(QStringLiteral("Inbox/New.md"))));
            QVERIFY(!QFileInfo::exists(dir.filePath(QStringLiteral("Inbox/Old.md"))));
            QCOMPARE(readFile(dir.filePath(QStringLiteral("Inbox/Link.md"))),
                     QByteArray("# Link\n\nOutside [[New]] and [md](New.md).\n\n"
                                "```\n[[Old]] and [md](Old.md)\n```\n\nAfter [[New]].\n"));
        }

        // Tilde fence.
        {
            QTemporaryDir dir;
            freshVault(dir, QStringLiteral("Inbox/Link.md"),
                       QStringLiteral("# Link\n\n~~~\n[[Old]]\n~~~\nOutside [[Old]].\n"));
            VaultManager vault;
            QVERIFY(vault.renamePage(QStringLiteral("Inbox/Old.md"), QStringLiteral("New")));
            QCOMPARE(readFile(dir.filePath(QStringLiteral("Inbox/Link.md"))),
                     QByteArray("# Link\n\n~~~\n[[Old]]\n~~~\nOutside [[New]].\n"));
        }

        // Unclosed fence runs to EOF.
        {
            QTemporaryDir dir;
            freshVault(dir, QStringLiteral("Inbox/Link.md"),
                       QStringLiteral("# Link\n\nOutside [[Old]].\n\n```\n[[Old]]\n[[Old]]\n"));
            VaultManager vault;
            QVERIFY(vault.renamePage(QStringLiteral("Inbox/Old.md"), QStringLiteral("New")));
            QCOMPARE(readFile(dir.filePath(QStringLiteral("Inbox/Link.md"))),
                     QByteArray("# Link\n\nOutside [[New]].\n\n```\n[[Old]]\n[[Old]]\n"));
        }

        // Indented fence opens (trimmed line); a list-marker line does
        // not -- the trimmed-line rule shared with stripFencedCodeBlocks
        // means "- ```" is prose, its [[Old]] rewrites, and the bare
        // ``` below it opens an unclosed fence to EOF.
        {
            QTemporaryDir dir;
            freshVault(dir, QStringLiteral("Inbox/Indented.md"),
                       QStringLiteral("  ```\n[[Old]]\n  ```\nOutside [[Old]].\n"));
            const QDir root(dir.path());
            writePage(root, QStringLiteral("Inbox/Listed.md"),
                      QStringLiteral("- ```\n[[Old]]\n```\n"));
            VaultManager vault;
            QVERIFY(vault.renamePage(QStringLiteral("Inbox/Old.md"), QStringLiteral("New")));
            QCOMPARE(readFile(dir.filePath(QStringLiteral("Inbox/Indented.md"))),
                     QByteArray("  ```\n[[Old]]\n  ```\nOutside [[New]].\n"));
            QCOMPARE(readFile(dir.filePath(QStringLiteral("Inbox/Listed.md"))),
                     QByteArray("- ```\n[[New]]\n```\n"));
        }

        // Longer-run opener: a shorter inner run (and the other marker)
        // does not close it; only a run at least as long does.
        {
            QTemporaryDir dir;
            freshVault(dir, QStringLiteral("Inbox/Link.md"),
                       QStringLiteral("````\n[[Old]]\n```\n[[Old]]\n~~~\n````\nOutside [[Old]].\n"));
            VaultManager vault;
            QVERIFY(vault.renamePage(QStringLiteral("Inbox/Old.md"), QStringLiteral("New")));
            QCOMPARE(readFile(dir.filePath(QStringLiteral("Inbox/Link.md"))),
                     QByteArray("````\n[[Old]]\n```\n[[Old]]\n~~~\n````\nOutside [[New]].\n"));
        }

        // Info string rides the fence segment verbatim, even when it
        // itself names the renamed page.
        {
            QTemporaryDir dir;
            freshVault(dir, QStringLiteral("Inbox/Link.md"),
                       QStringLiteral("```Old\n[[Old]]\n```\nOutside [[Old]].\n"));
            VaultManager vault;
            QVERIFY(vault.renamePage(QStringLiteral("Inbox/Old.md"), QStringLiteral("New")));
            QCOMPARE(readFile(dir.filePath(QStringLiteral("Inbox/Link.md"))),
                     QByteArray("```Old\n[[Old]]\n```\nOutside [[New]].\n"));
        }

        // Fence-only matches: the linking file is byte-identical after
        // the rename and gains no history snapshot (processFile returns
        // before snapshotForHistory when nothing rewrote).
        {
            QTemporaryDir dir;
            const QByteArray original("```\n[[Old]] and [md](Old.md)\n```\n");
            freshVault(dir, QStringLiteral("Inbox/Link.md"), QString::fromUtf8(original));
            VaultManager vault;
            const int historyBefore = vault.pageHistory(QStringLiteral("Inbox/Link.md")).size();
            QCOMPARE(historyBefore, 0);
            QVERIFY(vault.renamePage(QStringLiteral("Inbox/Old.md"), QStringLiteral("New")));
            QCOMPARE(readFile(dir.filePath(QStringLiteral("Inbox/Link.md"))), original);
            QCOMPARE(vault.pageHistory(QStringLiteral("Inbox/Link.md")).size(), historyBefore);
        }

        // CRLF body: fence detection on trimmed lines still applies and
        // every CRLF survives the rewrite byte-for-byte.
        {
            QTemporaryDir dir;
            freshVault(dir, QStringLiteral("Inbox/Link.md"),
                       QStringLiteral("# Link\r\n\r\nOutside [[Old]] and [md](Old.md).\r\n\r\n"
                                      "```\r\n[[Old]]\r\n```\r\n"));
            VaultManager vault;
            QVERIFY(vault.renamePage(QStringLiteral("Inbox/Old.md"), QStringLiteral("New")));
            QCOMPARE(readFile(dir.filePath(QStringLiteral("Inbox/Link.md"))),
                     QByteArray(QStringLiteral("# Link\r\n\r\nOutside [[New]] and [md](New.md).\r\n\r\n"
                                               "```\r\n[[Old]]\r\n```\r\n")
                                    .toUtf8()));
        }
    }

    void vaultSearchRankingMatchedInAndOperators() {
        QTemporaryDir vaultDir;
        QVERIFY(vaultDir.isValid());
        qputenv("NOTESMAX_VAULT_DIR", vaultDir.path().toUtf8());
        const auto restoreEnv = qScopeGuard([] { qunsetenv("NOTESMAX_VAULT_DIR"); });

        const QDir root(vaultDir.path());
        QVERIFY(root.mkpath(QStringLiteral("Inbox")));
        QVERIFY(root.mkpath(QStringLiteral("QuixoticNotes")));
        const auto writePage = [&root](const QString &rel, const QString &content) {
            QFile file(root.filePath(rel));
            QVERIFY(file.open(QIODevice::WriteOnly | QIODevice::Truncate));
            file.write(content.toUtf8());
            file.close();
        };
        // One page per hit field for "quixotic" (heading, tag, collection,
        // body), kept free of the term in every other field. Two extra words
        // exist only to drive negation and multi-term AND below.
        writePage(QStringLiteral("Inbox/TitlePage.md"),
                  QStringLiteral("# Quixotic Title\n\nalphamarker plain body\n"));
        writePage(QStringLiteral("Inbox/TagPage.md"),
                  QStringLiteral("# Tag Page\n\nTagged note #quixotic excludedword\n"));
        writePage(QStringLiteral("QuixoticNotes/PathPage.md"),
                  QStringLiteral("# Path Page\n\nplain body words\n"));
        writePage(QStringLiteral("Inbox/BodyPage.md"),
                  QStringLiteral("# Body Page\n\nBody mentions quixotic and alphamarker here.\n"));

        VaultManager vault;
        vault.refresh();

        const auto pathsInOrder = [](const QVariantList &list) {
            QStringList out;
            for (const QVariant &entry : list)
                out << entry.toMap().value(QStringLiteral("path")).toString();
            return out;
        };
        const auto matchedInInOrder = [](const QVariantList &list) {
            QStringList out;
            for (const QVariant &entry : list)
                out << entry.toMap().value(QStringLiteral("matchedIn")).toString();
            return out;
        };

        // Ranked title, then tag, then path, then body, unsorted.
        const QVariantList ranked = vault.searchPages(QStringLiteral("quixotic"));
        QCOMPARE(pathsInOrder(ranked),
                 QStringList({QStringLiteral("Inbox/TitlePage.md"),
                              QStringLiteral("Inbox/TagPage.md"),
                              QStringLiteral("QuixoticNotes/PathPage.md"),
                              QStringLiteral("Inbox/BodyPage.md")}));
        QCOMPARE(matchedInInOrder(ranked),
                 QStringList({QStringLiteral("title"), QStringLiteral("tag"),
                              QStringLiteral("path"), QStringLiteral("body")}));

        // tag: reaches tag matches only, even where the term is in a title or body.
        const QVariantList tagOnly = vault.searchPages(QStringLiteral("tag:quixotic"));
        QCOMPARE(pathsInOrder(tagOnly), QStringList({QStringLiteral("Inbox/TagPage.md")}));
        QCOMPARE(matchedInInOrder(tagOnly), QStringList({QStringLiteral("tag")}));

        // A negated term excludes only the page carrying it.
        const QVariantList notExcluded =
            vault.searchPages(QStringLiteral("quixotic -excludedword"));
        QCOMPARE(pathsInOrder(notExcluded),
                 QStringList({QStringLiteral("Inbox/TitlePage.md"),
                              QStringLiteral("QuixoticNotes/PathPage.md"),
                              QStringLiteral("Inbox/BodyPage.md")}));
        QCOMPARE(matchedInInOrder(notExcluded),
                 QStringList({QStringLiteral("title"), QStringLiteral("path"),
                              QStringLiteral("body")}));

        // Positive terms are ANDed: only pages matching both survive.
        const QVariantList bothTerms =
            vault.searchPages(QStringLiteral("quixotic alphamarker"));
        QCOMPARE(pathsInOrder(bothTerms),
                 QStringList({QStringLiteral("Inbox/TitlePage.md"),
                              QStringLiteral("Inbox/BodyPage.md")}));
        QCOMPARE(matchedInInOrder(bothTerms),
                 QStringList({QStringLiteral("title"), QStringLiteral("body")}));
    }

    void backendTabsHistoryAndModifiedGuard() {
        QTemporaryDir dir;
        QVERIFY(dir.isValid());
        const QString aPath = dir.filePath(QStringLiteral("A.md"));
        const QString bPath = dir.filePath(QStringLiteral("B.md"));
        const auto writeFile = [](const QString &path, const QString &content) {
            QFile file(path);
            QVERIFY(file.open(QIODevice::WriteOnly | QIODevice::Truncate));
            file.write(content.toUtf8());
            file.close();
        };
        writeFile(aPath, QStringLiteral("alpha body\n"));
        writeFile(bPath, QStringLiteral("beta body\n"));
        const QUrl urlA = QUrl::fromLocalFile(aPath);
        const QUrl urlB = QUrl::fromLocalFile(bPath);

        Backend backend;
        QQuickTextDocument *quickDocument = attachTextEdit(&backend);
        QVERIFY(quickDocument);
        QTextDocument *document = quickDocument->textDocument();

        backend.open(urlA);
        QCOMPARE(backend.openTabs().size(), 1);
        QCOMPARE(backend.documentText(), QStringLiteral("alpha body\n"));

        backend.openInTab(urlB);
        QCOMPARE(backend.openTabs().size(), 2);
        QCOMPARE(backend.activeTabIndex(), 1);
        QCOMPARE(backend.documentText(), QStringLiteral("beta body\n"));

        backend.activateTab(0);
        QCOMPARE(backend.documentText(), QStringLiteral("alpha body\n"));
        QVERIFY(backend.canGoBack());
        backend.goBack();
        QCOMPARE(backend.documentText(), QStringLiteral("beta body\n"));
        QVERIFY(backend.canGoForward());
        backend.goForward();
        QCOMPARE(backend.documentText(), QStringLiteral("alpha body\n"));

        backend.closeTab(backend.activeTabIndex());
        QCOMPARE(backend.openTabs().size(), 1);
        QCOMPARE(backend.documentText(), QStringLiteral("beta body\n"));

        // Modified auto-saveable documents are flushed to disk on tab switch,
        // never silently lost.
        document->setPlainText(QStringLiteral("unsaved edits"));
        QVERIFY(backend.editorTextChanged());
        QVERIFY(backend.modified());
        backend.openInTab(urlA);
        QCOMPARE(backend.documentText(), QStringLiteral("alpha body\n"));
        QFile betaFile(bPath);
        QVERIFY(betaFile.open(QIODevice::ReadOnly));
        QCOMPARE(QString::fromUtf8(betaFile.readAll()), QStringLiteral("unsaved edits"));

        // Modified untitled documents refuse tab switches instead of losing
        // edits; discard-recovery arming then allows the switch exactly once.
        Backend untitled;
        QQuickTextDocument *untitledDoc = attachTextEdit(&untitled);
        QVERIFY(untitledDoc);
        untitledDoc->textDocument()->setPlainText(QStringLiteral("draft only"));
        QVERIFY(untitled.editorTextChanged());
        QVERIFY(untitled.modified());
        untitled.openInTab(urlA);
        QCOMPARE(untitled.documentText(), QStringLiteral("draft only"));
        QVERIFY(untitled.status().contains(QStringLiteral("Save or discard")));

        untitled.discardRecovery();
        untitled.openInTab(urlA);
        QCOMPARE(untitled.documentText(), QStringLiteral("alpha body\n"));
    }

    void aiReasoningModeFilterAndSanitizeEdges() {
        AiCompleter ai;
        ai.setReasoningMode(QStringLiteral("high"));
        QCOMPARE(ai.activeReasoningEffort(), QStringLiteral("high"));
        ai.setReasoningMode(QStringLiteral("none"));
        QCOMPARE(ai.activeReasoningEffort(), QStringLiteral());
        ai.setReasoningMode(QStringLiteral("bogus"));
        QCOMPARE(ai.reasoningMode(), QStringLiteral("auto"));
        ai.setReasoningMode(QStringLiteral("minimal"));
        AiCompleter reloaded;
        QCOMPARE(reloaded.reasoningMode(), QStringLiteral("minimal"));
        QCOMPARE(reloaded.activeReasoningEffort(), QStringLiteral("minimal"));
        ai.setReasoningMode(QStringLiteral("auto"));

        // Leading newlines are stripped and sanitizing continues.
        QCOMPARE(AiCompleter::sanitizeSuggestion(QStringLiteral("\n\nhello world"),
                                                  QStringLiteral("Say "), QString()),
                 QStringLiteral("hello world"));
        // Unclosed <think>: everything from the open tag is dropped, same
        // as the streaming preview holds back (no tail resurrection).
        QCOMPARE(AiCompleter::sanitizeSuggestion(
                     QStringLiteral("<think>working\n\nactual answer"),
                     QStringLiteral("Say "), QString()),
                 QStringLiteral());
        QCOMPARE(AiCompleter::sanitizeSuggestion(
                     QStringLiteral("<think>only thinking no answer"),
                     QStringLiteral("Say "), QString()),
                 QStringLiteral());

        // Non-chat models are filtered out of pick lists.
        QString parseErr;
        const QStringList parsed = AiCompleter::parseModelsResponse(
            R"({"data":[{"id":"gpt-4o-mini"},{"id":"text-embedding-3-small"},{"id":"whisper-1"},{"id":"dall-e-3"},{"id":"claude-3.5-haiku"}]})",
            &parseErr);
        QCOMPARE(parseErr, QString());
        QCOMPARE(parsed, QStringList({QStringLiteral("claude-3.5-haiku"), QStringLiteral("gpt-4o-mini")}));
    }

    void aiLatencyLatchRetryAndNegativeCache() {
        QTcpServer server;
        QVERIFY(server.listen(QHostAddress::LocalHost, 0));

        int completionRequests = 0;
        QStringList seenBodies;
        bool delayFirst = true;
        const auto respond = [](QTcpSocket *sock, const QString &content) {
            const QJsonObject respObj{
                {QStringLiteral("choices"), QJsonArray{QJsonObject{
                    {QStringLiteral("message"), QJsonObject{
                        {QStringLiteral("role"), QStringLiteral("assistant")},
                        {QStringLiteral("content"), content}}}}}}};
            const QByteArray payload = QJsonDocument(respObj).toJson(QJsonDocument::Compact);
            const QByteArray response =
                "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nConnection: close\r\n"
                "Content-Length: " + QByteArray::number(payload.size()) + "\r\n\r\n" + payload;
            sock->write(response);
            sock->flush();
            sock->disconnectFromHost();
        };
        QObject::connect(&server, &QTcpServer::newConnection, &server, [&]() {
            QTcpSocket *sock = server.nextPendingConnection();
            auto *buf = new QByteArray();
            QObject::connect(sock, &QTcpSocket::readyRead, sock,
                             [sock, buf, &completionRequests, &seenBodies, &delayFirst, &respond]() {
                buf->append(sock->readAll());
                const int headerEnd = buf->indexOf("\r\n\r\n");
                if (headerEnd < 0)
                    return;
                const QString headers = QString::fromUtf8(buf->left(headerEnd));
                if (headers.startsWith(QStringLiteral("GET "))) {
                    const QByteArray payload = R"({"data":[{"id":"fast-writer-model"}]})";
                    const QByteArray response =
                        "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nConnection: close\r\n"
                        "Content-Length: " + QByteArray::number(payload.size()) + "\r\n\r\n" + payload;
                    sock->write(response);
                    sock->flush();
                    sock->disconnectFromHost();
                    delete buf;
                    return;
                }
                int contentLength = 0;
                for (const QString &line : headers.split(QStringLiteral("\r\n"))) {
                    if (line.startsWith(QStringLiteral("Content-Length:"), Qt::CaseInsensitive))
                        contentLength = line.mid(15).trimmed().toInt();
                }
                const QByteArray body = buf->mid(headerEnd + 4);
                if (body.size() < contentLength)
                    return;
                ++completionRequests;
                seenBodies << QString::fromUtf8(body);
                if (delayFirst) {
                    delayFirst = false;
                    // Slow, empty first reply: trips the latency latch and the
                    // cleaned-empty retry (with reasoning_effort omitted).
                    QTimer::singleShot(1600, sock, [sock, &respond]() { respond(sock, QString()); });
                } else {
                    respond(sock, QStringLiteral(" eventually fast"));
                }
                delete buf;
            });
        });

        const QString baseUrl = QStringLiteral("http://127.0.0.1:%1/v1").arg(server.serverPort());
        Backend backend;
        AiCompleter *ai = backend.ai();
        ai->setDebounceMs(15);
        ai->setReasoningMode(QStringLiteral("low"));
        ai->configure(true, baseUrl, QStringLiteral("sk-test"), QStringLiteral("fast-writer-model"));

        const QString text = QStringLiteral("I need to think");
        ai->onDocumentEdited(text, text.size(), false, true);
        QTRY_COMPARE(ai->suggestion(), QStringLiteral(" eventually fast"));
        QCOMPARE(completionRequests, 2);
        QVERIFY2(seenBodies.at(0).contains(QStringLiteral("\"reasoning_effort\":\"low\"")),
                 qPrintable(seenBodies.join(QStringLiteral(" | "))));
        QVERIFY(!seenBodies.at(1).contains(QStringLiteral("reasoning_effort")));
        QVERIFY(!seenBodies.at(0).contains(QStringLiteral("temperature")));
        QVERIFY(!seenBodies.at(0).contains(QStringLiteral("max_tokens")));
        // The fast retry leg (effort dropped) clears the latch its slow first
        // attempt just set.
        QVERIFY(!ai->autoLatencyLimited());

        // Dismissing negative-caches this exact spot: no auto re-fire.
        ai->dismiss();
        ai->onDocumentEdited(text, text.size(), false, true);
        QTest::qWait(300);
        QCOMPARE(completionRequests, 2);

        // Manual trigger bypasses both caches and clears the latch when fast.
        ai->triggerNow(text, text.size(), false);
        QTRY_COMPARE(ai->suggestion(), QStringLiteral(" eventually fast"));
        QCOMPARE(completionRequests, 3);
        QVERIFY(!ai->autoLatencyLimited());

        ai->setReasoningMode(QStringLiteral("auto"));
        ai->configure(false, QStringLiteral("https://api.openai.com/v1"), QString(), QString());
    }

    void aiHttp400OmitsReasoningEffortAndRetries() {
        QTcpServer server;
        QVERIFY(server.listen(QHostAddress::LocalHost, 0));

        int completionRequests = 0;
        QStringList seenBodies;
        const auto respond = [](QTcpSocket *sock, int status, const char *statusText,
                                const QByteArray &payload) {
            QByteArray response;
            response.append("HTTP/1.1 ");
            response.append(QByteArray::number(status));
            response.append(' ');
            response.append(statusText);
            response.append("\r\nContent-Type: application/json\r\nConnection: close\r\n"
                            "Content-Length: ");
            response.append(QByteArray::number(payload.size()));
            response.append("\r\n\r\n");
            response.append(payload);
            sock->write(response);
            sock->flush();
            sock->disconnectFromHost();
        };
        QObject::connect(&server, &QTcpServer::newConnection, &server, [&]() {
            QTcpSocket *sock = server.nextPendingConnection();
            auto *buf = new QByteArray();
            QObject::connect(sock, &QTcpSocket::readyRead, sock,
                             [sock, buf, &completionRequests, &seenBodies, &respond]() {
                buf->append(sock->readAll());
                const int headerEnd = buf->indexOf("\r\n\r\n");
                if (headerEnd < 0)
                    return;
                const QString headers = QString::fromUtf8(buf->left(headerEnd));
                if (headers.startsWith(QStringLiteral("GET "))) {
                    respond(sock, 200, "OK", R"({"data":[{"id":"fast-writer-model"}]})");
                    delete buf;
                    return;
                }
                int contentLength = 0;
                for (const QString &line : headers.split(QStringLiteral("\r\n"))) {
                    if (line.startsWith(QStringLiteral("Content-Length:"), Qt::CaseInsensitive))
                        contentLength = line.mid(15).trimmed().toInt();
                }
                const QByteArray body = buf->mid(headerEnd + 4);
                if (body.size() < contentLength)
                    return;
                ++completionRequests;
                seenBodies << QString::fromUtf8(body);
                if (completionRequests == 1) {
                    // The provider rejects the explicit effort by name.
                    respond(sock, 400, "Bad Request",
                            R"({"error":{"message":"reasoning_effort is not supported","param":"reasoning_effort"}})");
                } else {
                    const QJsonObject respObj{
                        {QStringLiteral("choices"), QJsonArray{QJsonObject{
                            {QStringLiteral("message"), QJsonObject{
                                {QStringLiteral("role"), QStringLiteral("assistant")},
                                {QStringLiteral("content"), QStringLiteral(" eventually fast")}}}}}}};
                    respond(sock, 200, "OK", QJsonDocument(respObj).toJson(QJsonDocument::Compact));
                }
                delete buf;
            });
        });

        const QString baseUrl = QStringLiteral("http://127.0.0.1:%1/v1").arg(server.serverPort());
        Backend backend;
        AiCompleter *ai = backend.ai();
        ai->setDebounceMs(15);
        ai->setReasoningMode(QStringLiteral("low"));
        ai->configure(true, baseUrl, QStringLiteral("sk-test"), QStringLiteral("fast-writer-model"));

        const QString text = QStringLiteral("I need to think");
        ai->onDocumentEdited(text, text.size(), false, true);
        QTRY_COMPARE(ai->suggestion(), QStringLiteral(" eventually fast"));
        QCOMPARE(completionRequests, 2);
        QCOMPARE(seenBodies.size(), 2);
        QVERIFY(seenBodies.at(0).contains(QStringLiteral("\"reasoning_effort\":\"low\"")));
        QVERIFY(!seenBodies.at(1).contains(QStringLiteral("reasoning_effort")));
        QVERIFY(!seenBodies.at(0).contains(QStringLiteral("temperature")));
        QVERIFY(!seenBodies.at(0).contains(QStringLiteral("max_tokens")));
        QCOMPARE(ai->lastError(), QString());

        // The retried spot is not negative-cached: editing the same spot again fires.
        ai->onDocumentEdited(text, text.size(), false, true);
        QTRY_COMPARE(completionRequests, 3);
        QTRY_COMPARE(ai->suggestion(), QStringLiteral(" eventually fast"));

        ai->setReasoningMode(QStringLiteral("auto"));
        ai->configure(false, QStringLiteral("https://api.openai.com/v1"), QString(), QString());
    }

    void aiDismissWithoutSuggestionDoesNotPoison() {
        QTcpServer server;
        QVERIFY(server.listen(QHostAddress::LocalHost, 0));

        int completionRequests = 0;
        const auto respond = [](QTcpSocket *sock, const QString &content) {
            const QJsonObject respObj{
                {QStringLiteral("choices"), QJsonArray{QJsonObject{
                    {QStringLiteral("message"), QJsonObject{
                        {QStringLiteral("role"), QStringLiteral("assistant")},
                        {QStringLiteral("content"), content}}}}}}};
            const QByteArray payload = QJsonDocument(respObj).toJson(QJsonDocument::Compact);
            const QByteArray response =
                "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nConnection: close\r\n"
                "Content-Length: " + QByteArray::number(payload.size()) + "\r\n\r\n" + payload;
            sock->write(response);
            sock->flush();
            sock->disconnectFromHost();
        };
        QObject::connect(&server, &QTcpServer::newConnection, &server, [&]() {
            QTcpSocket *sock = server.nextPendingConnection();
            auto *buf = new QByteArray();
            QObject::connect(sock, &QTcpSocket::readyRead, sock,
                             [sock, buf, &completionRequests, &respond]() {
                buf->append(sock->readAll());
                const int headerEnd = buf->indexOf("\r\n\r\n");
                if (headerEnd < 0)
                    return;
                const QString headers = QString::fromUtf8(buf->left(headerEnd));
                if (headers.startsWith(QStringLiteral("GET "))) {
                    const QByteArray payload = R"({"data":[{"id":"fast-writer-model"}]})";
                    const QByteArray response =
                        "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nConnection: close\r\n"
                        "Content-Length: " + QByteArray::number(payload.size()) + "\r\n\r\n" + payload;
                    sock->write(response);
                    sock->flush();
                    sock->disconnectFromHost();
                    delete buf;
                    return;
                }
                int contentLength = 0;
                for (const QString &line : headers.split(QStringLiteral("\r\n"))) {
                    if (line.startsWith(QStringLiteral("Content-Length:"), Qt::CaseInsensitive))
                        contentLength = line.mid(15).trimmed().toInt();
                }
                const QByteArray body = buf->mid(headerEnd + 4);
                if (body.size() < contentLength)
                    return;
                ++completionRequests;
                respond(sock, QStringLiteral(" eventually fast"));
                delete buf;
            });
        });

        const QString baseUrl = QStringLiteral("http://127.0.0.1:%1/v1").arg(server.serverPort());
        Backend backend;
        AiCompleter *ai = backend.ai();
        ai->setDebounceMs(15);
        ai->configure(true, baseUrl, QStringLiteral("sk-test"), QStringLiteral("fast-writer-model"));

        // Nothing pending and no ghost showing: dismissing must cache nothing.
        QVERIFY(!ai->hasSuggestion());
        ai->dismiss();
        QVERIFY(!ai->hasSuggestion());

        const QString text = QStringLiteral("I need to think");
        ai->onDocumentEdited(text, text.size(), false, true);
        QTRY_COMPARE(ai->suggestion(), QStringLiteral(" eventually fast"));
        QCOMPARE(completionRequests, 1);

        ai->configure(false, QStringLiteral("https://api.openai.com/v1"), QString(), QString());
    }

    void aiStreamingGhostPreviewHoldsBackThink() {
        QTcpServer server;
        QVERIFY(server.listen(QHostAddress::LocalHost, 0));

        QString seenBody;
        bool firstChunkSent = false;
        QObject::connect(&server, &QTcpServer::newConnection, &server, [&]() {
            QTcpSocket *sock = server.nextPendingConnection();
            auto *buf = new QByteArray();
            QObject::connect(sock, &QTcpSocket::readyRead, sock, [sock, buf, &seenBody, &firstChunkSent]() {
                buf->append(sock->readAll());
                const int headerEnd = buf->indexOf("\r\n\r\n");
                if (headerEnd < 0)
                    return;
                const QString headers = QString::fromUtf8(buf->left(headerEnd));
                int contentLength = 0;
                for (const QString &line : headers.split(QStringLiteral("\r\n"))) {
                    if (line.startsWith(QStringLiteral("Content-Length:"), Qt::CaseInsensitive))
                        contentLength = line.mid(15).trimmed().toInt();
                }
                const QByteArray body = buf->mid(headerEnd + 4);
                if (body.size() < contentLength)
                    return;
                seenBody = QString::fromUtf8(body);
                sock->write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n");
                sock->write(R"(data: {"choices":[{"delta":{"content":"<thi"}}]})" "\n\n");
                sock->flush();
                firstChunkSent = true;
                QTimer::singleShot(400, sock, [sock]() {
                    sock->write(R"(data: {"choices":[{"delta":{"content":"nk>secret reasoning</think>real answer"}}]})" "\n\n");
                    sock->flush();
                });
                QTimer::singleShot(700, sock, [sock]() {
                    sock->write("data: [DONE]\n\n");
                    sock->flush();
                    sock->disconnectFromHost();
                });
                delete buf;
            });
        });

        Backend backend;
        AiCompleter *ai = backend.ai();
        ai->setDebounceMs(15);
        ai->configure(true, QStringLiteral("http://127.0.0.1:%1/v1").arg(server.serverPort()),
                      QStringLiteral("sk-test"), QStringLiteral("fast-writer-model"));

        ai->onDocumentEdited(QStringLiteral("Say "), 4, false, true);
        QTRY_VERIFY(firstChunkSent);
        // Mid-think (unclosed <think> split across chunks): nothing previews.
        QTest::qWait(200);
        QCOMPARE(ai->suggestion(), QString());
        // After the think closes, the answer streams in as the ghost.
        QTRY_COMPARE(ai->suggestion(), QStringLiteral("real answer"));
        QVERIFY(seenBody.contains(QStringLiteral("\"stream\":true")));
        QVERIFY(!seenBody.contains(QStringLiteral("temperature")));
        QVERIFY(!seenBody.contains(QStringLiteral("max_tokens")));

        ai->configure(false, QStringLiteral("https://api.openai.com/v1"), QString(), QString());
    }

    void aiProvisionalAcceptGating() {
        QTcpServer server;
        QVERIFY(server.listen(QHostAddress::LocalHost, 0));

        int completionRequests = 0;
        bool firstChunkSent = false;
        QObject::connect(&server, &QTcpServer::newConnection, &server, [&]() {
            QTcpSocket *sock = server.nextPendingConnection();
            auto *buf = new QByteArray();
            QObject::connect(sock, &QTcpSocket::readyRead, sock,
                             [sock, buf, &completionRequests, &firstChunkSent]() {
                buf->append(sock->readAll());
                const int headerEnd = buf->indexOf("\r\n\r\n");
                if (headerEnd < 0)
                    return;
                const QString headers = QString::fromUtf8(buf->left(headerEnd));
                if (headers.startsWith(QStringLiteral("GET "))) {
                    const QByteArray payload = R"({"data":[]})";
                    const QByteArray response =
                        "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nConnection: close\r\n"
                        "Content-Length: " + QByteArray::number(payload.size()) + "\r\n\r\n" + payload;
                    sock->write(response);
                    sock->flush();
                    sock->disconnectFromHost();
                    delete buf;
                    return;
                }
                int contentLength = 0;
                for (const QString &line : headers.split(QStringLiteral("\r\n"))) {
                    if (line.startsWith(QStringLiteral("Content-Length:"), Qt::CaseInsensitive))
                        contentLength = line.mid(15).trimmed().toInt();
                }
                if (buf->mid(headerEnd + 4).size() < contentLength)
                    return;
                const int requestNumber = ++completionRequests;
                sock->write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n");
                if (requestNumber == 1) {
                    sock->write(R"(data: {"choices":[{"delta":{"content":"ghos"}}]})" "\n\n");
                    sock->flush();
                    firstChunkSent = true;
                    QTimer::singleShot(800, sock, [sock]() {
                        sock->write(R"(data: {"choices":[{"delta":{"content":"t continued stream"}}]})" "\n\n");
                        sock->flush();
                    });
                    QTimer::singleShot(1600, sock, [sock]() {
                        sock->write("data: [DONE]\n\n");
                        sock->flush();
                        sock->disconnectFromHost();
                    });
                } else {
                    sock->write(R"(data: {"choices":[{"delta":{"content":"settled full text"}}]})" "\n\n");
                    sock->flush();
                    QTimer::singleShot(400, sock, [sock]() {
                        sock->write("data: [DONE]\n\n");
                        sock->flush();
                        sock->disconnectFromHost();
                    });
                }
                delete buf;
            });
        });

        Backend backend;
        AiCompleter *ai = backend.ai();
        ai->setDebounceMs(15);
        ai->configure(true, QStringLiteral("http://127.0.0.1:%1/v1").arg(server.serverPort()),
                      QStringLiteral("sk-test"), QStringLiteral("fast-writer-model"));

        ai->onDocumentEdited(QStringLiteral("Say "), 4, false, true);
        QTRY_VERIFY(firstChunkSent);
        QTRY_COMPARE(ai->suggestion(), QStringLiteral("ghos"));
        QVERIFY(ai->provisional());
        QVERIFY(ai->loading());

        // No word boundary in the preview yet: both accept paths refuse
        // the partial token and leave the ghost intact.
        QCOMPARE(ai->takeFullSuggestion(), QString());
        QCOMPARE(ai->suggestion(), QStringLiteral("ghos"));
        QCOMPARE(ai->takeNextWord(), QString());
        QCOMPARE(ai->suggestion(), QStringLiteral("ghos"));
        QVERIFY(ai->provisional());

        // With a boundary in the preview the first word is stable enough
        // to accept mid-stream; the full accept still is not.
        QTRY_COMPARE(ai->suggestion(), QStringLiteral("ghost continued stream"));
        QVERIFY(ai->provisional());
        QCOMPARE(ai->takeFullSuggestion(), QString());
        QCOMPARE(ai->suggestion(), QStringLiteral("ghost continued stream"));
        QCOMPARE(ai->takeNextWord(), QStringLiteral("ghost"));
        QCOMPARE(ai->suggestion(), QStringLiteral(" continued stream"));
        QVERIFY(!ai->provisional());

        // Accepting the word stops that request, so the settled-full
        // accept uses a second completion that runs to [DONE].
        ai->finishAccept(QStringLiteral("Say ghost"), 9, false, true);
        ai->onDocumentEdited(QStringLiteral("Say ghost, please "), 18, false, true);
        QTRY_COMPARE(ai->suggestion(), QStringLiteral("settled full text"));
        QTRY_VERIFY(!ai->provisional());
        QCOMPARE(ai->takeFullSuggestion(), QStringLiteral("settled full text"));
        QVERIFY(!ai->hasSuggestion());

        ai->configure(false, QStringLiteral("https://api.openai.com/v1"), QString(), QString());
    }

    void aiStreamingTypeAheadSettlesProvisional() {
        QTcpServer server;
        QVERIFY(server.listen(QHostAddress::LocalHost, 0));

        int completionRequests = 0;
        QObject::connect(&server, &QTcpServer::newConnection, &server, [&]() {
            QTcpSocket *sock = server.nextPendingConnection();
            auto *buf = new QByteArray();
            QObject::connect(sock, &QTcpSocket::readyRead, sock, [sock, buf, &completionRequests]() {
                buf->append(sock->readAll());
                const int headerEnd = buf->indexOf("\r\n\r\n");
                if (headerEnd < 0)
                    return;
                const QString headers = QString::fromUtf8(buf->left(headerEnd));
                if (headers.startsWith(QStringLiteral("GET "))) {
                    const QByteArray payload = R"({"data":[]})";
                    const QByteArray response =
                        "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nConnection: close\r\n"
                        "Content-Length: " + QByteArray::number(payload.size()) + "\r\n\r\n" + payload;
                    sock->write(response);
                    sock->flush();
                    sock->disconnectFromHost();
                    delete buf;
                    return;
                }
                int contentLength = 0;
                for (const QString &line : headers.split(QStringLiteral("\r\n"))) {
                    if (line.startsWith(QStringLiteral("Content-Length:"), Qt::CaseInsensitive))
                        contentLength = line.mid(15).trimmed().toInt();
                }
                if (buf->mid(headerEnd + 4).size() < contentLength)
                    return;
                const int requestNumber = ++completionRequests;
                sock->write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n");
                // Request 2 runs after request 1's text was accepted into the
                // document prefix; repeating that payload would be stripped
                // as a prefix echo by sanitizeSuggestion, so it differs.
                sock->write(requestNumber == 1
                                ? R"(data: {"choices":[{"delta":{"content":"real answer continues"}}]})" "\n\n"
                                : R"(data: {"choices":[{"delta":{"content":"again more text"}}]})" "\n\n");
                sock->flush();
                // No [DONE]: the stream stays live until the client aborts it.
                delete buf;
            });
        });

        Backend backend;
        AiCompleter *ai = backend.ai();
        ai->setDebounceMs(15);
        ai->configure(true, QStringLiteral("http://127.0.0.1:%1/v1").arg(server.serverPort()),
                      QStringLiteral("sk-test"), QStringLiteral("fast-writer-model"));

        ai->onDocumentEdited(QStringLiteral("Say "), 4, false, true);
        QTRY_COMPARE(ai->suggestion(), QStringLiteral("real answer continues"));
        QVERIFY(ai->isProvisional());
        QVERIFY(ai->loading());
        QCOMPARE(completionRequests, 1);

        // Negative control: a live preview still refuses the full accept.
        QCOMPARE(ai->takeFullSuggestion(), QString());
        QCOMPARE(ai->suggestion(), QStringLiteral("real answer continues"));
        QVERIFY(ai->isProvisional());

        // Typing ahead into the ghost stops the stream and settles the
        // remainder, with no new request.
        ai->onDocumentEdited(QStringLiteral("Say real"), 8, false, true);
        QCOMPARE(ai->suggestion(), QStringLiteral(" answer continues"));
        QVERIFY(!ai->isProvisional());
        QVERIFY(!ai->loading());
        QCOMPARE(completionRequests, 1);
        QCOMPARE(ai->takeFullSuggestion(), QStringLiteral(" answer continues"));
        QVERIFY(!ai->hasSuggestion());

        // Twin leg: the QML full-accept path re-triggers at the new caret,
        // and a mid-stream word accept settles its remainder the same way.
        ai->finishAccept(QStringLiteral("Say real answer continues"), 25, false, true);
        QTRY_COMPARE(ai->suggestion(), QStringLiteral("again more text"));
        QVERIFY(ai->isProvisional());
        QCOMPARE(completionRequests, 2);
        QCOMPARE(ai->takeNextWord(), QStringLiteral("again"));
        QCOMPARE(ai->suggestion(), QStringLiteral(" more text"));
        QVERIFY(!ai->isProvisional());
        ai->finishAccept(QStringLiteral("Say real answer continuesagain"), 30, false, true);
        QCOMPARE(ai->takeFullSuggestion(), QStringLiteral(" more text"));
        QVERIFY(!ai->hasSuggestion());

        ai->configure(false, QStringLiteral("https://api.openai.com/v1"), QString(), QString());
    }

    void aiTriggersInsideOpenWikilink() {
        QTcpServer server;
        QVERIFY(server.listen(QHostAddress::LocalHost, 0));
        QObject::connect(&server, &QTcpServer::newConnection, &server, [&]() {
            QTcpSocket *sock = server.nextPendingConnection();
            auto *buf = new QByteArray();
            QObject::connect(sock, &QTcpSocket::readyRead, sock, [sock, buf]() {
                buf->append(sock->readAll());
                const int headerEnd = buf->indexOf("\r\n\r\n");
                if (headerEnd < 0)
                    return;
                const QString headers = QString::fromUtf8(buf->left(headerEnd));
                int contentLength = 0;
                for (const QString &line : headers.split(QStringLiteral("\r\n"))) {
                    if (line.startsWith(QStringLiteral("Content-Length:"), Qt::CaseInsensitive))
                        contentLength = line.mid(15).trimmed().toInt();
                }
                if (buf->mid(headerEnd + 4).size() < contentLength)
                    return;
                const QByteArray payload =
                    R"({"choices":[{"message":{"role":"assistant","content":"xample"}}]})";
                const QByteArray response =
                    "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nConnection: close\r\n"
                    "Content-Length: " + QByteArray::number(payload.size()) + "\r\n\r\n" + payload;
                sock->write(response);
                sock->flush();
                sock->disconnectFromHost();
                delete buf;
            });
        });

        Backend backend;
        AiCompleter *ai = backend.ai();
        ai->setDebounceMs(15);
        ai->configure(true, QStringLiteral("http://127.0.0.1:%1/v1").arg(server.serverPort()),
                      QStringLiteral("sk-test"), QStringLiteral("fast-writer-model"));

        // Cursor sits mid-word inside [[Al|e]] — normally blocked, allowed by
        // the open-wikilink exception.
        ai->onDocumentEdited(QStringLiteral("see [[Ale]]"), 8, false, true);
        QTRY_COMPARE(ai->suggestion(), QStringLiteral("xample"));

        ai->configure(false, QStringLiteral("https://api.openai.com/v1"), QString(), QString());
    }

    void aiTransformSelectionReturnsRewrittenText() {
        QTcpServer server;
        QVERIFY(server.listen(QHostAddress::LocalHost, 0));

        QStringList seenBodies;
        QObject::connect(&server, &QTcpServer::newConnection, &server, [&]() {
            QTcpSocket *sock = server.nextPendingConnection();
            auto *buf = new QByteArray();
            QObject::connect(sock, &QTcpSocket::readyRead, sock, [sock, buf, &seenBodies]() {
                buf->append(sock->readAll());
                const int headerEnd = buf->indexOf("\r\n\r\n");
                if (headerEnd < 0)
                    return;
                const QString headers = QString::fromUtf8(buf->left(headerEnd));
                if (headers.startsWith(QStringLiteral("GET "))) {
                    const QByteArray payload = R"({"data":[{"id":"fast-writer-model"}]})";
                    const QByteArray response =
                        "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nConnection: close\r\n"
                        "Content-Length: " + QByteArray::number(payload.size()) + "\r\n\r\n" + payload;
                    sock->write(response);
                    sock->flush();
                    sock->disconnectFromHost();
                    delete buf;
                    return;
                }
                int contentLength = 0;
                for (const QString &line : headers.split(QStringLiteral("\r\n"))) {
                    if (line.startsWith(QStringLiteral("Content-Length:"), Qt::CaseInsensitive))
                        contentLength = line.mid(15).trimmed().toInt();
                }
                const QByteArray body = buf->mid(headerEnd + 4);
                if (body.size() < contentLength)
                    return;
                seenBodies << QString::fromUtf8(body);
                const QByteArray payload =
                    R"({"choices":[{"message":{"role":"assistant","content":"made it clearer and shorter"}}]})";
                const QByteArray response =
                    "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nConnection: close\r\n"
                    "Content-Length: " + QByteArray::number(payload.size()) + "\r\n\r\n" + payload;
                sock->write(response);
                sock->flush();
                sock->disconnectFromHost();
                delete buf;
            });
        });

        Backend backend;
        AiCompleter *ai = backend.ai();
        ai->configure(true, QStringLiteral("http://127.0.0.1:%1/v1").arg(server.serverPort()),
                      QStringLiteral("sk-test"), QStringLiteral("fast-writer-model"));
        QSignalSpy finishedSpy(ai, &AiCompleter::transformFinished);

        ai->transformSelection(QStringLiteral("the text that needs fixing"), QStringLiteral("shorten"));

        QTRY_COMPARE(ai->transformBusy(), false);
        QCOMPARE(ai->transformResult(), QStringLiteral("made it clearer and shorter"));
        QCOMPARE(finishedSpy.count(), 1);
        QVERIFY(finishedSpy.first().at(0).toBool());
        QCOMPARE(seenBodies.size(), 1);
        QVERIFY(seenBodies.at(0).contains(QStringLiteral("Shorten"), Qt::CaseInsensitive));
        QVERIFY(seenBodies.at(0).contains(QStringLiteral("the text that needs fixing")));
        QVERIFY(!seenBodies.at(0).contains(QStringLiteral("temperature")));
        QVERIFY(!seenBodies.at(0).contains(QStringLiteral("max_tokens")));

        ai->configure(false, QStringLiteral("https://api.openai.com/v1"), QString(), QString());
    }

    void wikiCompletionPopupInsertsTitle() {
        // An empty temp vault has no seeded Welcome page for first-run
        // auto-open to file the blank editor under: the document stays
        // genuinely untitled, as this test assumes. The WikiTestPage
        // below is created in this vault by createPage itself.
        QTemporaryDir vaultDir;
        QVERIFY(vaultDir.isValid());
        qputenv("NOTESMAX_VAULT_DIR", vaultDir.path().toUtf8());
        const auto restoreVaultEnv = qScopeGuard([] { qunsetenv("NOTESMAX_VAULT_DIR"); });

        Backend backend;
        const QUrl pageUrl = backend.vault()->createPage(QStringLiteral("Inbox"),
                                                         QStringLiteral("WikiTestPage"));
        const QString pagePath = pageUrl.toLocalFile();
        QVERIFY(!pagePath.isEmpty());
        backend.vault()->refresh();
        const auto cleanupPage = qScopeGuard([&pagePath]() { QFile::remove(pagePath); });

        const QString mainQmlPath = QFINDTESTDATA("../src/Main.qml");
        QVERIFY(!mainQmlPath.isEmpty());
        QQmlEngine engine;
        engine.rootContext()->setContextProperty(QStringLiteral("backend"), &backend);
        QQmlComponent component(&engine, QUrl::fromLocalFile(mainQmlPath));
        QVERIFY2(component.isReady(), qPrintable(component.errorString()));
        QScopedPointer<QObject> rootObj(component.create());
        QVERIFY2(rootObj, qPrintable(component.errorString()));
        auto *window = qobject_cast<QQuickWindow *>(rootObj.data());
        QVERIFY(window);
        window->show();
        QVERIFY(QTest::qWaitForWindowExposed(window));

        auto *editor = window->findChild<QQuickItem *>(QStringLiteral("sourceEditor"));
        QVERIFY(editor);
        QVERIFY(QMetaObject::invokeMethod(editor, "forceActiveFocus"));
        QTRY_VERIFY(editor->hasActiveFocus());

        for (const char ch : QByteArray("see [[WikiTestPage"))
            QTest::keyClick(window, ch);

        auto *popup = window->findChild<QQuickItem *>(QStringLiteral("wikiPopup"));
        QVERIFY(popup);
        QTRY_VERIFY(popup->property("visible").toBool());

        QTest::keyClick(window, Qt::Key_Return);
        QCOMPARE(backend.documentText(), QStringLiteral("see [[WikiTestPage]]"));
    }

    void quickSwitchPaletteOpensAndAccepts() {
        Backend backend;
        const QUrl targetUrl = backend.vault()->createPage(QStringLiteral("Inbox"),
                                                           QStringLiteral("PaletteTargetPage"));
        const QUrl decoyUrl = backend.vault()->createPage(QStringLiteral("Inbox"),
                                                          QStringLiteral("PaletteDecoyPage"));
        const QString targetPath = targetUrl.toLocalFile();
        const QString decoyPath = decoyUrl.toLocalFile();
        QVERIFY(!targetPath.isEmpty() && !decoyPath.isEmpty());
        backend.vault()->refresh();
        const auto cleanupPages = qScopeGuard([&targetPath, &decoyPath]() {
            QFile::remove(targetPath);
            QFile::remove(decoyPath);
        });

        const QString mainQmlPath = QFINDTESTDATA("../src/Main.qml");
        QVERIFY(!mainQmlPath.isEmpty());
        QQmlEngine engine;
        engine.rootContext()->setContextProperty(QStringLiteral("backend"), &backend);
        QQmlComponent component(&engine, QUrl::fromLocalFile(mainQmlPath));
        QVERIFY2(component.isReady(), qPrintable(component.errorString()));
        QScopedPointer<QObject> rootObj(component.create());
        QVERIFY2(rootObj, qPrintable(component.errorString()));
        auto *window = qobject_cast<QQuickWindow *>(rootObj.data());
        QVERIFY(window);
        window->show();
        QVERIFY(QTest::qWaitForWindowExposed(window));

        auto *editor = window->findChild<QQuickItem *>(QStringLiteral("sourceEditor"));
        auto *palette = window->findChild<QQuickItem *>(QStringLiteral("quickSwitchPalette"));
        auto *input = window->findChild<QQuickItem *>(QStringLiteral("quickSwitchInput"));
        auto *list = window->findChild<QQuickItem *>(QStringLiteral("quickSwitchList"));
        QVERIFY(editor && palette && input && list);
        QVERIFY(QMetaObject::invokeMethod(editor, "forceActiveFocus"));
        QTRY_VERIFY(editor->hasActiveFocus());
        QVERIFY(!palette->property("paletteOpen").toBool());

        const auto paletteTitles = [&palette]() {
            QStringList titles;
            for (const QVariant &entry : palette->property("paletteItems").toList())
                titles << entry.toMap().value(QStringLiteral("title")).toString();
            return titles;
        };

        // Ctrl+Shift+O toggles the palette (WindowShortcut, as Ctrl+F above).
        QTest::keyClick(window, Qt::Key_O, Qt::ControlModifier | Qt::ShiftModifier);
        QTRY_VERIFY(palette->property("paletteOpen").toBool());
        QTRY_VERIFY(input->hasActiveFocus());
        // Empty query lists recents; both fresh pages are among them.
        QTRY_VERIFY(palette->property("paletteItems").toList().size() >= 1);
        QVERIFY(paletteTitles().contains(QStringLiteral("PaletteTargetPage")));
        QVERIFY(paletteTitles().contains(QStringLiteral("PaletteDecoyPage")));

        // Typing filters through the 120 ms debounce to the unique match.
        for (const char ch : QByteArray("PaletteTargetPage"))
            QTest::keyClick(window, ch);
        QTRY_VERIFY(palette->property("paletteItems").toList().size() == 1
                    && palette->property("paletteItems").toList().first().toMap()
                               .value(QStringLiteral("title")).toString()
                           == QStringLiteral("PaletteTargetPage"));
        const QString filteredUrl = palette->property("paletteItems")
                                        .toList().first().toMap()
                                        .value(QStringLiteral("fileUrl")).toString();
        QVERIFY(!filteredUrl.isEmpty());

        // Down wraps within the single result; Return opens it via
        // requestOpen and closes the palette.
        QTest::keyClick(window, Qt::Key_Down);
        QTRY_COMPARE(list->property("currentIndex").toInt(), 0);
        QTest::keyClick(window, Qt::Key_Return);
        QTRY_COMPARE(backend.fileUrl().toLocalFile(), QUrl(filteredUrl).toLocalFile());
        QCOMPARE(backend.fileName(), QStringLiteral("PaletteTargetPage.md"));
        QCOMPARE(backend.documentText(), QStringLiteral("# PaletteTargetPage\n\n"));
        QTRY_VERIFY(!palette->property("paletteOpen").toBool());

        // Esc path: reopen, Esc closes and hands focus back to the editor,
        // leaving the opened page current.
        QTest::keyClick(window, Qt::Key_O, Qt::ControlModifier | Qt::ShiftModifier);
        QTRY_VERIFY(palette->property("paletteOpen").toBool());
        QTest::keyClick(window, Qt::Key_Escape);
        QTRY_VERIFY(!palette->property("paletteOpen").toBool());
        QTRY_VERIFY(editor->hasActiveFocus());
        QCOMPARE(backend.fileUrl().toLocalFile(), QUrl(filteredUrl).toLocalFile());
    }

    // B92 identity selection: a refresh that reorders the palette must
    // keep the selected page (paletteSelectedPath), not the index
    // occupant, and an empty -> non-empty refresh must leave Enter live.
    void paletteSelectionSurvivesRefresh() {
        Backend backend;
        const QUrl alphaUrl = backend.vault()->createPage(QStringLiteral("Inbox"),
                                                          QStringLiteral("PaletteIdAlphaPage"));
        QTest::qWait(5);
        const QUrl betaUrl = backend.vault()->createPage(QStringLiteral("Inbox"),
                                                         QStringLiteral("PaletteIdBetaPage"));
        const QString alphaPath = alphaUrl.toLocalFile();
        const QString betaPath = betaUrl.toLocalFile();
        QString gammaPath;
        QString latePath;
        QVERIFY(!alphaPath.isEmpty() && !betaPath.isEmpty());
        backend.vault()->refresh();
        const auto cleanupPages = qScopeGuard([&alphaPath, &betaPath, &gammaPath, &latePath]() {
            QFile::remove(alphaPath);
            QFile::remove(betaPath);
            if (!gammaPath.isEmpty())
                QFile::remove(gammaPath);
            if (!latePath.isEmpty())
                QFile::remove(latePath);
        });

        const QString mainQmlPath = QFINDTESTDATA("../src/Main.qml");
        QVERIFY(!mainQmlPath.isEmpty());
        QQmlEngine engine;
        engine.rootContext()->setContextProperty(QStringLiteral("backend"), &backend);
        QQmlComponent component(&engine, QUrl::fromLocalFile(mainQmlPath));
        QVERIFY2(component.isReady(), qPrintable(component.errorString()));
        QScopedPointer<QObject> rootObj(component.create());
        QVERIFY2(rootObj, qPrintable(component.errorString()));
        auto *window = qobject_cast<QQuickWindow *>(rootObj.data());
        QVERIFY(window);
        window->show();
        QVERIFY(QTest::qWaitForWindowExposed(window));

        auto *editor = window->findChild<QQuickItem *>(QStringLiteral("sourceEditor"));
        auto *palette = window->findChild<QQuickItem *>(QStringLiteral("quickSwitchPalette"));
        auto *input = window->findChild<QQuickItem *>(QStringLiteral("quickSwitchInput"));
        auto *list = window->findChild<QQuickItem *>(QStringLiteral("quickSwitchList"));
        QVERIFY(editor && palette && input && list);
        QVERIFY(QMetaObject::invokeMethod(editor, "forceActiveFocus"));
        QTRY_VERIFY(editor->hasActiveFocus());

        QTest::keyClick(window, Qt::Key_O, Qt::ControlModifier | Qt::ShiftModifier);
        QTRY_VERIFY(palette->property("paletteOpen").toBool());
        QTRY_VERIFY(input->hasActiveFocus());
        QTRY_VERIFY(palette->property("paletteItems").toList().size() >= 2);
        const QVariantList beforeItems = palette->property("paletteItems").toList();
        const QString firstUrl = beforeItems.at(0).toMap().value(QStringLiteral("fileUrl")).toString();
        const QString selectedUrl = beforeItems.at(1).toMap().value(QStringLiteral("fileUrl")).toString();
        QVERIFY(!firstUrl.isEmpty() && !selectedUrl.isEmpty() && firstUrl != selectedUrl);
        QCOMPARE(palette->property("paletteSelectedPath").toString(), firstUrl);

        // Select the second item by identity, not just by index.
        QTest::keyClick(window, Qt::Key_Down);
        QTRY_COMPARE(list->property("currentIndex").toInt(), 1);
        QCOMPARE(palette->property("paletteSelectedPath").toString(), selectedUrl);

        // Adding a page fires vaultChanged and pends a debounce refresh
        // that reorders the recents. Activate immediately: whether the
        // refresh has settled (selection followed by identity) or is
        // still pending (activatePaletteItem pre-captures the selected
        // path before flushing it), the originally selected page must
        // open, not whoever now sits at index 1.
        QTest::qWait(5);
        const QUrl gammaUrl = backend.vault()->createPage(QStringLiteral("Inbox"),
                                                          QStringLiteral("PaletteIdGammaPage"));
        gammaPath = gammaUrl.toLocalFile();
        QVERIFY(!gammaPath.isEmpty());
        QTest::keyClick(window, Qt::Key_Return);
        QTRY_COMPARE(backend.fileUrl().toLocalFile(), QUrl(selectedUrl).toLocalFile());
        QCOMPARE(backend.fileName(), QFileInfo(QUrl(selectedUrl).toLocalFile()).fileName());
        QTRY_VERIFY(!palette->property("paletteOpen").toBool());

        // Empty -> non-empty transition: a no-match query empties the
        // list and clears the selection; creating the matching page
        // repopulates it and Enter must open that page, not stay dead.
        QTest::keyClick(window, Qt::Key_O, Qt::ControlModifier | Qt::ShiftModifier);
        QTRY_VERIFY(palette->property("paletteOpen").toBool());
        QTRY_VERIFY(input->hasActiveFocus());
        for (const char ch : QByteArray("PaletteIdNoSuchPageZZZ"))
            QTest::keyClick(window, ch);
        QTRY_VERIFY(palette->property("paletteItems").toList().isEmpty());
        QCOMPARE(palette->property("paletteSelectedPath").toString(), QString());
        QCOMPARE(list->property("currentIndex").toInt(), -1);

        const QUrl lateUrl = backend.vault()->createPage(QStringLiteral("Inbox"),
                                                         QStringLiteral("PaletteIdNoSuchPageZZZ"));
        latePath = lateUrl.toLocalFile();
        QVERIFY(!latePath.isEmpty());
        QTRY_VERIFY(palette->property("paletteItems").toList().size() == 1
                    && palette->property("paletteItems").toList().first().toMap()
                               .value(QStringLiteral("title")).toString()
                           == QStringLiteral("PaletteIdNoSuchPageZZZ"));
        QCOMPARE(list->property("currentIndex").toInt(), 0);
        QCOMPARE(palette->property("paletteSelectedPath").toString(),
                 palette->property("paletteItems").toList().first().toMap()
                     .value(QStringLiteral("fileUrl")).toString());

        QTest::keyClick(window, Qt::Key_Return);
        QTRY_COMPARE(backend.fileUrl().toLocalFile(), latePath);
        QCOMPARE(backend.fileName(), QStringLiteral("PaletteIdNoSuchPageZZZ.md"));
        QTRY_VERIFY(!palette->property("paletteOpen").toBool());
    }

    void previewToggleShowsRenderedView() {
        const QString mainQmlPath = QFINDTESTDATA("../src/Main.qml");
        QVERIFY(!mainQmlPath.isEmpty());

        Backend backend;
        QQmlEngine engine;
        engine.rootContext()->setContextProperty(QStringLiteral("backend"), &backend);
        QQmlComponent component(&engine, QUrl::fromLocalFile(mainQmlPath));
        QVERIFY2(component.isReady(), qPrintable(component.errorString()));
        QScopedPointer<QObject> rootObj(component.create());
        QVERIFY2(rootObj, qPrintable(component.errorString()));
        auto *window = qobject_cast<QQuickWindow *>(rootObj.data());
        QVERIFY(window);
        window->show();
        QVERIFY(QTest::qWaitForWindowExposed(window));

        auto *editor = window->findChild<QQuickItem *>(QStringLiteral("sourceEditor"));
        auto *preview = window->findChild<QQuickItem *>(QStringLiteral("previewView"));
        QVERIFY(editor && preview);
        QVERIFY(!window->property("previewOpen").toBool());
        QVERIFY(editor->property("visible").toBool());
        QVERIFY(!preview->property("visible").toBool());

        QVERIFY(QMetaObject::invokeMethod(window, "togglePreview"));
        QTRY_VERIFY(window->property("previewOpen").toBool());
        QTRY_VERIFY(preview->property("visible").toBool());
        QVERIFY(!editor->property("visible").toBool());
        QTRY_VERIFY(preview->hasActiveFocus());

        // The preview text is bound live to the source editor's text.
        editor->setProperty("text", QStringLiteral("# Preview Title\n\nfirst body"));
        QTRY_VERIFY(preview->property("text").toString().contains(QStringLiteral("Preview Title")));
        QTRY_VERIFY(preview->property("text").toString().contains(QStringLiteral("first body")));
        editor->setProperty("text", QStringLiteral("# Preview Title\n\nsecond body"));
        QTRY_VERIFY(preview->property("text").toString().contains(QStringLiteral("second body")));

        // Toggling back hides the preview and focuses the editor again.
        QVERIFY(QMetaObject::invokeMethod(window, "togglePreview"));
        QTRY_VERIFY(!window->property("previewOpen").toBool());
        QTRY_VERIFY(editor->property("visible").toBool());
        QVERIFY(!preview->property("visible").toBool());
        QTRY_VERIFY(editor->hasActiveFocus());
    }

    void closeTabModifiedUntitledDialog() {
        QTemporaryDir directory;
        QVERIFY(directory.isValid());
        const QString aPath = directory.filePath(QStringLiteral("A.md"));
        const QString bPath = directory.filePath(QStringLiteral("B.md"));
        writeFile(aPath, "alpha body\n");
        writeFile(bPath, "beta body\n");

        // Reach the state the closeTabAt dialog branch guards (active
        // index restored, current document modified and untitled) the
        // way prod does: loadTabs only lists the persisted tabs with no
        // document open (backend.cpp:247-250,845-860), and the restored
        // current document is the untitled recovery draft --
        // attachDocument's restoreRecovery sets it with an empty
        // fileUrl (backend.cpp:2042-2058), after which the editor's
        // onCompleted activateTab(activeTabIndex) (Main.qml:2752-2753)
        // refuses to switch away from the modified untitled draft
        // (canSwitchAwayFromCurrentDocument), leaving the restored
        // active index in place. Untitled documents have no tab of
        // their own (syncTabWithCurrentFile), so this recovery restore
        // is how the state is reached.
        {
            Backend first;
            QVERIFY(attachTextEdit(&first));
            first.open(QUrl::fromLocalFile(aPath));
            first.openInTab(QUrl::fromLocalFile(bPath));
            QCOMPARE(first.openTabs().size(), 2);
            QCOMPARE(first.activeTabIndex(), 1);
        }
        {
            // An untitled draft whose recovery snapshot outlives it.
            Backend second;
            QQuickTextDocument *draftDocument = attachTextEdit(&second);
            QVERIFY(draftDocument);
            draftDocument->textDocument()->setPlainText(QStringLiteral("draft"));
            QVERIFY(second.editorTextChanged());
            QVERIFY(second.modified());
            QTest::qWait(900); // recovery timer (750 ms) writes the snapshot
            QVERIFY(QFileInfo::exists(second.m_recoveryPath));
        }

        const QString mainQmlPath = QFINDTESTDATA("../src/Main.qml");
        QVERIFY(!mainQmlPath.isEmpty());

        Backend backend;
        // A run that fails before Discard must not leave a draft behind.
        const auto forgetDraft = qScopeGuard([&backend] { backend.discardRecovery(); });
        QQmlEngine engine;
        engine.rootContext()->setContextProperty(QStringLiteral("backend"), &backend);
        QQmlComponent component(&engine, QUrl::fromLocalFile(mainQmlPath));
        QVERIFY2(component.isReady(), qPrintable(component.errorString()));
        QScopedPointer<QObject> rootObj(component.create());
        QVERIFY2(rootObj, qPrintable(component.errorString()));
        auto *window = qobject_cast<QQuickWindow *>(rootObj.data());
        QVERIFY(window);
        window->show();
        QVERIFY(QTest::qWaitForWindowExposed(window));

        QCOMPARE(backend.openTabs().size(), 2);
        QCOMPARE(backend.activeTabIndex(), 1);
        QVERIFY(backend.fileUrl().isEmpty());
        QCOMPARE(backend.documentText(), QStringLiteral("draft"));
        QVERIFY(backend.modified());
        auto *editor = window->findChild<QQuickItem *>(QStringLiteral("sourceEditor"));
        QObject *dialog = window->findChild<QObject *>(QStringLiteral("unsavedChangesDialog"));
        QVERIFY(editor && dialog);
        QSignalSpy discardSpy(dialog, SIGNAL(discardRequested()));

        QVERIFY(QMetaObject::invokeMethod(window, "closeTabAt", Q_ARG(QVariant, 1)));
        QTRY_VERIFY(dialog->property("opened").toBool());
        QCOMPARE(backend.openTabs().size(), 2);
        QCOMPARE(window->property("pendingAction").toString(), QStringLiteral("closeTab"));
        QCOMPARE(window->property("pendingCloseTab").toInt(), 1);
        QCOMPARE(backend.documentText(), QStringLiteral("draft"));

        // Discard runs completePendingAction: neighbour opens, tab closes.
        QTest::keyClick(window, Qt::Key_D);
        QTRY_COMPARE(discardSpy.count(), 1);
        QTRY_COMPARE(backend.openTabs().size(), 1);
        QCOMPARE(backend.activeTabIndex(), 0);
        QCOMPARE(backend.fileUrl().toLocalFile(), aPath);
        QCOMPARE(backend.documentText(), QStringLiteral("alpha body\n"));
        QCOMPARE(window->property("pendingAction").toString(), QString());
    }

    void vaultGraphDialogSmoke() {
        QTemporaryDir vaultDir;
        QVERIFY(vaultDir.isValid());
        qputenv("NOTESMAX_VAULT_DIR", vaultDir.path().toUtf8());
        const auto restoreEnv = qScopeGuard([] { qunsetenv("NOTESMAX_VAULT_DIR"); });

        const QString mainQmlPath = QFINDTESTDATA("../src/Main.qml");
        QVERIFY(!mainQmlPath.isEmpty());

        Backend backend;
        QQmlEngine engine;
        engine.rootContext()->setContextProperty(QStringLiteral("backend"), &backend);
        QQmlComponent component(&engine, QUrl::fromLocalFile(mainQmlPath));
        QVERIFY2(component.isReady(), qPrintable(component.errorString()));
        QScopedPointer<QObject> rootObj(component.create());
        QVERIFY2(rootObj, qPrintable(component.errorString()));
        auto *window = qobject_cast<QQuickWindow *>(rootObj.data());
        QVERIFY(window);
        window->show();
        QVERIFY(QTest::qWaitForWindowExposed(window));

        QObject *dialog = window->findChild<QObject *>(QStringLiteral("graphDialog"));
        auto *emptyLabel = window->findChild<QQuickItem *>(QStringLiteral("graphEmptyLabel"));
        QVERIFY(dialog && emptyLabel);

        // Empty vault: the graph opens and the empty label shows.
        QVERIFY(QMetaObject::invokeMethod(dialog, "openGraph"));
        QTRY_VERIFY(dialog->property("opened").toBool());
        QTRY_VERIFY(emptyLabel->property("visible").toBool());

        // With a page in the vault, reopening reloads and hides it.
        const QUrl pageUrl = backend.vault()->createPage(QStringLiteral("Inbox"),
                                                         QStringLiteral("GraphSmokePage"));
        QVERIFY(!pageUrl.isEmpty());
        QVERIFY(QFileInfo::exists(pageUrl.toLocalFile()));
        QVERIFY(QMetaObject::invokeMethod(dialog, "openGraph"));
        QTRY_VERIFY(!emptyLabel->property("visible").toBool());
        QVERIFY(dialog->property("opened").toBool());
    }

    // Home/End from a collection-header current row land on the first /
    // last page row (stepCurrent's boundary-header large-delta path,
    // VaultSidebar.qml). Header rows are selected by setting the
    // ListView current index (the delegate click also collapses the
    // section, which would hide the very pages Home must reach); the
    // keys then go through the real treeList Keys handlers.
    void sidebarTreeHomeEndFromHeader() {
        QTemporaryDir vaultDir;
        QVERIFY(vaultDir.isValid());
        qputenv("NOTESMAX_VAULT_DIR", vaultDir.path().toUtf8());
        const auto restoreEnv = qScopeGuard([] { qunsetenv("NOTESMAX_VAULT_DIR"); });

        const QDir root(vaultDir.path());
        QVERIFY(root.mkpath(QStringLiteral("Inbox")));
        QVERIFY(root.mkpath(QStringLiteral("Ideas")));
        const auto writePage = [&root](const QString &rel, const QString &content) {
            QFile file(root.filePath(rel));
            QVERIFY(file.open(QIODevice::WriteOnly | QIODevice::Truncate));
            file.write(content.toUtf8());
            file.close();
        };
        writePage(QStringLiteral("Inbox/HomeAlphaPage.md"), QStringLiteral("# HomeAlphaPage\n"));
        writePage(QStringLiteral("Inbox/HomeBetaPage.md"), QStringLiteral("# HomeBetaPage\n"));
        writePage(QStringLiteral("Ideas/HomeGammaPage.md"), QStringLiteral("# HomeGammaPage\n"));

        const QString mainQmlPath = QFINDTESTDATA("../src/Main.qml");
        QVERIFY(!mainQmlPath.isEmpty());

        Backend backend;
        QQmlEngine engine;
        engine.rootContext()->setContextProperty(QStringLiteral("backend"), &backend);
        QQmlComponent component(&engine, QUrl::fromLocalFile(mainQmlPath));
        QVERIFY2(component.isReady(), qPrintable(component.errorString()));
        QScopedPointer<QObject> rootObj(component.create());
        QVERIFY2(rootObj, qPrintable(component.errorString()));
        auto *window = qobject_cast<QQuickWindow *>(rootObj.data());
        QVERIFY(window);
        window->show();
        QVERIFY(QTest::qWaitForWindowExposed(window));
        window->setProperty("sidebarOpen", true);

        QObject *sidebar = window->findChild<QObject *>(QStringLiteral("vaultSidebar"));
        auto *treeList = window->findChild<QQuickItem *>(QStringLiteral("treeList"));
        QVERIFY(sidebar && treeList);
        // Two collection headers + three page rows, in scan order.
        QTRY_COMPARE(sidebar->property("flatRows").toList().size(), 5);
        const QVariantList rows = sidebar->property("flatRows").toList();
        int firstHeader = -1;
        int lastHeader = -1;
        for (int i = 0; i < rows.size(); ++i) {
            if (rows.at(i).toMap().value(QStringLiteral("kind")).toString()
                == QStringLiteral("collection")) {
                if (firstHeader < 0)
                    firstHeader = i;
                lastHeader = i;
            }
        }
        QVERIFY(firstHeader == 0 && lastHeader > firstHeader && lastHeader < rows.size() - 1);
        const QString firstPagePath =
            rows.at(firstHeader + 1).toMap().value(QStringLiteral("path")).toString();
        const QString lastPagePath =
            rows.last().toMap().value(QStringLiteral("path")).toString();
        QVERIFY(rows.at(firstHeader + 1).toMap().value(QStringLiteral("kind")).toString()
                    == QStringLiteral("page")
                && rows.last().toMap().value(QStringLiteral("kind")).toString()
                       == QStringLiteral("page")
                && firstPagePath != lastPagePath);

        QVERIFY(QMetaObject::invokeMethod(treeList, "forceActiveFocus"));
        QTRY_VERIFY(treeList->hasActiveFocus());

        // Home from the first header lands on the first page row.
        treeList->setProperty("currentIndex", firstHeader);
        QCOMPARE(treeList->property("currentIndex").toInt(), firstHeader);
        QTest::keyClick(window, Qt::Key_Home);
        QTRY_COMPARE(treeList->property("currentIndex").toInt(), firstHeader + 1);
        QCOMPARE(sidebar->property("flatRows").toList().at(firstHeader + 1).toMap()
                     .value(QStringLiteral("path")).toString(),
                 firstPagePath);

        // End from the trailing header lands on the last page row.
        treeList->setProperty("currentIndex", lastHeader);
        QCOMPARE(treeList->property("currentIndex").toInt(), lastHeader);
        QTest::keyClick(window, Qt::Key_End);
        QTRY_COMPARE(treeList->property("currentIndex").toInt(), rows.size() - 1);
        QCOMPARE(sidebar->property("flatRows").toList().last().toMap()
                     .value(QStringLiteral("path")).toString(),
                 lastPagePath);
    }

private:
    // The character formats the highlighter gives a single line of text.
    static QList<QTextCharFormat> highlightedFormats(const QString &text, int caret = -1) {
        QTextDocument document;
        document.setPlainText(text);
        MarkdownHighlighter highlighter(&document);
        highlighter.setTheme(true, "#101010", "#eeeeee", "#5584aa", "#23372b");
        highlighter.rehighlight();
        if (caret >= 0)
            highlighter.setCaret(caret);
        QList<QTextCharFormat> formats(text.length());
        for (const auto &range : document.firstBlock().layout()->formats()) {
            for (int i = range.start; i < range.start + range.length; ++i)
                formats[i] = range.format;
        }
        return formats;
    }

    // Points HOME at a scratch tree holding one colors.toml, and puts it back on the way out.
    struct ScopedTheme {
        explicit ScopedTheme(const QByteArray &palette) {
            const QString themeDirectory = home.path()
                + QStringLiteral("/.local/state/omarchy/current/theme");
            QFile colorsFile(themeDirectory + QStringLiteral("/colors.toml"));
            ok = home.isValid() && QDir().mkpath(themeDirectory)
                && qputenv("HOME", home.path().toUtf8())
                && colorsFile.open(QIODevice::WriteOnly | QIODevice::Text)
                && colorsFile.write(palette) == qint64(palette.size());
        }
        ~ScopedTheme() { qputenv("HOME", originalHome); }

        QTemporaryDir home;
        QByteArray originalHome = qgetenv("HOME");
        bool ok = false;
    };

    // Builds a minimal TextEdit and attaches its document to the backend, so
    // editorTextChanged() sees real edits. The engine outlives the returned
    // editor because it is a data member.
    QObject *makeEditor(Backend &backend) {
        QQmlComponent component(&m_engine);
        component.setData(
            "import QtQuick\nTextEdit { property var doc: textDocument }", QUrl());
        if (!component.isReady()) {
            qWarning() << component.errorString();
            return nullptr;
        }
        QObject *editor = component.create();
        if (editor)
            backend.attachDocument(editor->property("doc").value<QObject *>());
        return editor;
    }

    static void writeFile(const QString &path, const QByteArray &contents) {
        QFile file(path);
        QVERIFY(file.open(QIODevice::WriteOnly | QIODevice::Truncate));
        QCOMPARE(file.write(contents), qint64(contents.size()));
    }

    // Writes while the backend is not watching, as when an event is missed.
    static void writeFileUnwatched(Backend &backend, const QString &path,
                                   const QByteArray &contents) {
        backend.m_fileWatcher.removePath(path);
        writeFile(path, contents);
    }

    static QByteArray readFile(const QString &path) {
        QFile file(path);
        if (!file.open(QIODevice::ReadOnly))
            return {};
        return file.readAll();
    }

    // Loads a bare TextEdit, attaches its document to the backend, and returns
    // the QQuickTextDocument. The engine and TextEdit are parented to the
    // backend so they outlive the helper call.
    QQuickTextDocument *attachTextEdit(Backend *backend) {
        auto *engine = new QQmlEngine(backend);
        auto *component = new QQmlComponent(engine);
        component->setData(R"QML(
            import QtQuick
            TextEdit { }
        )QML", QUrl::fromLocalFile(QStringLiteral("Harness.qml")));
        if (!component->isReady())
            return nullptr;

        QObject *editor = component->create();
        if (!editor)
            return nullptr;
        editor->setParent(backend);

        auto *quickDocument = qobject_cast<QQuickTextDocument *>(
            editor->property("textDocument").value<QObject *>());
        if (!quickDocument)
            return nullptr;

        backend->attachDocument(quickDocument);
        return quickDocument;
    }

    QQmlEngine m_engine;
    QTemporaryDir m_settingsDirectory;
};

QTEST_MAIN(OmawriteTest)
#include "omawrite_tests.moc"
