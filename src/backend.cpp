#include "backend.h"

#include <QClipboard>
#include <QtConcurrent/QtConcurrentRun>
#include <QColor>
#include <QCoreApplication>
#include <QDir>
#include <QFile>
#include <QFileInfo>
#include <QFont>
#include <QFontDatabase>
#include <QGuiApplication>
#include <QMimeData>
#include <QProcess>
#include <QPrintDialog>
#include <QPrinter>
#include <QQuickItem>
#include <QQuickTextDocument>
#include <QRegularExpression>
#include <QScreen>
#include <QSettings>
#include <QStandardPaths>
#include <QStringDecoder>
#include <QJsonDocument>
#include <QJsonObject>
#include <QLockFile>
#include <QSaveFile>
#include <QTextBlock>
#include <QTextBlockFormat>
#include <QTextCursor>
#include <QTextDocument>
#include <QTextLayout>
#include <QTextStream>
#include <QUrl>
#include <QVariantMap>
#include <QVector>
#include <QWindow>

#include <algorithm>
#include <cmath>
#include <iterator>

#include "markdownhighlighter.h"

constexpr qreal typoraLineHeightPercent = 140;

static QTextBlockFormat lineHeightFormat() {
    QTextBlockFormat format;
    format.setLineHeight(typoraLineHeightPercent, QTextBlockFormat::ProportionalHeight);
    return format;
}
const QString lastSaveDirectorySetting = QStringLiteral("file/lastSaveDirectory");
const QString textZoomSetting = QStringLiteral("text/zoom");

// The user's own text size, multiplied onto the desktop's text scale.
// Browser-sized steps, with a wider range for small and large displays.
constexpr qreal textZoomSteps[] = {0.5, 0.67, 0.75, 0.9, 1.0, 1.1, 1.25, 1.5, 1.75, 2.0, 2.5, 3.0};
constexpr int textZoomStepCount = int(std::size(textZoomSteps));

const QString editorFontSetting = QStringLiteral("editor/font");
const QString openTabsSetting = QStringLiteral("editor/openTabs");
const QString activeTabIndexSetting = QStringLiteral("editor/activeTabIndex");
constexpr int maxHistoryEntries = 100;
const QString themeIdSetting = QStringLiteral("appearance/theme");
const QString themeWallpaperSetting = QStringLiteral("appearance/wallpaper");

struct ThemePreset {
    const char *id;
    const char *name;
    const char *category;
    bool dark;
    const char *background;
    const char *foreground;
    const char *accent;
    const char *panel;
    const char *selection;
    const char *selectionForeground;
    bool defaultWallpaper;
};

static const ThemePreset kThemePresets[] = {
    {"swirl-buck", "Swirl Buck", "dark", true, "#141216", "#e6e2e4", "#5d85ba", "#1f1b22", "#2f3d56", "#f2eff2", true},
    {"tokyo-night", "Tokyo Night", "dark", true, "#1a1b26", "#c0caf5", "#7aa2f7", "#24283b", "#364a82", "#c0caf5", true},
    {"ristretto", "Ristretto", "dark", true, "#2c2525", "#e6d9db", "#f38d70", "#383030", "#524242", "#f1e5e7", false},
    {"matte-black", "Matte Black", "dark", true, "#121212", "#d4d4d4", "#e68e0d", "#1c1c1c", "#424242", "#ffffff", false},
    {"catppuccin", "Catppuccin Mocha", "dark", true, "#1e1e2e", "#cdd6f4", "#89b4fa", "#29293e", "#45475a", "#cdd6f4", false},
    {"everforest", "Everforest", "dark", true, "#2d353b", "#d3c6aa", "#a7c080", "#374145", "#4f5b58", "#e6dec8", false},
    {"gruvbox", "Gruvbox Dark", "dark", true, "#282828", "#d4be98", "#7daea3", "#343230", "#504945", "#ebdbb2", false},
    {"nord", "Nord", "dark", true, "#2e3440", "#d8dee9", "#81a1c1", "#3b4252", "#4c566a", "#eceff4", false},
    {"kanagawa", "Kanagawa", "dark", true, "#1f1f28", "#dcd7ba", "#7e9cd8", "#2a2a37", "#2d4f67", "#dcd7ba", false},
    {"obsidian", "Obsidian Minimal", "dark", true, "#16161a", "#dcddde", "#a78bfa", "#212128", "#3b3556", "#f4f4f6", false},
    {"flexoki-light", "Flexoki Paper", "light", false, "#fffcf0", "#100f0f", "#205ea6", "#f2f0e5", "#cecdc3", "#100f0f", false},
    {"rose-pine-dawn", "Rosé Pine Dawn", "light", false, "#faf4ed", "#575279", "#56949f", "#f2e9e1", "#dfdad9", "#575279", false},
    {"catppuccin-latte", "Catppuccin Latte", "light", false, "#eff1f5", "#4c4f69", "#1e66f5", "#e4e7ee", "#ccd0da", "#4c4f69", false},
    {"ia-writer-light", "iA Writer Light", "light", false, "#f7f7f7", "#1a1a1a", "#0088ee", "#ececec", "#cbe5ff", "#1a1a1a", false},
    {"sepia-paper", "Sepia Paper", "light", false, "#f4ecd8", "#3b3228", "#268bd2", "#eae0c6", "#dfd1b0", "#3b3228", false},
    {"system", "System Auto", "auto", true, "#101010", "#eeeeee", "#5584aa", "#1e1e1e", "#186a9a", "#eeeeee", false},
};

static const ThemePreset *findThemePreset(const QString &id) {
    for (const auto &preset : kThemePresets) {
        if (id == QLatin1String(preset.id))
            return &preset;
    }
    return nullptr;
}

// Noto ships a separate family per script, which buries every other font in
// the picker. Offer only the core Latin families; the rest still serve as
// fallbacks for whatever scripts a document contains.
const QStringList keptNotoFamilies = {QStringLiteral("Noto Sans"),
                                      QStringLiteral("Noto Sans Mono"),
                                      QStringLiteral("Noto Serif")};

// Fontconfig's generic aliases just point at another listed family.
const QStringList genericFontAliases = {QStringLiteral("Monospace"), QStringLiteral("Mono"),
                                        QStringLiteral("Sans Serif"), QStringLiteral("Sans"),
                                        QStringLiteral("Serif"), QStringLiteral("System-ui")};

// Symbol fonts often claim Latin coverage because they map their glyphs onto
// ASCII, so they can only be told apart by name. D050000L is URW's Dingbats.
const QRegularExpression symbolFontName(
    QStringLiteral("symbol|dingbat|emoji|icon|awesome|^D050000L$"),
    QRegularExpression::CaseInsensitiveOption);

namespace {

// A shade of `from` carried part of the way towards `to`.
QColor blend(const QColor &from, const QColor &to, qreal amount) {
    return QColor::fromRgbF(from.redF() + (to.redF() - from.redF()) * amount,
                            from.greenF() + (to.greenF() - from.greenF()) * amount,
                            from.blueF() + (to.blueF() - from.blueF()) * amount);
}

struct DecodedFile {
    QByteArray contents;
    QString text;
    bool savesUnchanged = false;
};

// Strips carriage returns to match QIODevice::Text (sharing the buffer when
// none exist), decodes UTF-8 once, and reports whether saving back as plain
// UTF-8 would preserve every byte on disk.
DecodedFile decodeFileContents(const QByteArray &raw) {
    const bool hasCarriageReturn = raw.contains('\r');
    QByteArray contents = raw;
    if (hasCarriageReturn)
        contents.replace("\r", "");
    QStringDecoder decoder(QStringDecoder::Utf8, QStringConverter::Flag::Stateless);
    QString text = decoder.decode(contents);
    const bool hasBom = raw.startsWith("\xEF\xBB\xBF");
    return {std::move(contents), std::move(text),
            !hasCarriageReturn && !hasBom && !decoder.hasError()};
}

enum class WordCharKind { Other, Joiner, Word, Cjk };

// Characters with Script=Common whose Unicode Script_Extensions include Han,
// Hiragana, or Katakana (e.g. U+30FC "ー" in "コーヒー"), matching PCRE2's
// (?=[\p{L}\p{N}])[\p{Han}\p{Hiragana}\p{Katakana}].
bool isCjkCommonLetterOrNumber(char32_t cp) {
    return cp == 0x3006 || (cp >= 0x3031 && cp <= 0x3035) || cp == 0x303C || cp == 0x30FC
        || (cp >= 0x3192 && cp <= 0x3195) || (cp >= 0x3220 && cp <= 0x3229)
        || (cp >= 0x3280 && cp <= 0x3289) || cp == 0xFF70
        || cp == 0xFF9E || cp == 0xFF9F || (cp >= 0x1D360 && cp <= 0x1D371);
}

WordCharKind classifyWordChar(char32_t cp) {
    if (cp < 0x80) {
        if ((cp >= 'A' && cp <= 'Z') || (cp >= 'a' && cp <= 'z') || (cp >= '0' && cp <= '9'))
            return WordCharKind::Word;
        if (cp == '\'' || cp == '-')
            return WordCharKind::Joiner;
        return WordCharKind::Other;
    }
    if (!QChar::isLetterOrNumber(cp))
        return WordCharKind::Other;
    const QChar::Script script = QChar::script(cp);
    if (script == QChar::Script_Han || script == QChar::Script_Hiragana
            || script == QChar::Script_Katakana || isCjkCommonLetterOrNumber(cp))
        return WordCharKind::Cjk;
    return WordCharKind::Word;
}

char32_t decodeCodePoint(const QChar *data, qsizetype size, qsizetype &index) {
    const char16_t unit = data[index++].unicode();
    if (QChar::isHighSurrogate(unit) && index < size && data[index].isLowSurrogate())
        return QChar::surrogateToUcs4(unit, data[index++].unicode());
    return unit;
}

}

QString Backend::normalizedLinkUrl(const QString &clipboardText) {
    QString candidate = clipboardText.trimmed();
    static const QRegularExpression lineBreakRe(QStringLiteral("[\\r\\n]"));
    const int lineBreak = candidate.indexOf(lineBreakRe);
    if (lineBreak >= 0)
        candidate = candidate.left(lineBreak).trimmed();

    if (candidate.isEmpty())
        return {};

    if (candidate.startsWith(QStringLiteral("www."), Qt::CaseInsensitive))
        candidate.prepend(QStringLiteral("https://"));

    static const QRegularExpression schemeRe(
        QStringLiteral("^[A-Za-z][A-Za-z0-9+.-]*:"));
    if (!schemeRe.match(candidate).hasMatch())
        return {};

    const QUrl url(candidate);
    if (!url.isValid() || url.scheme().isEmpty())
        return {};

    const QString scheme = url.scheme().toLower();
    const bool webUrl = scheme == QStringLiteral("http")
        || scheme == QStringLiteral("https")
        || scheme == QStringLiteral("ftp");
    if (webUrl && url.host().isEmpty())
        return {};

    if (!webUrl && scheme != QStringLiteral("mailto"))
        return {};

    return url.toString();
}

