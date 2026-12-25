#pragma once

#include <QObject>
#include <QPointer>
#include <QByteArray>
#include <QFileSystemWatcher>
#include <QFutureWatcher>
#include <QString>
#include <QStringList>
#include <QTimer>
#include <QUrl>
#include <QVariantList>
#include <memory>

#include "aicompleter.h"
#include "vaultmanager.h"

class MarkdownHighlighter;
class QFont;
class QTextDocument;
class QWindow;
class QLockFile;

class Backend : public QObject {
    Q_OBJECT
    Q_PROPERTY(QUrl fileUrl READ fileUrl NOTIFY fileUrlChanged)
    Q_PROPERTY(QString fileName READ fileName NOTIFY fileUrlChanged)
    Q_PROPERTY(bool modified READ modified NOTIFY modifiedChanged)
    Q_PROPERTY(bool autoSaveSuspended READ autoSaveSuspended NOTIFY autoSaveSuspendedChanged)
    Q_PROPERTY(QString autoSavePausedReason READ autoSavePausedReason NOTIFY autoSaveSuspendedChanged)
    Q_PROPERTY(QString status READ status NOTIFY statusChanged)
    Q_PROPERTY(int wordCount READ wordCount NOTIFY wordCountChanged)
    Q_PROPERTY(bool darkMode READ darkMode WRITE setDarkMode NOTIFY darkModeChanged)
    Q_PROPERTY(qreal textScale READ textScale NOTIFY textScaleChanged)
    Q_PROPERTY(QString themeBackground READ themeBackground NOTIFY themeColorsChanged)
    Q_PROPERTY(QString themeForeground READ themeForeground NOTIFY themeColorsChanged)
    Q_PROPERTY(QString themeAccent READ themeAccent NOTIFY themeColorsChanged)
    Q_PROPERTY(QString themeAccentForeground READ themeAccentForeground NOTIFY themeColorsChanged)
    Q_PROPERTY(QString themeSelection READ themeSelection NOTIFY themeColorsChanged)
    Q_PROPERTY(QString themeSelectionForeground READ themeSelectionForeground NOTIFY themeColorsChanged)
    Q_PROPERTY(QString themePanelBackground READ themePanelBackground NOTIFY themeColorsChanged)
    Q_PROPERTY(QString themeId READ themeId WRITE setThemeId NOTIFY themeColorsChanged)
    Q_PROPERTY(bool themeWallpaper READ themeWallpaper WRITE setThemeWallpaper NOTIFY themeColorsChanged)
    Q_PROPERTY(bool themeSwirlBuck READ themeSwirlBuck NOTIFY themeColorsChanged)
    Q_PROPERTY(QVariantList availableThemes READ availableThemes NOTIFY themesChanged)
    Q_PROPERTY(QString editorFont READ editorFont WRITE setEditorFont NOTIFY editorFontChanged)
    Q_PROPERTY(QStringList availableFonts READ availableFonts CONSTANT)
    Q_PROPERTY(AiCompleter *ai READ ai CONSTANT)
    Q_PROPERTY(VaultManager *vault READ vault CONSTANT)
    Q_PROPERTY(QVariantList openTabs READ openTabs NOTIFY tabsChanged)
    Q_PROPERTY(int activeTabIndex READ activeTabIndex NOTIFY tabsChanged)
    Q_PROPERTY(bool canGoBack READ canGoBack NOTIFY historyChanged)
    Q_PROPERTY(bool canGoForward READ canGoForward NOTIFY historyChanged)

public:
    explicit Backend(QObject *parent = nullptr);
    ~Backend() override;

    void setParentWindow(QWindow *window);

    QUrl fileUrl() const { return m_fileUrl; }
    QString fileName() const;