Backend::Backend(QObject *parent)
    : QObject(parent)
    , m_ai(new AiCompleter(this))
    , m_vault(new VaultManager(this)) {
    // A settings file truncated by a crash reads back as an empty value, and
    // both that and a NaN would clamp to the smallest size rather than fall
    // back to the default.
    bool zoomOk = false;
    const qreal storedZoom = QSettings().value(textZoomSetting, 1.0).toDouble(&zoomOk);
    m_textZoom = zoomOk && storedZoom > 0 ? qBound(textZoomSteps[0], storedZoom,
                                                   textZoomSteps[textZoomStepCount - 1])
                                          : 1.0;

    const QString savedFont = QSettings().value(editorFontSetting).toString();
    m_editorFont = !savedFont.isEmpty() && QFontDatabase::hasFamily(savedFont)
        ? savedFont
        : defaultEditorFont();

    // Tabs from the last session are listed, not reopened: no document is
    // attached yet, and restoring a draft on attach may set the file instead.
    // The interface activates the saved tab once the editor is ready.
    loadTabs();

    const QString stateDirectory = QStandardPaths::writableLocation(QStandardPaths::AppDataLocation);
    QDir().mkpath(stateDirectory);
    // Claim an orphaned snapshot before taking an empty slot. This ensures a
    // crash in window 2 is still recovered even if window 1 exited normally.
    for (int pass = 0; pass < 2 && !m_recoveryLock; ++pass) {
        for (int slot = 0; slot < 100; ++slot) {
            const QString base = QDir(stateDirectory).filePath(
                QStringLiteral("recovery-%1").arg(slot));
            const bool snapshotExists = QFileInfo::exists(base + QStringLiteral(".json"));
            if ((pass == 0) != snapshotExists)
                continue;
            auto lock = std::make_unique<QLockFile>(base + QStringLiteral(".lock"));
            if (lock->tryLock()) {
                m_recoveryPath = base + QStringLiteral(".json");
                m_recoveryLock = std::move(lock);
                break;
            }
        }
    }
    m_wordCountTimer.setSingleShot(true);
    m_wordCountTimer.setInterval(120);
    connect(&m_wordCountTimer, &QTimer::timeout, this, &Backend::refreshWordCount);
    connect(&m_wordCountWatcher, &QFutureWatcher<int>::finished, this, [this] {
        if (!m_wordCountStale)
            setWordCount(m_wordCountWatcher.result());
        if (m_wordCountAgain) {
            m_wordCountAgain = false;
            refreshWordCount();
        }
    });
    m_recoveryTimer.setSingleShot(true);
    m_recoveryTimer.setInterval(750);
    connect(&m_recoveryTimer, &QTimer::timeout, this, &Backend::writeRecovery);
    m_autoSaveTimer.setSingleShot(true);
    m_autoSaveTimer.setInterval(500);
    connect(&m_autoSaveTimer, &QTimer::timeout, this, &Backend::autoSave);
    // Tools that replace a file by removing it and writing it again leave it
    // briefly missing, so let the burst settle before deciding what happened.
    m_fileCheckTimer.setSingleShot(true);
    m_fileCheckTimer.setInterval(100);
    connect(&m_fileCheckTimer, &QTimer::timeout, this, &Backend::checkWatchedFile);
    connect(&m_fileWatcher, &QFileSystemWatcher::fileChanged, &m_fileCheckTimer,
            qOverload<>(&QTimer::start));
    connect(&m_fileWatcher, &QFileSystemWatcher::directoryChanged, &m_fileCheckTimer,
            qOverload<>(&QTimer::start));

    // User themes load before the saved theme is applied, so a saved user
    // theme (or a user override of a built-in) resolves on startup.
    loadUserThemes();
    loadOmarchyTheme();
    watchOmarchyTheme();
    // Switching themes touches several watched paths in a row, and the theme
    // folder can be briefly missing, so reload once the burst has settled.
    m_themeReloadTimer.setSingleShot(true);
    m_themeReloadTimer.setInterval(100);
    connect(&m_themeReloadTimer, &QTimer::timeout, this, [this]() {
        loadOmarchyTheme();
        watchOmarchyTheme();
    });
    connect(&m_themeWatcher, &QFileSystemWatcher::fileChanged, &m_themeReloadTimer,
            qOverload<>(&QTimer::start));
    connect(&m_themeWatcher, &QFileSystemWatcher::directoryChanged, &m_themeReloadTimer,
            qOverload<>(&QTimer::start));
}

Backend::~Backend() = default;

void Backend::setParentWindow(QWindow *window) {
    m_parentWindow = window;
}

// The name an untitled document goes by, which a save suggests too.
QString Backend::untitledName() {
    return tr("Untitled") + QStringLiteral(".md");
}

void Backend::retranslate() {
    emit fileUrlChanged();
}

QString Backend::fileName() const {
    if (!m_fileUrl.isValid() || m_fileUrl.isEmpty())
        return untitledName();

    if (m_fileUrl.isLocalFile()) {
        const QFileInfo info(m_fileUrl.toLocalFile());
        if (!info.fileName().isEmpty())
            return info.fileName();
    }

    const QString name = m_fileUrl.fileName();
    return name.isEmpty() ? untitledName() : name;
}

void Backend::setDarkMode(bool darkMode) {
    m_systemDarkMode = darkMode;
    loadOmarchyTheme();
}

void Backend::setThemeId(const QString &themeId) {
    ThemeValues theme;
    const bool found = themeValuesForId(themeId, &theme);
    const QString normalized = found ? theme.id : QStringLiteral("system");
    QSettings settings;
    settings.setValue(themeIdSetting, normalized);
    // The wallpaper toggle is the user's persistent preference: a preset's
    // default only applies until the user has ever toggled it themselves.
    const bool nextWallpaper = settings.contains(themeWallpaperSetting)
        ? settings.value(themeWallpaperSetting).toBool()
        : (found ? theme.defaultWallpaper : false);
    settings.setValue(themeWallpaperSetting, nextWallpaper);
    m_themeId = normalized;
    m_themeWallpaper = nextWallpaper;
    loadOmarchyTheme();
}

void Backend::setThemeWallpaper(bool enabled) {
    if (m_themeWallpaper == enabled)
        return;
    m_themeWallpaper = enabled;
    QSettings().setValue(themeWallpaperSetting, enabled);
    emit themeColorsChanged();
}

QVariantList Backend::availableThemes() const {
    return m_availableThemes;
}

bool Backend::themeValuesForId(const QString &themeId, ThemeValues *values) const {
    // A user theme wins over a built-in preset carrying the same id.
    for (const ThemeValues &theme : m_userThemes) {
        if (theme.id == themeId) {
            if (values)
                *values = theme;
            return true;
        }
    }

    const ThemePreset *preset = findThemePreset(themeId);
    if (!preset)
        return false;
    if (values) {
        values->id = QString::fromLatin1(preset->id);
        values->name = QString::fromUtf8(preset->name);
        values->category = QString::fromLatin1(preset->category);
        values->dark = preset->dark;
        values->background = QString::fromLatin1(preset->background);
        values->foreground = QString::fromLatin1(preset->foreground);
        values->accent = QString::fromLatin1(preset->accent);
        values->panel = QString::fromLatin1(preset->panel);
        values->selection = QString::fromLatin1(preset->selection);
        values->selectionForeground = QString::fromLatin1(preset->selectionForeground);
        values->defaultWallpaper = preset->defaultWallpaper;
        values->user = false;
    }
    return true;
}

QString Backend::userThemesDirectory() const {
    const QString base = QStandardPaths::writableLocation(QStandardPaths::AppConfigLocation);
    return base.isEmpty() ? QStringLiteral("themes")
                          : QDir(base).filePath(QStringLiteral("themes"));
}

bool Backend::parseUserTheme(const QByteArray &contents, ThemeValues *theme) const {
    const QJsonDocument document = QJsonDocument::fromJson(contents);
    if (!document.isObject())
        return false;
    const QJsonObject object = document.object();

    ThemeValues parsed;
    parsed.id = object.value(QStringLiteral("id")).toString().trimmed();
    parsed.name = object.value(QStringLiteral("name")).toString().trimmed();
    parsed.category = object.value(QStringLiteral("category")).toString().trimmed().toLower();
    if (parsed.id.isEmpty() || parsed.name.isEmpty()
        || (parsed.category != QStringLiteral("dark") && parsed.category != QStringLiteral("light")
            && parsed.category != QStringLiteral("auto")))
        return false;

    parsed.dark = object.value(QStringLiteral("dark")).isBool()
        ? object.value(QStringLiteral("dark")).toBool()
        : parsed.category != QStringLiteral("light");

    // A colour the file omits falls back to the System preset; a colour it
    // sets must parse, or the whole file is rejected.
    const ThemePreset *system = findThemePreset(QStringLiteral("system"));
    if (!system)
        return false;
    const auto colour = [&object](const QString &key, const char *fallback, QString &target) {
        if (!object.contains(key)) {
            target = QString::fromLatin1(fallback);
            return true;
        }
        if (!object.value(key).isString())
            return false;
        const QString value = object.value(key).toString().trimmed();
        if (!QColor(value).isValid())
            return false;
        target = value;
        return true;
    };
    if (!colour(QStringLiteral("background"), system->background, parsed.background)
        || !colour(QStringLiteral("foreground"), system->foreground, parsed.foreground)
        || !colour(QStringLiteral("accent"), system->accent, parsed.accent)
        || !colour(QStringLiteral("panel"), system->panel, parsed.panel)
        || !colour(QStringLiteral("selection"), system->selection, parsed.selection)
        || !colour(QStringLiteral("selectionForeground"), system->selectionForeground,
                   parsed.selectionForeground))
        return false;

    // The deer backdrop has worn three names; "swirlBuck" is the most
    // specific, so it wins when a file sets more than one.
    const QStringList wallpaperKeys{QStringLiteral("defaultWallpaper"), QStringLiteral("wallpaper"),
                                    QStringLiteral("swirlBuck")};
    for (const QString &key : wallpaperKeys) {
        if (object.value(key).isBool())
            parsed.defaultWallpaper = object.value(key).toBool();
    }

    parsed.user = true;
    if (theme)
        *theme = parsed;
    return true;
}

void Backend::loadUserThemes() {
    QList<ThemeValues> loaded;
    const QDir directory(userThemesDirectory());
    const QStringList files =
        directory.entryList({QStringLiteral("*.json")}, QDir::Files, QDir::Name);
    for (const QString &fileName : files) {
        QFile file(directory.filePath(fileName));
        if (!file.open(QIODevice::ReadOnly))
            continue;
        ThemeValues theme;
        // Invalid files are skipped, so one bad theme cannot break the rest.
        // When two files carry the same id, the first by file name wins.
        if (!parseUserTheme(file.readAll(), &theme))
            continue;
        bool duplicate = false;
        for (const ThemeValues &existing : loaded) {
            if (existing.id == theme.id)
                duplicate = true;
        }
        if (!duplicate)
            loaded.append(theme);
    }

    m_userThemes = loaded;
    rebuildAvailableThemes();
}

void Backend::rebuildAvailableThemes() {
    QVariantList themes;
    const auto appendTheme = [&themes](const ThemeValues &theme) {
        QVariantMap item;
        item.insert(QStringLiteral("id"), theme.id);
        item.insert(QStringLiteral("name"), theme.name);
        item.insert(QStringLiteral("category"), theme.category);
        item.insert(QStringLiteral("dark"), theme.dark);
        item.insert(QStringLiteral("background"), theme.background);
        item.insert(QStringLiteral("foreground"), theme.foreground);
        item.insert(QStringLiteral("accent"), theme.accent);
        item.insert(QStringLiteral("panel"), theme.panel);
        item.insert(QStringLiteral("selection"), theme.selection);
        item.insert(QStringLiteral("selectionForeground"), theme.selectionForeground);
        item.insert(QStringLiteral("defaultWallpaper"), theme.defaultWallpaper);
        item.insert(QStringLiteral("wallpaper"), theme.defaultWallpaper);
        item.insert(QStringLiteral("swirlBuck"), theme.defaultWallpaper);
        item.insert(QStringLiteral("user"), theme.user);
        themes.append(item);
    };

    // Built-ins keep their order; a user theme with a built-in's id takes
    // that built-in's place, and the rest follow, sorted by name.
    QStringList replacedIds;
    for (const auto &preset : kThemePresets) {
        ThemeValues theme;
        themeValuesForId(QString::fromLatin1(preset.id), &theme);
        appendTheme(theme);
        if (theme.user)
            replacedIds.append(theme.id);
    }

    QList<ThemeValues> extras;
    for (const ThemeValues &theme : m_userThemes) {
        if (!replacedIds.contains(theme.id))
            extras.append(theme);
    }
    std::sort(extras.begin(), extras.end(), [](const ThemeValues &a, const ThemeValues &b) {
        const int byName = a.name.compare(b.name, Qt::CaseInsensitive);
        return byName != 0 ? byName < 0 : a.id < b.id;
    });
    for (const ThemeValues &theme : extras)
        appendTheme(theme);

    if (themes == m_availableThemes)
        return;
    m_availableThemes = themes;
    emit themesChanged();
}