    bool modified() const { return m_modified; }
    bool autoSaveSuspended() const { return m_autoSaveSuspended; }
    QString autoSavePausedReason() const { return m_autoSavePausedReason; }
    QString status() const { return m_status; }
    int wordCount() const { return m_wordCount; }
    bool darkMode() const { return m_darkMode; }
    void setDarkMode(bool darkMode);
    // What the desktop asks for, times what the user asked for on top of it.
    qreal textScale() const { return m_desktopTextScale * m_textZoom; }
    void setDesktopTextScale(qreal textScale);
    QString themeBackground() const { return m_themeBackground; }
    QString themeForeground() const { return m_themeForeground; }
    QString themeAccent() const { return m_themeAccent; }
    QString themeAccentForeground() const { return readableOn(m_themeAccent); }
    QString themeSelection() const { return m_themeSelection; }
    QString themePanelBackground() const { return m_themePanelBackground; }
    QString themeSelectionForeground() const { return m_themeSelectionForeground; }
    QString themeId() const { return m_themeId; }
    void setThemeId(const QString &themeId);
    bool themeWallpaper() const { return m_themeWallpaper; }
    bool themeSwirlBuck() const { return m_themeSwirlBuck; }
    void setThemeWallpaper(bool enabled);
    QVariantList availableThemes() const;
    QString editorFont() const { return m_editorFont; }
    void setEditorFont(const QString &family);
    QStringList availableFonts() const;
    AiCompleter *ai() const { return m_ai; }
    VaultManager *vault() const { return m_vault; }
    // One map per open tab: {url, fileUrl, path, title, name}. "path" is the
    // vault-relative path when the tab's file lives in the vault (matching
    // VaultManager's page maps), else its absolute local path. Empty until
    // the first file is opened; every successful open joins the tab list.
    QVariantList openTabs() const;
    int activeTabIndex() const { return m_activeTabIndex; }
    bool canGoBack() const { return !m_backStack.isEmpty(); }
    bool canGoForward() const { return !m_forwardStack.isEmpty(); }
    static QString defaultEditorFont();
    static QStringList selectableFontFamilies(const QStringList &families);
    static int countWords(const QString &text);
    static QString normalizedLinkUrl(const QString &clipboardText);
    static QString suggestedFileName(const QString &text);
    static QString untitledName();
    static QString tomlValue(const QString &text);
    static QString readableOn(const QString &color);
    static QFont printFont(const QFont &editorFont, qreal screenDpi);