void Backend::reloadThemes() {
    loadUserThemes();
    // Re-apply the current theme in case a file overrode it (or removed the
    // theme it named, which loadOmarchyTheme then falls back from).
    loadOmarchyTheme();
}

// A file name that is safe to write inside the themes directory: anything
// outside [A-Za-z0-9._-] becomes an underscore, and the name ends in .json.
static QString sanitisedThemeFileName(const QString &fileName, const QString &themeId) {
    const auto clean = [](const QString &value) {
        QString cleaned;
        for (const QChar ch : value) {
            const bool safe = ch.isLetterOrNumber() || ch == QLatin1Char('.')
                || ch == QLatin1Char('-') || ch == QLatin1Char('_');
            cleaned += safe ? ch : QLatin1Char('_');
        }
        while (cleaned.startsWith(QLatin1Char('.')))
            cleaned.remove(0, 1);
        return cleaned;
    };
    const auto withSuffix = [](QString name) {
        if (!name.endsWith(QStringLiteral(".json"), Qt::CaseInsensitive))
            name += QStringLiteral(".json");
        return name;
    };

    QString cleaned = withSuffix(clean(QFileInfo(fileName).fileName()));
    if (cleaned.size() <= 5)
        cleaned = withSuffix(clean(themeId));
    if (cleaned.size() <= 5)
        cleaned = QStringLiteral("theme.json");
    return cleaned;
}

bool Backend::importTheme(const QUrl &url) {
    const QString sourcePath = url.isLocalFile() ? url.toLocalFile() : QString();
    const QString displayName =
        sourcePath.isEmpty() ? url.toString() : QFileInfo(sourcePath).fileName();
    const QString failure = tr("Could not import theme %1.").arg(displayName);

    QFile source(sourcePath);
    if (sourcePath.isEmpty() || !source.open(QIODevice::ReadOnly)) {
        setStatus(failure);
        return false;
    }
    const QByteArray contents = source.readAll();
    source.close();

    // Validate before copying, so a bad file never reaches the directory.
    ThemeValues theme;
    if (!parseUserTheme(contents, &theme)) {
        setStatus(tr("Could not import theme %1: invalid theme file.").arg(displayName));
        return false;
    }

    const QString directoryPath = userThemesDirectory();
    if (!QDir().mkpath(directoryPath)) {
        setStatus(failure);
        return false;
    }
    const QString destinationPath =
        QDir(directoryPath).filePath(sanitisedThemeFileName(sourcePath, theme.id));

    // Importing a file that already lives in the themes directory needs no
    // copy; anything else is written through a QSaveFile so re-importing
    // over an existing theme replaces it whole.
    const QString canonicalSource = QFileInfo(sourcePath).canonicalFilePath();
    const QString canonicalDestination = QFileInfo(destinationPath).canonicalFilePath();
    if (canonicalSource.isEmpty() || canonicalSource != canonicalDestination) {
        QSaveFile destination(destinationPath);
        if (!destination.open(QIODevice::WriteOnly) || destination.write(contents) != contents.size()
            || !destination.commit()) {
            setStatus(failure);
            return false;
        }
    }

    reloadThemes();
    setThemeId(theme.id);
    setStatus(tr("Imported theme %1.").arg(theme.name));
    return true;
}

void Backend::setDesktopTextScale(qreal textScale) {
    if (qFuzzyCompare(m_desktopTextScale, textScale))
        return;

    m_desktopTextScale = textScale;
    emit textScaleChanged();
}

void Backend::increaseTextSize() {
    setTextZoom(steppedTextZoom(1));
}

void Backend::decreaseTextSize() {
    setTextZoom(steppedTextZoom(-1));
}

void Backend::resetTextSize() {
    setTextZoom(1.0);
}

// The neighbouring rung, starting from whichever rung the current zoom sits
// closest to; the ends of the ladder hold.
qreal Backend::steppedTextZoom(int direction) const {
    int closest = 0;
    for (int step = 1; step < textZoomStepCount; ++step) {
        if (qAbs(textZoomSteps[step] - m_textZoom) < qAbs(textZoomSteps[closest] - m_textZoom))
            closest = step;
    }

    return textZoomSteps[qBound(0, closest + direction, textZoomStepCount - 1)];
}

void Backend::setTextZoom(qreal zoom) {
    if (qFuzzyCompare(m_textZoom, zoom))
        return;

    m_textZoom = zoom;
    QSettings().setValue(textZoomSetting, zoom);
    emit textScaleChanged();
}

void Backend::attachDocument(QObject *textDocument) {
    auto *quickDocument = qobject_cast<QQuickTextDocument *>(textDocument);
    if (!quickDocument || !quickDocument->textDocument()) {
        setStatus(tr("Could not attach the Markdown renderer."));
        return;
    }

    if (m_document)
        disconnect(m_document, &QTextDocument::contentsChange, this, nullptr);
    if (m_highlighter)
        delete m_highlighter.data();

    // Qt Quick draws only the visible part of a long text, but turns that on
    // only for text set through TextEdit.text, never through its document.
    if (auto *editor = qobject_cast<QQuickItem *>(quickDocument->parent()))
        editor->setFlag(QQuickItem::ItemObservesViewport);

    m_document = quickDocument->textDocument();
    m_lastDocumentText = currentDocumentText();
    m_highlighter = new MarkdownHighlighter(m_document);
    m_highlighter->setTheme(m_darkMode, m_themeBackground, m_themeForeground, m_themeAccent,
                            m_themePanelBackground);
    m_highlighter->setCaret(m_caretPosition);

    connect(m_document, &QTextDocument::contentsChange, this,
            [this](int position, int, int charsAdded) {
                if (m_formattingTypography || m_loading)
                    return;
                m_lastChangePos = position;
                m_lastChangeAdded = charsAdded;
            });

    applyDocumentTypography();
    const bool recovered = restoreRecovery();
    if (m_pendingDocumentLoad) {
        const QString pendingText = m_pendingDocumentText;
        m_pendingDocumentText.clear();
        m_pendingDocumentLoad = false;
        // A recovered draft wins over a load stashed before attach. The
        // ordinary pre-attach open() cleared the snapshot first, so
        // recovery is a no-op there and the stashed text is the latest
        // intent.
        if (!recovered)
            loadDocumentText(pendingText);
    }
}

void Backend::openDialog() {
    emit openDialogRequested();
}

QString Backend::suggestedOpenDirectory() const {
    if (m_fileUrl.isLocalFile()) {
        const QString folder = QFileInfo(m_fileUrl.toLocalFile()).absolutePath();
        if (QDir(folder).exists())
            return folder;
    }

    const QString savedDirectory = QSettings().value(lastSaveDirectorySetting).toString();
    if (!savedDirectory.isEmpty() && QDir(savedDirectory).exists())
        return savedDirectory;

    const QString vaultDir = m_vault ? m_vault->vaultDir() : QString();
    if (!vaultDir.isEmpty() && QDir(vaultDir).exists())
        return vaultDir;

    return QDir::homePath();
}

void Backend::open(const QUrl &url) {
    if (!url.isLocalFile()) {
        setStatus(tr("Only local files can be opened."));
        return;
    }

    const QString targetName = QFileInfo(url.toLocalFile()).fileName();
    QFile file(url.toLocalFile());
    if (!file.open(QIODevice::ReadOnly)) {
        setStatus(tr("Could not open %1.").arg(targetName));
        return;
    }

    const QByteArray raw = file.readAll();
    if (file.error() != QFileDevice::NoError) {
        setStatus(tr("Could not open %1.").arg(targetName));
        return;
    }
    const DecodedFile decoded = decodeFileContents(raw);
    // Before attachDocument() the load is stashed and recovery has not run
    // yet; keep the snapshot so a recovered draft still wins over it on
    // attach instead of being deleted unseen.
    const bool documentAttached = m_document != nullptr;
    loadDocumentText(decoded.text);
    if (documentAttached)
        clearRecovery();
    setKnownFileContents(decoded.contents, decoded.text);
    setAutoSaveSuspended(false);
    setFileUrl(url);
    watchCurrentFile();
    setModified(false);
    // Emitted after the URL is committed so listeners restore this file's
    // caret and scroll, not the previous file's.
    emit fileOpened();
    if (decoded.savesUnchanged) {
        setStatus(tr("Opened %1").arg(fileName()));
    } else {
        // Saving writes UTF-8 with plain line endings, which would change
        // bytes this file holds. Leave that to an explicit save.
        suspendAutoSave(QStringLiteral("encoding"));
        setStatus(tr("Opened %1. Auto-save is off to keep its encoding and line endings.")
                      .arg(fileName()));
    }
}

void Backend::save() {
    if (!m_fileUrl.isValid() || m_fileUrl.isEmpty()) {
        saveAsDialog();
        return;
    }

    saveTo(m_fileUrl);
}

void Backend::saveAsDialog() {
    emit saveDialogRequested(suggestedSaveUrl());
}

void Backend::saveAs(const QUrl &url) {
    saveTo(url);
}

void Backend::discardRecovery() {
    clearRecovery();
    // Discarded changes must never reach the file, even if the open or close
    // that follows fails and leaves them in the editor. Opening a file or an
    // explicit save lifts this.
    suspendAutoSave(QStringLiteral("discarded"));
    // The dialog's Discard choice is followed by the open it was for, which
    // replaces this document outright. Arm one switch so that open (and a
    // tab or history activation standing in for it) is allowed to do so;
    // any further edit before the switch revokes the arm.
    m_discardArmedForSwitch = true;
}

// A file named on the command line need not exist yet: `notesmax new.md`
// starts a blank document that the first save writes to that path. Opening
// from the file picker or reloading still requires the file to be there.
void Backend::openOrStartFile(const QUrl &requestedUrl) {
    // A relative path names a file in the directory Notesmax was started
    // from; a recovery draft must not resolve it against another one later.
    const QFileInfo info(requestedUrl.toLocalFile());
    const QUrl url = requestedUrl.isLocalFile()
        ? QUrl::fromLocalFile(info.absoluteFilePath()) : requestedUrl;
    if (m_modified) {
        // A recovered draft fills this window; opening over it would lose it.
        setStatus(tr("Recovered unsaved changes; %1 was not opened.")
                      .arg(info.fileName()));
        return;
    }
    if (!url.isLocalFile() || info.exists() || !info.absoluteDir().exists()) {
        open(url);
        return;
    }

    loadDocumentText(QString());
    clearRecovery();
    // Nothing has been read, so no text counts as saved, and auto-save holds
    // off until an explicit save creates the file (see autoSave()).
    clearKnownFileContents();
    m_mergeBaseText.clear();
    m_hasMergeBaseText = false;
    setFileUrl(url);
    watchCurrentFile();
    setModified(false);
    setStatus(tr("New file %1").arg(fileName()));
}

QUrl Backend::normalizedLocalFileUrl(const QUrl &url) {
    if (!url.isLocalFile())
        return url;
    const QFileInfo info(url.toLocalFile());
    return QUrl::fromLocalFile(QDir::cleanPath(info.absoluteFilePath()));
}

void Backend::loadTabs() {
    QSettings settings;
    const QStringList saved = settings.value(openTabsSetting).toStringList();
    for (const QString &entry : saved) {
        const QUrl url = normalizedLocalFileUrl(QUrl(entry));
        if (url.isLocalFile() && tabIndexForUrl(url) < 0)
            m_openTabs.append(url);
    }
    if (m_openTabs.isEmpty()) {
        m_activeTabIndex = -1;
        return;
    }
    bool ok = false;
    const int savedIndex = settings.value(activeTabIndexSetting, 0).toInt(&ok);
    m_activeTabIndex = qBound(0, ok ? savedIndex : 0, m_openTabs.size() - 1);
}

void Backend::persistTabs() const {
    QStringList urls;
    for (const QUrl &url : m_openTabs)
        urls.append(url.toString());
    QSettings settings;
    settings.setValue(openTabsSetting, urls);
    settings.setValue(activeTabIndexSetting, m_activeTabIndex);
}

int Backend::tabIndexForUrl(const QUrl &url) const {
    if (!url.isLocalFile())
        return -1;
    const QString wanted = normalizedLocalFileUrl(url).toLocalFile();
    for (int i = 0; i < m_openTabs.size(); ++i) {
        if (normalizedLocalFileUrl(m_openTabs.at(i)).toLocalFile() == wanted)
            return i;
    }
    return -1;
}

// A local file that becomes current joins the tab list (or reactivates its
// tab), whichever existing flow opened it: the file picker, the sidebar and
// a command-line file all land here through setFileUrl. Untitled documents
// have no tab and leave the list alone.
void Backend::syncTabWithCurrentFile(const QUrl &url) {
    if (!url.isLocalFile())
        return;
    const QUrl normalized = normalizedLocalFileUrl(url);
    const int index = tabIndexForUrl(normalized);
    if (index >= 0) {
        if (index != m_activeTabIndex) {
            m_activeTabIndex = index;
            persistTabs();
            emit tabsChanged();
        }
        return;
    }
    m_openTabs.append(normalized);
    m_activeTabIndex = m_openTabs.size() - 1;
    persistTabs();
    emit tabsChanged();
}

static QString tabTitleForFileName(const QString &fileName) {
    return fileName.endsWith(QStringLiteral(".md"), Qt::CaseInsensitive)
        ? fileName.left(fileName.size() - 3)
        : fileName;
}

QVariantList Backend::openTabs() const {
    QVariantList tabs;
    const QString vaultDir = m_vault ? m_vault->vaultDir() : QString();
    for (const QUrl &url : m_openTabs) {
        const QString localPath = url.toLocalFile();
        const QFileInfo info(localPath);
        QString path = localPath;
        if (!vaultDir.isEmpty()) {
            const QString relative = QDir(vaultDir).relativeFilePath(localPath);
            if (!relative.startsWith(QStringLiteral("..")))
                path = relative;
        }
        tabs.append(QVariantMap{
            {QStringLiteral("url"), url.toString()},
            {QStringLiteral("fileUrl"), url.toString()},
            {QStringLiteral("path"), path},
            {QStringLiteral("title"), tabTitleForFileName(info.fileName())},
            {QStringLiteral("name"), info.fileName()},
        });
    }
    return tabs;
}

// Whether the document may be replaced by a tab or history switch. This is
// the guard openOrStartFile applies to a recovered draft, widened only where
// the app already promises not to lose text: a discard the writer just chose
// (discardRecovery) replaces the document, and a document auto-save would
// happily write is saved first. Anything else (an untitled draft, a suspended
// auto-save) refuses and says why, so switching never silently drops text.
bool Backend::canSwitchAwayFromCurrentDocument() {
    if (!m_modified) {
        m_discardArmedForSwitch = false;
        return true;
    }
    if (m_discardArmedForSwitch) {
        m_discardArmedForSwitch = false;
        return true;
    }
    if (m_fileUrl.isLocalFile() && m_hasKnownFileContents && !m_autoSaveSuspended
            && !m_autoSaveHeld && diskMatchesKnownContents()) {
        saveTo(m_fileUrl);
        return !m_modified;
    }
    setStatus(tr("Save or discard your changes before switching files."));
    return false;
}

void Backend::openInTab(const QUrl &url) {
    if (!url.isLocalFile()) {
        setStatus(tr("Only local files can be opened."));
        return;
    }
    const QUrl normalized = normalizedLocalFileUrl(url);
    const int index = tabIndexForUrl(normalized);
    if (index >= 0) {
        activateTab(index);
        return;
    }
    if (m_fileUrl.isLocalFile() && normalizedLocalFileUrl(m_fileUrl) == normalized) {
        syncTabWithCurrentFile(normalized);
        return;
    }
    if (!canSwitchAwayFromCurrentDocument())
        return;
    // setFileUrl adds the tab only when the open succeeds, so a file that
    // cannot be opened leaves no orphan tab behind.
    open(normalized);
}

void Backend::activateTab(int index) {
    if (index < 0 || index >= m_openTabs.size())
        return;
    const QUrl url = m_openTabs.at(index);
    if (m_fileUrl.isLocalFile() && normalizedLocalFileUrl(m_fileUrl) == normalizedLocalFileUrl(url)) {
        if (index != m_activeTabIndex) {
            m_activeTabIndex = index;
            persistTabs();
            emit tabsChanged();
        }
        return;
    }
    if (!canSwitchAwayFromCurrentDocument())
        return;
    open(url);
}

void Backend::closeTab(int index) {
    if (index < 0 || index >= m_openTabs.size())
        return;
    const QUrl closing = m_openTabs.at(index);
    const bool isCurrent = m_fileUrl.isLocalFile()
        && normalizedLocalFileUrl(m_fileUrl) == normalizedLocalFileUrl(closing);

    const auto removeTab = [this](int at) {
        m_openTabs.removeAt(at);
        if (at < m_activeTabIndex) {
            m_activeTabIndex -= 1;
        } else if (at == m_activeTabIndex) {
            m_activeTabIndex = qMin(at, m_openTabs.size() - 1);
        }
        persistTabs();
        emit tabsChanged();
    };

    // Closing a background tab never touches the document, edited or not.
    if (!isCurrent) {
        removeTab(index);
        return;
    }

    if (!canSwitchAwayFromCurrentDocument())
        return;

    // Switch before removing, so a neighbour that fails to open leaves both
    // the document and the tab list as they were.
    int neighbour = -1;
    if (index + 1 < m_openTabs.size())
        neighbour = index + 1;
    else if (index > 0)
        neighbour = index - 1;
    if (neighbour >= 0) {
        const QUrl neighbourUrl = m_openTabs.at(neighbour);
        open(neighbourUrl);
        if (m_fileUrl != neighbourUrl)
            return;
        removeTab(index);
        return;
    }

    // The last tab: the same blank untitled document openOrStartFile starts
    // for a not-yet-written command-line file.
    loadDocumentText(QString());
    clearRecovery();
    clearKnownFileContents();
    m_mergeBaseText.clear();
    m_hasMergeBaseText = false;
    setFileUrl(QUrl());
    watchCurrentFile();
    setModified(false);
    setStatus(tr("New file %1").arg(fileName()));
    removeTab(index);
}

void Backend::activateNextTab() {
    if (m_openTabs.isEmpty())
        return;
    const int next = m_activeTabIndex < 0 ? 0 : (m_activeTabIndex + 1) % m_openTabs.size();
    activateTab(next);
}

void Backend::activatePreviousTab() {
    if (m_openTabs.isEmpty())
        return;
    const int next = m_activeTabIndex < 0 ? m_openTabs.size() - 1
        : (m_activeTabIndex + m_openTabs.size() - 1) % m_openTabs.size();
    activateTab(next);
}

// One history step through the ordinary open path. The stacks move only after
// the target is actually current, so a file deleted since it was visited
// keeps the history intact and a failed step changes nothing.
void Backend::navigateHistory(bool backward) {
    QList<QUrl> &from = backward ? m_backStack : m_forwardStack;
    const bool couldGoBack = canGoBack();
    const bool couldGoForward = canGoForward();
    while (!from.isEmpty() && from.last() == m_fileUrl)
        from.removeLast();
    if (from.isEmpty()) {
        if (canGoBack() != couldGoBack || canGoForward() != couldGoForward)
            emit historyChanged();
        return;
    }
    if (!canSwitchAwayFromCurrentDocument())
        return;

    const QUrl target = from.last();
    const QUrl current = m_fileUrl;
    m_historyNavigating = true;
    open(target);
    m_historyNavigating = false;
    if (m_fileUrl != target)
        return;

    from.removeLast();
    QList<QUrl> &to = backward ? m_forwardStack : m_backStack;
    if (current.isValid() && !current.isEmpty() && current != target) {
        if (to.isEmpty() || to.last() != current) {
            to.append(current);
            while (to.size() > maxHistoryEntries)
                to.removeFirst();
        }
    }
    if (canGoBack() != couldGoBack || canGoForward() != couldGoForward)
        emit historyChanged();
}

void Backend::goBack() {
    navigateHistory(true);
}

void Backend::goForward() {
    navigateHistory(false);
}

void Backend::reloadFromDisk() {
    if (m_fileUrl.isLocalFile())
        open(m_fileUrl);
}

void Backend::keepExternalVersion() {
    QFile file(m_fileUrl.toLocalFile());
    if (file.open(QIODevice::ReadOnly)) {
        const DecodedFile decoded = decodeFileContents(file.readAll());
        setKnownFileContents(decoded.contents, decoded.text);
        // Keeping our text over an edited file is a deliberate choice to
        // overwrite it, so auto-save may resume, unless saving would change
        // the file's encoding or line endings. A removed file stays removed
        // until the writer saves it again.
        setAutoSaveSuspended(!decoded.savesUnchanged,
                             !decoded.savesUnchanged ? QStringLiteral("encoding") : QString());
    } else {
        clearKnownFileContents();
    }
    setModified(true);
    scheduleRecovery();
    scheduleAutoSave();
    watchCurrentFile();
    setStatus(tr("Kept your version"));
}