    Q_INVOKABLE void attachDocument(QObject *textDocument);
    Q_INVOKABLE void openDialog();
    Q_INVOKABLE QString suggestedOpenDirectory() const;
    Q_INVOKABLE void open(const QUrl &url);
    void openOrStartFile(const QUrl &url);
    // Tabs. openInTab opens the file in a new tab (or activates its tab when
    // already open); activateTab/closeTab/activateNextTab/activatePreviousTab
    // follow the same open path as open(). Switching away from a modified
    // document first saves it when auto-save safely can, and otherwise does
    // nothing beyond a status message (see canSwitchAwayFromCurrentDocument).
    Q_INVOKABLE void openInTab(const QUrl &url);
    Q_INVOKABLE void activateTab(int index);
    Q_INVOKABLE void closeTab(int index);
    Q_INVOKABLE void activateNextTab();
    Q_INVOKABLE void activatePreviousTab();
    Q_INVOKABLE void goBack();
    Q_INVOKABLE void goForward();
    Q_INVOKABLE void save();
    Q_INVOKABLE void saveAsDialog();
    Q_INVOKABLE void saveAs(const QUrl &url);
    Q_INVOKABLE void setStatus(const QString &status);
    Q_INVOKABLE void discardRecovery();
    Q_INVOKABLE void reloadFromDisk();
    Q_INVOKABLE void keepExternalVersion();
    Q_INVOKABLE void applyExternalMerged();
    Q_INVOKABLE void saveExternalCopy();
    Q_INVOKABLE void increaseTextSize();
    Q_INVOKABLE void decreaseTextSize();
    Q_INVOKABLE void resetTextSize();
    Q_INVOKABLE void holdAutoSave(bool held);
    Q_INVOKABLE void printDocument();
    Q_INVOKABLE void copyAsHtml();
    Q_INVOKABLE void copyTextToClipboard(const QString &text);
    Q_INVOKABLE void newWindow();
    Q_INVOKABLE QString clipboardUrl() const;
    Q_INVOKABLE QString clipboardText() const;
    Q_INVOKABLE QString documentText() const { return currentDocumentText(); }
    Q_INVOKABLE bool editorTextChanged();
    Q_INVOKABLE void setCaretPosition(int position);
    Q_INVOKABLE QString linkUrlAt(int position) const;
    Q_INVOKABLE QVariantMap emphasisSpanAt(int position, const QString &marker) const;
    Q_INVOKABLE int cursorPositionStep(int position, int direction) const;
    Q_INVOKABLE void setSearchHighlight(const QString &query, int currentMatchStart);
    Q_INVOKABLE QVariantList searchMatches(const QString &query) const;
    Q_INVOKABLE void replaceRange(int start, int end, const QString &text);
    Q_INVOKABLE void replaceAll(const QString &query, const QString &replacement);
    Q_INVOKABLE bool insideFence(int position) const;
    Q_INVOKABLE QVariantMap windowGeometry() const;
    Q_INVOKABLE void saveWindowGeometry(int x, int y, int width, int height, bool maximized);
    Q_INVOKABLE void documentFontChanged();
    // User themes live as JSON files in userThemesDirectory(). Reloading
    // rescans that directory; importing copies a picked file into it first.
    Q_INVOKABLE QString userThemesDirectory() const;
    Q_INVOKABLE void reloadThemes();
    Q_INVOKABLE bool importTheme(const QUrl &url);

public slots:
    // The untitled name follows the language.
    void retranslate();

signals:
    void fileUrlChanged();
    void modifiedChanged();
    void autoSaveSuspendedChanged();
    void statusChanged();
    void wordCountChanged();
    void darkModeChanged();
    void textScaleChanged();
    void themeColorsChanged();
    void themesChanged();
    void editorFontChanged();
    void saveFailed();
    void openDialogRequested();
    void saveDialogRequested(const QUrl &suggestedUrl);
    void saveSucceeded();
    void fileOpened();
    void externalChangeDetected(bool deleted, bool locallyModified);
    void tabsChanged();
    void historyChanged();

private:
    friend class OmawriteTest;

    // One theme, built-in or parsed from a user theme file. User themes win
    // over a built-in preset carrying the same id.
    struct ThemeValues {
        QString id;
        QString name;
        QString category;
        bool dark = true;
        QString background;
        QString foreground;
        QString accent;
        QString panel;
        QString selection;
        QString selectionForeground;
        bool defaultWallpaper = false;
        bool user = false;
    };

    void loadDocumentText(const QString &text);
    qreal steppedTextZoom(int direction) const;
    void setTextZoom(qreal zoom);
    void setFileUrl(const QUrl &url);
    void setModified(bool modified);
    void setAutoSaveSuspended(bool suspended, const QString &reason = QString());
    void saveTo(const QUrl &url);
    QUrl suggestedSaveUrl() const;
    QString currentDocumentText() const;
    void setWordCount(int words);
    void refreshWordCount();
    void scheduleWordCount();
    void applyDocumentTypography();
    void reapplyTypographyToChange();
    void scheduleRecovery();
    void writeRecovery();
    void scheduleAutoSave();
    void autoSave();
    void suspendAutoSave(const QString &reason);
    bool restoreRecovery();
    void clearRecovery();
    bool diskMatchesKnownContents() const;
    void reportExternalChange(bool deleted);
    QString mergeExternalText(const QString &base, bool hasBase, const QString &mine,
                              const QString &theirs) const;
    void setKnownFileContents(const QByteArray &contents, const QString &text);
    void clearKnownFileContents();
    void unwatchFiles();
    void watchCurrentFile();
    void checkWatchedFile();
    void loadOmarchyTheme();
    void watchOmarchyTheme();
    bool themeValuesForId(const QString &themeId, ThemeValues *values) const;
    bool parseUserTheme(const QByteArray &contents, ThemeValues *theme) const;
    void loadUserThemes();
    void rebuildAvailableThemes();
    void loadTabs();
    void persistTabs() const;
    void syncTabWithCurrentFile(const QUrl &url);
    int tabIndexForUrl(const QUrl &url) const;
    static QUrl normalizedLocalFileUrl(const QUrl &url);
    bool canSwitchAwayFromCurrentDocument();
    void navigateHistory(bool backward);