// A conservative line-based three-way merge. Lines both sides kept from the
// base (or changed identically) merge cleanly; a region both sides changed
// differently is emitted between conflict markers for the writer to resolve.
// Without a base, or for a document too large for a line diff, the two whole
// versions are emitted that way instead of guessing.
QString Backend::mergeExternalText(const QString &base, bool hasBase, const QString &mine,
                                   const QString &theirs) const {
    if (mine == theirs)
        return mine;

    const QString yourVersion = tr("Your version");
    const QString externalVersion = tr("External version");
    const auto splitLines = [](const QString &text) {
        return text.split(QLatin1Char('\n'));
    };

    QStringList merged;
    const auto appendConflict = [&](const QStringList &mineLines, const QStringList &theirsLines) {
        merged.append(QStringLiteral("<<<<<<< ") + yourVersion);
        merged += mineLines;
        merged.append(QStringLiteral("======="));
        merged += theirsLines;
        merged.append(QStringLiteral(">>>>>>> ") + externalVersion);
    };

    const QStringList mineLines = splitLines(mine);
    const QStringList theirsLines = splitLines(theirs);
    if (!hasBase) {
        appendConflict(mineLines, theirsLines);
        return merged.join(QLatin1Char('\n'));
    }

    const QStringList baseLines = splitLines(base);
    constexpr qint64 maxDiffCells = 4000000;
    const auto tooLargeForDiff = [maxDiffCells](int baseCount, int otherCount) {
        return (qint64(baseCount) + 1) * (qint64(otherCount) + 1) > maxDiffCells;
    };
    if (tooLargeForDiff(baseLines.size(), mineLines.size())
        || tooLargeForDiff(baseLines.size(), theirsLines.size())) {
        appendConflict(mineLines, theirsLines);
        return merged.join(QLatin1Char('\n'));
    }

    // For each base line, where it landed in the other version (-1 when the
    // other side dropped or rewrote it), from a longest-common-subsequence
    // alignment of the two line lists.
    const auto lcsMatches = [](const QStringList &baseList, const QStringList &otherList) {
        QVector<int> matches(baseList.size(), -1);
        const int rows = baseList.size();
        const int cols = otherList.size();
        const int stride = cols + 1;
        QVector<int> lengths((rows + 1) * stride, 0);
        for (int row = rows - 1; row >= 0; --row) {
            for (int col = cols - 1; col >= 0; --col) {
                const int index = row * stride + col;
                lengths[index] = baseList.at(row) == otherList.at(col)
                    ? lengths[index + stride + 1] + 1
                    : qMax(lengths[index + stride], lengths[index + 1]);
            }
        }
        int row = 0;
        int col = 0;
        while (row < rows && col < cols) {
            if (baseList.at(row) == otherList.at(col)) {
                matches[row] = col;
                ++row;
                ++col;
            } else if (lengths[(row + 1) * stride + col] >= lengths[row * stride + col + 1]) {
                ++row;
            } else {
                ++col;
            }
        }
        return matches;
    };

    const QVector<int> mineMatches = lcsMatches(baseLines, mineLines);
    const QVector<int> theirsMatches = lcsMatches(baseLines, theirsLines);

    int basePos = 0;
    int minePos = 0;
    int theirsPos = 0;
    const auto resolveRegion = [&](int baseEnd, int mineEnd, int theirsEnd) {
        const QStringList baseSegment = baseLines.mid(basePos, qMax(0, baseEnd - basePos));
        const QStringList mineSegment = mineLines.mid(minePos, qMax(0, mineEnd - minePos));
        const QStringList theirsSegment =
            theirsLines.mid(theirsPos, qMax(0, theirsEnd - theirsPos));
        if (mineSegment == theirsSegment) {
            merged += mineSegment;
        } else if (mineSegment == baseSegment) {
            merged += theirsSegment;
        } else if (theirsSegment == baseSegment) {
            merged += mineSegment;
        } else {
            appendConflict(mineSegment, theirsSegment);
        }
    };

    // A line kept by both sides anchors the regions on either side of it.
    for (int line = 0; line < baseLines.size(); ++line) {
        if (mineMatches.at(line) < 0 || theirsMatches.at(line) < 0)
            continue;
        resolveRegion(line, mineMatches.at(line), theirsMatches.at(line));
        merged.append(baseLines.at(line));
        basePos = line + 1;
        minePos = mineMatches.at(line) + 1;
        theirsPos = theirsMatches.at(line) + 1;
    }
    resolveRegion(baseLines.size(), mineLines.size(), theirsLines.size());
    return merged.join(QLatin1Char('\n'));
}

void Backend::applyExternalMerged() {
    if (!m_document) {
        setStatus(tr("Could not attach the Markdown renderer."));
        return;
    }
    const QString failure = tr("Could not merge changes into %1.").arg(fileName());
    if (!m_fileUrl.isLocalFile()) {
        setStatus(failure);
        return;
    }

    QFile file(m_fileUrl.toLocalFile());
    if (!file.open(QIODevice::ReadOnly)) {
        setStatus(failure);
        return;
    }
    const DecodedFile decoded = decodeFileContents(file.readAll());
    if (file.error() != QFileDevice::NoError) {
        setStatus(failure);
        return;
    }
    file.close();

    // The base is what both versions started from: the known contents while
    // they are still known, else the copy kept when they were cleared.
    bool hasBase = false;
    QString base;
    if (m_hasKnownFileContents) {
        base = m_lastKnownFileText;
        hasBase = true;
    } else if (m_hasMergeBaseText) {
        base = m_mergeBaseText;
        hasBase = true;
    }
    const QString merged = mergeExternalText(base, hasBase, currentDocumentText(), decoded.text);
    const bool hasConflicts = merged.startsWith(QStringLiteral("<<<<<<< "))
        || merged.contains(QStringLiteral("\n<<<<<<< "));

    // Adopt the disk version as the baseline, as keepExternalVersion does,
    // so the guarded save below may replace it with the merged text. Saving
    // also clears the kept merge base.
    setKnownFileContents(decoded.contents, decoded.text);
    loadDocumentText(merged);
    setModified(true);
    scheduleRecovery();
    setAutoSaveSuspended(false);
    saveTo(m_fileUrl);
    if (!m_modified && hasConflicts)
        setStatus(tr("Saved %1 with conflicts to resolve.").arg(fileName()));
}

// A copy of the version on disk, beside the file itself and under a name
// that does not replace anything already there. The editor, its modified
// state and the suspended auto-save are left exactly as they were: picking
// a version is still the writer's next choice.
void Backend::saveExternalCopy() {
    const QString failure = tr("Could not save a copy of %1.").arg(fileName());
    if (!m_fileUrl.isLocalFile()) {
        setStatus(failure);
        return;
    }

    QFile file(m_fileUrl.toLocalFile());
    if (!file.open(QIODevice::ReadOnly)) {
        setStatus(failure);
        return;
    }
    const QByteArray contents = file.readAll();
    if (file.error() != QFileDevice::NoError) {
        setStatus(failure);
        return;
    }
    file.close();

    const QFileInfo info(m_fileUrl.toLocalFile());
    const QString stem =
        info.completeBaseName().isEmpty() ? info.fileName() : info.completeBaseName();
    QString copyPath;
    for (int number = 1;; ++number) {
        QString name = number == 1
            ? QStringLiteral("%1 (external copy)").arg(stem)
            : QStringLiteral("%1 (external copy %2)").arg(stem).arg(number);
        if (!info.suffix().isEmpty())
            name += QLatin1Char('.') + info.suffix();
        copyPath = QDir(info.absolutePath()).filePath(name);
        if (!QFileInfo::exists(copyPath))
            break;
    }

    QSaveFile copy(copyPath);
    copy.setDirectWriteFallback(true);
    if (!copy.open(QIODevice::WriteOnly) || copy.write(contents) != contents.size()
        || !copy.commit()) {
        setStatus(failure);
        return;
    }
    setStatus(tr("Saved a copy of %1 as %2.").arg(fileName(), QFileInfo(copyPath).fileName()));
}

QFont Backend::printFont(const QFont &editorFont, qreal screenDpi) {
    // The editor sizes its font in pixels, which a printer takes as device dots.
    // Convert to points at the screen's DPI so the page matches the editor.
    QFont font = editorFont;
    if (font.pixelSize() <= 0)
        return font;

    const qreal dpi = screenDpi > 0.0 ? screenDpi : 96.0;
    font.setPointSizeF(font.pixelSize() * 72.0 / dpi);
    return font;
}

void Backend::printDocument() {
    if (!m_document) {
        setStatus(tr("There is no document to print."));
        return;
    }

    QPrinter printer(QPrinter::HighResolution);
    QPrintDialog dialog(&printer);
    dialog.setWindowTitle(tr("Print %1").arg(fileName()));
    dialog.winId();
    if (dialog.windowHandle() && m_parentWindow)
        dialog.windowHandle()->setTransientParent(m_parentWindow);

    if (dialog.exec() == QDialog::Accepted) {
        QTextDocument rendered;
        const QScreen *screen = m_parentWindow ? m_parentWindow->screen()
                                               : QGuiApplication::primaryScreen();
        rendered.setDefaultFont(printFont(m_document->defaultFont(),
                                          screen ? screen->logicalDotsPerInchY() : 0.0));
        rendered.setMarkdown(currentDocumentText());
        rendered.print(&printer);
    }
}

void Backend::newWindow() {
    const bool started = QProcess::startDetached(QCoreApplication::applicationFilePath(),
                                                 QStringList());
    if (!started)
        setStatus(tr("Could not open a new window."));
}

void Backend::copyAsHtml() {
    QTextDocument rendered;
    rendered.setMarkdown(currentDocumentText());

    // Drop Qt's fixed fonts and margins from the body and blocks, so the pasted
    // text takes on the destination's own typeface and paragraph spacing.
    QString html = rendered.toHtml();
    static const QRegularExpression blockStyle(
        QStringLiteral("<(body|p|h[1-6]|ul|ol|li)\\s+style=\"[^\"]*\""));
    html.replace(blockStyle, QStringLiteral("<\\1"));

    auto *mimeData = new QMimeData;
    mimeData->setHtml(html);
    mimeData->setText(rendered.toPlainText());
    QGuiApplication::clipboard()->setMimeData(mimeData);
    setStatus(tr("Copied as HTML."));
}

void Backend::copyTextToClipboard(const QString &text) {
    if (QGuiApplication::clipboard())
        QGuiApplication::clipboard()->setText(text);
    setStatus(tr("Copied."));
}

QString Backend::clipboardUrl() const {
    const QClipboard *clipboard = QGuiApplication::clipboard();
    if (!clipboard)
        return {};

    const QMimeData *mimeData = clipboard->mimeData();
    if (!mimeData)
        return {};

    if (mimeData->hasUrls()) {
        const QList<QUrl> urls = mimeData->urls();
        for (const QUrl &url : urls) {
            const QString normalized = normalizedLinkUrl(url.toString());
            if (!normalized.isEmpty())
                return normalized;
        }
    }

    if (!mimeData->hasText())
        return {};

    return normalizedLinkUrl(mimeData->text());
}

QString Backend::clipboardText() const {
    const QClipboard *clipboard = QGuiApplication::clipboard();
    if (!clipboard)
        return {};

    const QMimeData *mimeData = clipboard->mimeData();
    return mimeData && mimeData->hasText() ? mimeData->text() : QString();
}

bool Backend::editorTextChanged() {
    if (m_loading || m_formattingTypography)
        return false;

    const QString text = currentDocumentText();
    if (text == m_lastDocumentText)
        return false;
    m_lastDocumentText = text;
    // Editing again means the next switch is a new decision, not the
    // discard the writer already chose.
    m_discardArmedForSwitch = false;

    reapplyTypographyToChange();

    scheduleWordCount();

    const QString &baseline = m_lastKnownFileText;
    // An empty baseline means a pristine untitled document, but only when there
    // is no file behind it. Once there is one, an unknown baseline is unknown
    // rather than empty, and emptying the editor is a change like any other.
    const bool baselineKnown = m_hasKnownFileContents
        || !m_fileUrl.isValid() || m_fileUrl.isEmpty();

    if (baselineKnown && text == baseline) {
        setModified(false);
        clearRecovery();
        if (m_hasKnownFileContents)
            setStatus(tr("Saved %1").arg(fileName()));
        else
            setStatus(QString());
    } else {
        setModified(true);
        setStatus(QString());
        scheduleRecovery();
        scheduleAutoSave();
    }

    return true;
}

void Backend::setCaretPosition(int position) {
    m_caretPosition = position;
    if (m_highlighter)
        m_highlighter->setCaret(position);
}

// The emphasis span of the marker's kind that the caret sits in or against,
// in document positions, so a toggle with nothing selected can act on it.
QVariantMap Backend::emphasisSpanAt(int position, const QString &marker) const {
    if (!m_document)
        return {};

    const int clamped = qBound(0, position, m_document->characterCount() - 1);
    const QTextBlock block = m_document->findBlock(clamped);
    if (!block.isValid() || block.userState() >= MarkdownHighlighter::InsideFence
            || block.previous().userState() >= MarkdownHighlighter::InsideFence)
        return {};

    using Kind = MarkdownHighlighter::InlineKind;
    const Kind kind = marker == QStringLiteral("**") ? Kind::Bold
        : marker == QStringLiteral("~~")              ? Kind::Strikethrough
                                                      : Kind::Italic;
    const int offset = clamped - block.position();
    const QList<MarkdownHighlighter::InlineMarkup> markup =
        MarkdownHighlighter::inlineMarkup(block.text());
    for (const auto &item : markup) {
        const int start = item.markers[0].start;
        const int end = item.markers[1].start + item.markers[1].length;
        if (item.kind != kind || offset < start || offset > end)
            continue;
        // The visible text ends before the chain of nested emphasis closing
        // with it, as the italic "*" inside "***word***".
        const int contentEnd = item.content.start + item.content.length;
        int textEnd = contentEnd;
        for (bool moved = true; moved;) {
            moved = false;
            for (const auto &nested : markup) {
                const auto &closing = nested.markers[1];
                if (closing.start >= item.content.start && closing.length > 0
                        && closing.start + closing.length == textEnd) {
                    textEnd = closing.start;
                    moved = true;
                }
            }
        }
        const int base = block.position();
        return {{QStringLiteral("start"), base + start},
                {QStringLiteral("end"), base + end},
                {QStringLiteral("contentStart"), base + item.content.start},
                {QStringLiteral("contentEnd"), base + contentEnd},
                {QStringLiteral("textEnd"), base + textEnd}};
    }
    return {};
}

QString Backend::linkUrlAt(int position) const {
    if (!m_document)
        return {};

    const int clamped = qBound(0, position, m_document->characterCount() - 1);
    const QTextBlock block = m_document->findBlock(clamped);
    if (!block.isValid())
        return {};

    // Fenced code is literal, so nothing in it is a link.
    if (block.userState() >= MarkdownHighlighter::InsideFence
            || block.previous().userState() >= MarkdownHighlighter::InsideFence)
        return {};

    return MarkdownHighlighter::linkUrlAt(block.text(), clamped - block.position());
}

int Backend::cursorPositionStep(int position, int direction) const
{
    if (!m_document || direction == 0)
        return position;

    const int documentLength = m_document->characterCount() - 1;
    position = qBound(0, position, documentLength);

    if (direction > 0) {
        if (position >= documentLength)
            return documentLength;
    } else if (position <= 0) {
        return 0;
    }

    const QTextBlock block = m_document->findBlock(position);
    if (!block.isValid())
        return position;

    const int blockStart = block.position();
    const int blockTextLength = block.text().size();
    // A block's text excludes its paragraph separator, so this is the last
    // cursor position inside the block, just before the separator.
    const int blockEnd = blockStart + blockTextLength;

    if (direction > 0) {
        // The separator is the next valid cursor position past a block; the
        // layout only knows the block's own characters.
        if (position >= blockEnd)
            return position + 1;
    } else if (position <= blockStart) {
        return position - 1;
    }

    // A fresh layout over the block's own text is always in sync with the
    // document, unlike the document's display layout, whose text() cannot be
    // checked for staleness. Building lines is unnecessary for cursor
    // stepping and dominates the cost, so the layout is left unformatted.
    // QTextLayout steps by whole grapheme clusters, so surrogate pairs, skin
    // tone modifiers and ZWJ sequences are crossed in a single move.
    QTextLayout layout(block.text());
    const int local = position - blockStart;
    const int stepped = direction > 0
        ? layout.nextCursorPosition(local, QTextLayout::SkipCharacters)
        : layout.previousCursorPosition(local, QTextLayout::SkipCharacters);
    return blockStart + qBound(0, stepped, blockTextLength);
}

void Backend::setSearchHighlight(const QString &query, int currentMatchStart) {
    if (m_highlighter)
        m_highlighter->setSearch(query, currentMatchStart);
}

// Found by the highlighter's own matcher, so the offsets agree with what it
// paints, diacritics and all.
QVariantList Backend::searchMatches(const QString &query) const {
    QVariantList matches;
    if (query.isEmpty())
        return matches;
    // Matches touching hidden (off-caret marker) spans are excluded so the
    // count/navigation never lands on invisible characters.
    const QList<int> starts = m_highlighter
        ? m_highlighter->visibleSearchMatches(query)
        : MarkdownHighlighter::findMatches(currentDocumentText(), query);
    for (const int start : starts)
        matches.append(start);
    return matches;
}

// One edit command, so a single undo takes the whole replacement back.
void Backend::replaceRange(int start, int end, const QString &text) {
    if (!m_document)
        return;
    const int last = m_document->characterCount() - 1;
    QTextCursor cursor(m_document);
    cursor.beginEditBlock();
    cursor.setPosition(qBound(0, start, last));
    cursor.setPosition(qBound(0, end, last), QTextCursor::KeepAnchor);
    cursor.insertText(text);
    cursor.endEditBlock();
}

// Replaces every match in one edit block, touching only the matched ranges so
// untouched blocks keep their layout and a single undo reverts them all.
void Backend::replaceAll(const QString &query, const QString &replacement) {
    if (!m_document || query.isEmpty())
        return;
    const QList<int> matches = m_highlighter
        ? m_highlighter->visibleSearchMatches(query)
        : MarkdownHighlighter::findMatches(currentDocumentText(), query);
    if (matches.isEmpty())
        return;

    QString normalized = replacement;
    normalized.replace(QStringLiteral("\r\n"), QStringLiteral("\n"));
    normalized.replace(QLatin1Char('\r'), QLatin1Char('\n'));

    const int queryLength = query.length();
    const int last = m_document->characterCount() - 1;
    QTextCursor cursor(m_document);
    cursor.beginEditBlock();
    for (qsizetype i = matches.size() - 1; i >= 0; --i) {
        const int start = qBound(0, matches.at(i), last);
        const int end = qBound(start, start + queryLength, last);
        cursor.setPosition(start);
        cursor.setPosition(end, QTextCursor::KeepAnchor);
        cursor.insertText(normalized);
    }
    cursor.endEditBlock();
}

// A block's state says what follows its line, so a fence line itself is only
// code on its inner side: past an opening fence's backticks or tildes, or anywhere
// before the end of a closing one.
bool Backend::insideFence(int position) const {
    if (!m_document)
        return false;
    const int clamped = qBound(0, position, m_document->characterCount() - 1);
    const QTextBlock block = m_document->findBlock(clamped);
    if (!block.isValid())
        return false;
    const bool opensOrContinues = block.userState() >= MarkdownHighlighter::InsideFence;
    const bool afterOpening = block.previous().userState() >= MarkdownHighlighter::InsideFence;
    const int offset = clamped - block.position();
    if (opensOrContinues && !afterOpening) {
        const int fence = block.userState() - MarkdownHighlighter::InsideFence;
        const int length = fence / 2 + 3;
        const QChar marker = fence % 2 ? QLatin1Char('~') : QLatin1Char('`');
        return offset >= block.text().indexOf(marker) + length;
    }
    if (afterOpening && !opensOrContinues)
        return offset < block.text().length();
    return opensOrContinues;
}

QVariantMap Backend::windowGeometry() const {
    QSettings settings;
    const int width = settings.value(QStringLiteral("window/width"), 1280).toInt();
    const int height = settings.value(QStringLiteral("window/height"), 820).toInt();
    return {{QStringLiteral("x"), settings.value(QStringLiteral("window/x"), -1)},
            {QStringLiteral("y"), settings.value(QStringLiteral("window/y"), -1)},
            {QStringLiteral("width"), width > 0 ? width : 1280},
            {QStringLiteral("height"), height > 0 ? height : 820},
            {QStringLiteral("maximized"), settings.value(QStringLiteral("window/maximized"), false)}};
}

void Backend::saveWindowGeometry(int x, int y, int width, int height, bool maximized) {
    QSettings settings;
    if (!maximized) {
        settings.setValue(QStringLiteral("window/x"), x);
        settings.setValue(QStringLiteral("window/y"), y);
        settings.setValue(QStringLiteral("window/width"), width);
        settings.setValue(QStringLiteral("window/height"), height);
    }
    settings.setValue(QStringLiteral("window/maximized"), maximized);
}

QString Backend::defaultEditorFont() {
    return QStringLiteral("IBM Plex Mono");
}

void Backend::setEditorFont(const QString &family) {
    if (family.isEmpty() || family == m_editorFont)
        return;

    m_editorFont = family;
    QSettings().setValue(editorFontSetting, family);
    emit editorFontChanged();
}

QStringList Backend::availableFonts() const {
    // Leave out icon, emoji, and other symbol fonts, along with anything that
    // cannot set the Latin text the editor is written in.
    QStringList families;
    for (const QString &family : QFontDatabase::families(QFontDatabase::Latin)) {
        if (QFontDatabase::isPrivateFamily(family)
                || QFontDatabase::writingSystems(family).contains(QFontDatabase::Symbol))
            continue;
        families.append(family);
    }
    return selectableFontFamilies(families);
}

QStringList Backend::selectableFontFamilies(const QStringList &families) {
    QStringList selectable;
    static const QRegularExpression foundrySuffix(QStringLiteral("\\s*\\[[^\\]]*\\]$"));
    for (QString family : families) {
        // The same family from two foundries is listed as "Name [Foundry]".
        family.remove(foundrySuffix);
        if (family.startsWith(QStringLiteral("Noto ")) && !keptNotoFamilies.contains(family))
            continue;
        if (genericFontAliases.contains(family, Qt::CaseInsensitive)
                || family.contains(symbolFontName))
            continue;
        if (family == defaultEditorFont() || selectable.contains(family, Qt::CaseInsensitive))
            continue;
        selectable.append(family);
    }
    std::sort(selectable.begin(), selectable.end(), [](const QString &a, const QString &b) {
        return a.compare(b, Qt::CaseInsensitive) < 0;
    });
    selectable.prepend(defaultEditorFont());
    return selectable;
}

void Backend::documentFontChanged() {
    if (m_highlighter)
        m_highlighter->refreshFont();
}

void Backend::loadDocumentText(const QString &text) {
    if (!m_document) {
        // No document to load into yet (a load can arrive before
        // attachDocument): stash the text for replay on attach instead of
        // dropping it while the caller files the still-blank editor under
        // the opened path with auto-save armed.
        m_pendingDocumentText = text;
        m_pendingDocumentLoad = true;
        return;
    }

    // Inserting under the line height already set styles the text once, where
    // setPlainText and a typography pass after it would restyle it twice.
    if (m_highlighter)
        m_highlighter->clearCurrentMatch();
    m_loading = true;
    const bool undoEnabled = m_document->isUndoRedoEnabled();
    m_document->setUndoRedoEnabled(false);
    QTextCursor cursor(m_document);
    cursor.beginEditBlock();
    cursor.select(QTextCursor::Document);
    cursor.removeSelectedText();
    cursor.setBlockFormat(lineHeightFormat());
    cursor.insertText(text);
    cursor.endEditBlock();
    m_document->setUndoRedoEnabled(undoEnabled);
    m_lastDocumentText = text;
    m_loading = false;

    m_wordCountTimer.stop();
    m_wordCountStale = true;
    m_wordCountAgain = false;
    setWordCount(countWords(text));
}

void Backend::setFileUrl(const QUrl &url) {
    if (m_fileUrl == url)
        return;

    const QUrl previous = m_fileUrl;
    const bool couldGoBack = canGoBack();
    const bool couldGoForward = canGoForward();
    m_fileUrl = url;
    emit fileUrlChanged();
    m_discardArmedForSwitch = false;

    // Every existing flow that changes the file (open, a new command-line
    // file, save-as, a restored draft) funnels through here, so history and
    // tabs stay in step without each flow knowing about them. A goBack or
    // goForward load sets m_historyNavigating and manages the stacks itself.
    if (!m_historyNavigating && previous.isValid() && !previous.isEmpty()) {
        if (m_backStack.isEmpty() || m_backStack.last() != previous) {
            m_backStack.append(previous);
            while (m_backStack.size() > maxHistoryEntries)
                m_backStack.removeFirst();
        }
        m_forwardStack.clear();
    }
    if (canGoBack() != couldGoBack || canGoForward() != couldGoForward)
        emit historyChanged();

    syncTabWithCurrentFile(url);
}

void Backend::setModified(bool modified) {
    if (m_modified == modified)
        return;

    m_modified = modified;
    emit modifiedChanged();
}