    QUrl m_fileUrl;
    bool m_modified = false;
    QString m_status;
    int m_wordCount = 0;
    bool m_darkMode = true;
    // The desktop's light/dark setting, used when the Omarchy theme names none.
    bool m_systemDarkMode = true;
    qreal m_desktopTextScale = 1.0;
    qreal m_textZoom = 1.0;
    bool m_loading = false;
    bool m_formattingTypography = false;
    int m_lastChangePos = 0;
    int m_lastChangeAdded = 0;
    QTimer m_wordCountTimer;
    // Counting a large document stalls typing, so counts run on a worker
    // thread. A load outdates the count in flight, and its result is dropped.
    QFutureWatcher<int> m_wordCountWatcher;
    bool m_wordCountStale = false;
    bool m_wordCountAgain = false;
    QTimer m_recoveryTimer;
    QTimer m_autoSaveTimer;
    QFileSystemWatcher m_fileWatcher;
    QTimer m_fileCheckTimer;
    bool m_fileMissing = false;
    QPointer<QTextDocument> m_document;
    QPointer<QWindow> m_parentWindow;
    QPointer<MarkdownHighlighter> m_highlighter;
    int m_caretPosition = 0;
    QString m_lastDocumentText;
    // A load requested before attachDocument() has a document to load into
    // is stashed here and replayed on attach, rather than dropped while
    // the caller files the blank editor under the opened path.
    QString m_pendingDocumentText;
    bool m_pendingDocumentLoad = false;
    QByteArray m_lastKnownFileContents;
    QString m_lastKnownFileText;
    bool m_hasKnownFileContents = false;
    // The common ancestor a merge needs, kept when an external change clears
    // the known contents above. A new known baseline replaces it.
    QString m_mergeBaseText;
    bool m_hasMergeBaseText = false;
    bool m_autoSaveSuspended = false;
    QString m_autoSavePausedReason;
    bool m_autoSaveHeld = false;
    QString m_recoveryPath;
    std::unique_ptr<QLockFile> m_recoveryLock;

    QString m_themeBackground;
    QString m_themeForeground;
    QString m_themeAccent;
    QString m_themeSelection;
    QString m_themePanelBackground;
    QString m_themeSelectionForeground;
    QString m_themeId;
    bool m_themeWallpaper = false;
    bool m_themeSwirlBuck = false;
    QList<ThemeValues> m_userThemes;
    QVariantList m_availableThemes;
    QString m_editorFont;
    QFileSystemWatcher m_themeWatcher;
    QTimer m_themeReloadTimer;
    AiCompleter *m_ai = nullptr;
    VaultManager *m_vault = nullptr;

    // Open tabs and back/forward history. Tabs persist in QSettings; history
    // is session-only. m_historyNavigating marks a goBack/goForward load so
    // setFileUrl does not record it as a fresh navigation, and
    // m_discardArmedForSwitch is set by discardRecovery() so the open that
    // follows a Discard choice may replace the document it discarded.
    QList<QUrl> m_openTabs;
    int m_activeTabIndex = -1;
    QList<QUrl> m_backStack;
    QList<QUrl> m_forwardStack;
    bool m_historyNavigating = false;
    bool m_discardArmedForSwitch = false;
};