void Backend::setAutoSaveSuspended(bool suspended, const QString &reason) {
    const QString nextReason = suspended ? reason : QString();
    if (m_autoSaveSuspended == suspended && m_autoSavePausedReason == nextReason)
        return;

    m_autoSaveSuspended = suspended;
    m_autoSavePausedReason = nextReason;
    emit autoSaveSuspendedChanged();
}

void Backend::setStatus(const QString &status) {
    if (m_status == status)
        return;

    m_status = status;
    emit statusChanged();
}

void Backend::saveTo(const QUrl &url) {
    if (!url.isLocalFile()) {
        setStatus(tr("Only local files can be saved."));
        emit saveFailed();
        return;
    }

    const QString targetName = QFileInfo(url.toLocalFile()).fileName();

    // Never write over a version of the current file we have not seen, on an
    // explicit save any more than on an auto-save: a manual Ctrl+S must not
    // clobber an outside edit the watcher has not reported yet. A file that
    // is simply not there yet has nothing to clobber, so a first save (or
    // recreating a removed one) goes through; a file there with no known
    // baseline is theirs, unseen. Saving to another path is the writer's
    // explicit choice and is not guarded this way.
    if (m_fileUrl.isLocalFile()
        && normalizedLocalFileUrl(url) == normalizedLocalFileUrl(m_fileUrl)) {
        const bool exists = QFileInfo::exists(m_fileUrl.toLocalFile());
        if (m_hasKnownFileContents ? !diskMatchesKnownContents() : exists) {
            reportExternalChange(!exists);
            emit saveFailed();
            return;
        }
    }

    if (m_vault)
        m_vault->snapshotForFileUrl(url);
    QSaveFile file(url.toLocalFile());
    // Without a temporary file beside it, as in a folder only the file itself
    // may be written in, write the file in place rather than fail.
    file.setDirectWriteFallback(true);
    if (!file.open(QIODevice::WriteOnly | QIODevice::Text)) {
        setStatus(tr("Could not save %1.").arg(targetName));
        emit saveFailed();
        return;
    }

    const QString text = currentDocumentText();
    const QByteArray contents = text.toUtf8();
    file.write(contents);

    // QSaveFile commits by replacing the target. Stop watching the old inode
    // before that replacement so our own write is not classified as external.
    unwatchFiles();

    // commit() flushes, fsyncs, and atomically renames the temp file into place,
    // returning false (and leaving the original untouched) on any write error.
    if (!file.commit()) {
        watchCurrentFile();
        setStatus(tr("Could not write %1.").arg(targetName));
        emit saveFailed();
        return;
    }

    setKnownFileContents(contents, text);
    setAutoSaveSuspended(false);
    m_autoSaveTimer.stop();
    setFileUrl(url);
    watchCurrentFile();
    QSettings().setValue(lastSaveDirectorySetting,
                         QFileInfo(url.toLocalFile()).absolutePath());
    setModified(false);
    setStatus(tr("Saved %1").arg(fileName()));
    clearRecovery();
    emit saveSucceeded();
}

void Backend::scheduleRecovery() {
    m_recoveryTimer.start();
}

void Backend::scheduleAutoSave() {
    // Only auto-save documents with a file name. Untitled drafts are left to
    // manual save so auto-save never silently opens a file picker or creates a
    // file the writer did not name; crash recovery still covers them. A named
    // file that does not exist yet waits for an explicit save (see autoSave()).
    // A load stashed before attach has not reached the editor yet, so there
    // is nothing truthful to save.
    if (!m_pendingDocumentLoad && m_fileUrl.isLocalFile() && !m_autoSaveSuspended
        && !m_autoSaveHeld)
        m_autoSaveTimer.start();
}

void Backend::holdAutoSave(bool held) {
    m_autoSaveHeld = held;
    if (held)
        m_autoSaveTimer.stop();
    else if (m_modified)
        scheduleAutoSave();
}

void Backend::autoSave() {
    if (!m_modified || m_pendingDocumentLoad || !m_fileUrl.isLocalFile()
        || m_autoSaveSuspended || m_autoSaveHeld)
        return;

    // Never write over a version we have not seen. The watcher normally
    // catches outside edits first, but it can miss some (or fire late), so
    // check the file itself right before replacing it.
    const bool exists = QFileInfo::exists(m_fileUrl.toLocalFile());
    if (!m_hasKnownFileContents) {
        // A removed file, a new one not yet saved, or a recovered draft whose
        // file was gone waits for an explicit save rather than being created.
        suspendAutoSave(exists ? QStringLiteral("external") : QStringLiteral("missing"));
        if (exists)
            emit externalChangeDetected(false, m_modified);
        return;
    }
    if (!diskMatchesKnownContents()) {
        reportExternalChange(!exists);
        return;
    }

    saveTo(m_fileUrl);
}

void Backend::suspendAutoSave(const QString &reason) {
    // Held until the writer reloads, keeps their version, merges, or saves
    // explicitly over a file that still matches what we last read.
    m_autoSaveTimer.stop();
    setAutoSaveSuspended(true, reason);
}

// Whether the file still holds what we last read or wrote, read as open()
// reads it so carriage returns compare equal.
bool Backend::diskMatchesKnownContents() const {
    if (!m_hasKnownFileContents)
        return false;
    QFile file(m_fileUrl.toLocalFile());
    return file.open(QIODevice::ReadOnly | QIODevice::Text)
        && file.readAll() == m_lastKnownFileContents;
}

void Backend::reportExternalChange(bool deleted) {
    // Whatever is on disk now, it is not what we last read, so the baseline is
    // unknown until the writer picks a version. A deletion counts: the old
    // text is not saved anywhere either. Keep that old text as the merge
    // base first; clearing the known contents would otherwise lose the one
    // version both sides started from.
    if (m_hasKnownFileContents) {
        m_mergeBaseText = m_lastKnownFileText;
        m_hasMergeBaseText = true;
    }
    clearKnownFileContents();
    suspendAutoSave(QStringLiteral("external"));
    emit externalChangeDetected(deleted, m_modified);
}

void Backend::setKnownFileContents(const QByteArray &contents, const QString &text) {
    m_lastKnownFileContents = contents;
    m_hasKnownFileContents = true;
    m_lastKnownFileText = text;
    // A fresh baseline supersedes any base kept for a merge.
    m_mergeBaseText.clear();
    m_hasMergeBaseText = false;
}

void Backend::clearKnownFileContents() {
    m_lastKnownFileContents.clear();
    m_hasKnownFileContents = false;
    m_lastKnownFileText.clear();
}

void Backend::writeRecovery() {
    if (!m_modified)
        return;
    const QString path = m_recoveryPath;
    if (path.isEmpty())
        return;
    QDir().mkpath(QFileInfo(path).absolutePath());
    QSaveFile file(path);
    if (!file.open(QIODevice::WriteOnly))
        return;
    const QJsonObject recovery{{QStringLiteral("fileUrl"), m_fileUrl.toString()},
                               {QStringLiteral("text"), currentDocumentText()}};
    file.write(QJsonDocument(recovery).toJson(QJsonDocument::Compact));
    file.commit();
}

bool Backend::restoreRecovery() {
    QFile file(m_recoveryPath);
    if (!file.open(QIODevice::ReadOnly))
        return false;
    const QJsonDocument json = QJsonDocument::fromJson(file.readAll());
    if (!json.isObject() || !json.object().contains(QStringLiteral("text"))) {
        // Unreadable now means unreadable every launch; do not keep claiming it.
        file.remove();
        return false;
    }
    const QJsonObject recovery = json.object();
    loadDocumentText(recovery.value(QStringLiteral("text")).toString());
    const QUrl recoveredUrl(recovery.value(QStringLiteral("fileUrl")).toString());
    QFile diskFile(recoveredUrl.toLocalFile());
    if (recoveredUrl.isLocalFile() && diskFile.open(QIODevice::ReadOnly | QIODevice::Text)) {
        const QByteArray contents = diskFile.readAll();
        setKnownFileContents(contents, QString::fromUtf8(contents));
    } else {
        clearKnownFileContents();
    }
    setFileUrl(recoveredUrl);
    // The file may have moved on since this draft was written, and the draft
    // alone cannot tell. Leave overwriting it to an explicit save.
    setAutoSaveSuspended(recoveredUrl.isLocalFile(),
                         recoveredUrl.isLocalFile() ? QStringLiteral("recovered") : QString());
    watchCurrentFile();
    setModified(true);
    setStatus(tr("Recovered unsaved changes"));
    return true;
}

void Backend::clearRecovery() {
    m_recoveryTimer.stop();
    QFile::remove(m_recoveryPath);
}

void Backend::unwatchFiles() {
    m_fileCheckTimer.stop();
    const QStringList watched = m_fileWatcher.files() + m_fileWatcher.directories();
    if (!watched.isEmpty())
        m_fileWatcher.removePaths(watched);
}

// A missing file cannot be watched, so watch its folder instead to notice it
// coming back.
void Backend::watchCurrentFile() {
    unwatchFiles();
    if (!m_fileUrl.isLocalFile())
        return;
    const QFileInfo info(m_fileUrl.toLocalFile());
    m_fileMissing = !info.exists();
    if (info.exists())
        m_fileWatcher.addPath(info.filePath());
    else if (info.dir().exists())
        m_fileWatcher.addPath(info.dir().path());
}

void Backend::checkWatchedFile() {
    // Atomic saves replace the watched inode, which drops it from the
    // watcher, so re-arm it either way. Our own save is not an outside edit.
    const bool wasMissing = m_fileMissing;
    watchCurrentFile();
    if (diskMatchesKnownContents())
        return;
    // A file that was already missing has been reported, or was never there.
    // One that turns up again is an outside edit like any other, even while
    // the writer is still looking at the removal.
    if (m_fileMissing && wasMissing)
        return;
    reportExternalChange(m_fileMissing);
}

// Black or white, whichever reads on the color (WCAG relative luminance).
QString Backend::readableOn(const QString &color) {
    const QColor c(color);
    auto linear = [](double v) { return v <= .04045 ? v / 12.92 : std::pow((v + .055) / 1.055, 2.4); };
    const double luminance = .2126 * linear(c.redF()) + .7152 * linear(c.greenF()) + .0722 * linear(c.blueF());
    return luminance > .179 ? QStringLiteral("black") : QStringLiteral("white");
}

// A quoted TOML value ends at its closing quote; whatever trails it is an inline comment.
QString Backend::tomlValue(const QString &text) {
    const QString value = text.trimmed();
    if (value.isEmpty())
        return value;

    const QChar quote = value.front();
    if (quote != QLatin1Char('"') && quote != QLatin1Char('\''))
        return value;

    const int close = value.indexOf(quote, 1);
    return close < 0 ? value : value.mid(1, close - 1);
}

void Backend::loadOmarchyTheme() {
    const QString colorsPath = QDir::homePath()
        + QStringLiteral("/.local/state/omarchy/current/theme/colors.toml");
    const bool hasOmarchyColors = QFileInfo::exists(colorsPath);

    QSettings settings;
    const QString savedTheme = settings.value(themeIdSetting).toString().trimmed();
    const QString effectiveThemeId = (!savedTheme.isEmpty() && themeValuesForId(savedTheme, nullptr))
        ? savedTheme
        : (hasOmarchyColors ? QStringLiteral("system") : QStringLiteral("swirl-buck"));

    const bool wasDark = m_darkMode;
    const QString previousThemeId = m_themeId;
    const bool previousWallpaper = m_themeWallpaper;
    const QStringList previousColors{m_themeBackground, m_themeForeground, m_themeAccent,
                                     m_themeSelection, m_themeSelectionForeground,
                                     m_themePanelBackground};

    m_themeId = effectiveThemeId;

    ThemeValues theme;
    const bool hasTheme = themeValuesForId(effectiveThemeId, &theme);
    // The built-in System theme follows the desktop instead of fixed colours;
    // a user theme replacing it under the same id applies like any other.
    if (hasTheme && (theme.user || effectiveThemeId != QStringLiteral("system"))) {
        if (settings.contains(themeWallpaperSetting))
            m_themeWallpaper = settings.value(themeWallpaperSetting).toBool();
        else
            m_themeWallpaper = theme.defaultWallpaper;
        m_themeSwirlBuck = theme.defaultWallpaper;

        m_darkMode = theme.dark;
        m_themeBackground = theme.background;
        m_themeForeground = theme.foreground;
        m_themeAccent = theme.accent;
        m_themePanelBackground = theme.panel;
        m_themeSelection = theme.selection;
        m_themeSelectionForeground = theme.selectionForeground;

        if (m_highlighter) {
            m_highlighter->setTheme(m_darkMode, m_themeBackground, m_themeForeground,
                                    m_themeAccent, m_themePanelBackground);
        }

        if (m_darkMode != wasDark)
            emit darkModeChanged();
        const QStringList colors{m_themeBackground, m_themeForeground, m_themeAccent,
                                 m_themeSelection, m_themeSelectionForeground,
                                 m_themePanelBackground};
        if (colors != previousColors || m_themeId != previousThemeId || m_themeWallpaper != previousWallpaper)
            emit themeColorsChanged();
        return;
    }

    m_themeWallpaper = settings.contains(themeWallpaperSetting)
        ? settings.value(themeWallpaperSetting).toBool()
        : false;
    m_themeSwirlBuck = false;

    QString themeMode;
    QString background;
    QString foreground;
    QString accent;
    QString selection;
    QString selectionBackground;
    QString selectionForeground;
    QString brightForeground;
    QString lighterBackground;
    QFile file(colorsPath);
    if (file.open(QIODevice::ReadOnly | QIODevice::Text)) {
        QTextStream in(&file);
        while (!in.atEnd()) {
            const QString line = in.readLine().trimmed();
            if (line.isEmpty() || line.startsWith(QLatin1Char('#')))
                continue;

            const int equals = line.indexOf(QLatin1Char('='));
            if (equals < 0)
                continue;

            const QString key = line.left(equals).trimmed();
            const QString value = tomlValue(line.mid(equals + 1));

            if (key == QStringLiteral("mode"))
                themeMode = value;
            else if (key == QStringLiteral("background"))
                background = value;
            else if (key == QStringLiteral("foreground"))
                foreground = value;
            else if (key == QStringLiteral("accent"))
                accent = value;
            else if (key == QStringLiteral("selection"))
                selection = value;
            else if (key == QStringLiteral("selection_background"))
                selectionBackground = value;
            else if (key == QStringLiteral("selection_foreground"))
                selectionForeground = value;
            else if (key == QStringLiteral("bright_foreground"))
                brightForeground = value;
            else if (key == QStringLiteral("lighter_background"))
                lighterBackground = value;
        }
    }

    bool themeIsDark = m_systemDarkMode;
    if (themeMode == QStringLiteral("dark")) {
        themeIsDark = true;
    } else if (themeMode == QStringLiteral("light")) {
        themeIsDark = false;
    } else {
        const QColor parsedBackground(background);
        if (parsedBackground.isValid()) {
            const double luminance = 0.299 * parsedBackground.redF()
                + 0.587 * parsedBackground.greenF() + 0.114 * parsedBackground.blueF();
            themeIsDark = luminance < 0.5;
        }
    }
    m_darkMode = themeIsDark;

    // The defaults follow the mode the theme resolved to, so a colour we cannot
    // read costs that one colour rather than the contrast of the whole editor.
    m_themeBackground = m_darkMode ? QStringLiteral("#101010") : QStringLiteral("#ffffff");
    m_themeForeground = m_darkMode ? QStringLiteral("#eeeeee") : QStringLiteral("#222324");
    m_themeAccent = m_darkMode ? QStringLiteral("#5584aa") : QStringLiteral("#2077b2");
    m_themeSelection = m_darkMode ? QStringLiteral("#186a9a") : QStringLiteral("#2077b2");

    // An unparseable colour reaches QML as black, so keep the default instead.
    // Later calls win, so each fallback is applied before what it falls back from.
    const auto applyColor = [](QString &target, const QString &value) {
        if (QColor(value).isValid())
            target = value;
    };
    applyColor(m_themeBackground, background);
    applyColor(m_themeForeground, foreground);
    applyColor(m_themeAccent, accent);
    applyColor(m_themeSelection, selectionBackground);
    applyColor(m_themeSelection, selection);
    m_themeSelectionForeground = m_themeForeground;
    applyColor(m_themeSelectionForeground, brightForeground);
    applyColor(m_themeSelectionForeground, selectionForeground);

    // Omarchy themes name a lighter background for panels like the one code
    // sits on, so use the shade the theme chose. Not every theme sets the key,
    // and a few set it to the page background, which would leave code with no
    // panel at all: mix a shade of the page towards the text for those. Mixing,
    // unlike lightening, still moves on a pure black background.
    const QColor page(m_themeBackground);
    const QColor lighter(lighterBackground);
    m_themePanelBackground = (lighter.isValid() && lighter != page
                                 ? lighter
                                 : blend(page, QColor(m_themeForeground), 0.06)).name();

    if (m_highlighter) {
        m_highlighter->setTheme(m_darkMode, m_themeBackground, m_themeForeground,
                                m_themeAccent, m_themePanelBackground);
    }

    if (m_darkMode != wasDark)
        emit darkModeChanged();
    const QStringList colors{m_themeBackground, m_themeForeground, m_themeAccent,
                             m_themeSelection, m_themeSelectionForeground,
                             m_themePanelBackground};
    if (colors != previousColors || m_themeId != previousThemeId || m_themeWallpaper != previousWallpaper)
        emit themeColorsChanged();
}

void Backend::watchOmarchyTheme() {
    const QStringList watched = m_themeWatcher.files() + m_themeWatcher.directories();
    if (!watched.isEmpty())
        m_themeWatcher.removePaths(watched);

    const QString currentDir = QDir::homePath()
        + QStringLiteral("/.local/state/omarchy/current");
    const QString themeDir = currentDir + QStringLiteral("/theme");
    const QString colorsPath = themeDir + QStringLiteral("/colors.toml");

    if (QDir(currentDir).exists())
        m_themeWatcher.addPath(currentDir);
    if (QDir(themeDir).exists())
        m_themeWatcher.addPath(themeDir);
    if (QFile::exists(colorsPath))
        m_themeWatcher.addPath(colorsPath);
}

QUrl Backend::suggestedSaveUrl() const {
    if (m_fileUrl.isLocalFile())
        return m_fileUrl;

    const QString savedDirectory = QSettings().value(lastSaveDirectorySetting).toString();
    const QString vaultDir = m_vault ? m_vault->vaultDir() : QString();
    const QDir directory =
        (!savedDirectory.isEmpty() && QDir(savedDirectory).exists())
            ? QDir(savedDirectory)
            : (!vaultDir.isEmpty() && QDir(vaultDir).exists() ? QDir(vaultDir) : QDir::home());
    return QUrl::fromLocalFile(
        directory.filePath(suggestedFileName(currentDocumentText())));
}

// toPlainText() turns non-breaking spaces into spaces and line separators
// into newlines, which saving would write over the file's own characters.
QString Backend::currentDocumentText() const {
    if (!m_document)
        return {};
    QString text = m_document->toRawText();
    text.replace(QChar::ParagraphSeparator, QLatin1Char('\n'));
    return text;
}

int Backend::countWords(const QString &text) {
    const QChar *data = text.constData();
    const qsizetype size = text.size();
    int count = 0;
    bool inWord = false;
    bool pendingJoiner = false;

    // Count unspaced Han and kana characters individually, acting as boundaries
    // between surrounding space-delimited words, in a single allocation-free pass.
    for (qsizetype i = 0; i < size;) {
        switch (classifyWordChar(decodeCodePoint(data, size, i))) {
        case WordCharKind::Word:
            if (!inWord)
                ++count;
            inWord = true;
            pendingJoiner = false;
            break;
        case WordCharKind::Joiner:
            if (inWord && !pendingJoiner) {
                pendingJoiner = true;
            } else {
                inWord = false;
                pendingJoiner = false;
            }
            break;
        case WordCharKind::Cjk:
            ++count;
            inWord = false;
            pendingJoiner = false;
            break;
        case WordCharKind::Other:
            inWord = false;
            pendingJoiner = false;
            break;
        }
    }
    return count;
}

QString Backend::suggestedFileName(const QString &text) {
    QString name = text.section(QLatin1Char('\n'), 0, 0).trimmed();
    name.replace(QRegularExpression(QStringLiteral("[/\\x00-\\x1f\\x7f]")),
                 QStringLiteral("-"));
    name = name.left(120).trimmed();
    if (name.isEmpty() || name == QStringLiteral(".") || name == QStringLiteral(".."))
        name = tr("Untitled");
    if (!name.endsWith(QStringLiteral(".md"), Qt::CaseInsensitive))
        name += QStringLiteral(".md");
    return name;
}

void Backend::setWordCount(int words) {
    if (m_wordCount == words)
        return;

    m_wordCount = words;
    emit wordCountChanged();
}

void Backend::refreshWordCount() {
    // One count at a time; edits made while it runs get one more after it.
    if (m_wordCountWatcher.isRunning()) {
        m_wordCountAgain = true;
        return;
    }
    // editorTextChanged keeps m_lastDocumentText current, and handing the
    // worker that shared copy saves reading the whole document out again.
    m_wordCountStale = false;
    m_wordCountWatcher.setFuture(QtConcurrent::run(&Backend::countWords, m_lastDocumentText));
}

void Backend::scheduleWordCount() {
    m_wordCountTimer.start();
}

void Backend::applyDocumentTypography() {
    if (!m_document)
        return;

    // A full pass is only used for a freshly attached document, so it is safe
    // to drop undo history here (re-enabling clears the stack anyway). A loaded
    // file gets the line height as it is inserted, in loadDocumentText.
    const bool undoEnabled = m_document->isUndoRedoEnabled();
    m_document->setUndoRedoEnabled(false);

    m_formattingTypography = true;
    QTextCursor cursor(m_document);
    cursor.select(QTextCursor::Document);
    cursor.mergeBlockFormat(lineHeightFormat());
    m_formattingTypography = false;

    m_document->setUndoRedoEnabled(undoEnabled);
}

void Backend::reapplyTypographyToChange() {
    if (!m_document)
        return;

    // Format only the block(s) touched by the last edit instead of the whole
    // document, and fold the change into the preceding edit command so a single
    // undo reverts both the text and its formatting.
    const int maxPos = m_document->characterCount() - 1;
    const int start = qBound(0, m_lastChangePos, maxPos);
    const int end = qBound(start, m_lastChangePos + m_lastChangeAdded, maxPos);

    // Blocks that already have it are left alone: an undo brings their format
    // back with the text, and merging anyway would push a command that clears
    // the redo stack.
    bool needed = false;
    for (QTextBlock block = m_document->findBlock(start);
         block.isValid() && block.position() <= end; block = block.next()) {
        const QTextBlockFormat format = block.blockFormat();
        if (format.lineHeightType() != QTextBlockFormat::ProportionalHeight
                || format.lineHeight() != typoraLineHeightPercent) {
            needed = true;
            break;
        }
    }
    if (!needed)
        return;

    m_formattingTypography = true;
    QTextCursor cursor(m_document);
    cursor.joinPreviousEditBlock();
    cursor.setPosition(start);
    cursor.setPosition(end, QTextCursor::KeepAnchor);
    cursor.mergeBlockFormat(lineHeightFormat());
    cursor.endEditBlock();
    m_formattingTypography = false;
}
