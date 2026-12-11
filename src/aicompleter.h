#pragma once

#include <QFont>
#include <QHash>
#include <QNetworkAccessManager>
#include <QObject>
#include <QPointer>
#include <QString>
#include <QStringList>
#include <QTimer>
#include <QVariantList>
#include <QVariantMap>

class QNetworkReply;

class AiCompleter : public QObject {
    Q_OBJECT
    Q_PROPERTY(bool enabled READ enabled WRITE setEnabled NOTIFY settingsChanged)
    Q_PROPERTY(bool mouseFlickAccept READ mouseFlickAccept WRITE setMouseFlickAccept NOTIFY settingsChanged)
    Q_PROPERTY(int contextTokens READ contextTokens WRITE setContextTokens NOTIFY settingsChanged)
    Q_PROPERTY(bool configured READ configured NOTIFY settingsChanged)
    Q_PROPERTY(bool active READ active NOTIFY settingsChanged)
    Q_PROPERTY(QString baseUrl READ baseUrl NOTIFY settingsChanged)
    Q_PROPERTY(QString apiKey READ apiKey NOTIFY settingsChanged)
    Q_PROPERTY(QString model READ model NOTIFY settingsChanged)
    Q_PROPERTY(QString activeReasoningEffort READ activeReasoningEffort NOTIFY availableModelsChanged)
    Q_PROPERTY(QStringList availableModels READ availableModels NOTIFY availableModelsChanged)
    Q_PROPERTY(bool fetchingModels READ fetchingModels NOTIFY fetchingModelsChanged)
    Q_PROPERTY(QString fetchError READ fetchError NOTIFY fetchStatusChanged)
    Q_PROPERTY(QString fetchStatus READ fetchStatus NOTIFY fetchStatusChanged)
    Q_PROPERTY(bool loading READ loading NOTIFY loadingChanged)
    Q_PROPERTY(QString suggestion READ suggestion NOTIFY suggestionChanged)
    Q_PROPERTY(int suggestionAnchor READ suggestionAnchor NOTIFY suggestionChanged)
    Q_PROPERTY(bool hasSuggestion READ hasSuggestion NOTIFY suggestionChanged)
    Q_PROPERTY(QString lastError READ lastError NOTIFY lastErrorChanged)
    Q_PROPERTY(QVariantList baseUrlPresets READ baseUrlPresets CONSTANT)

public:
    explicit AiCompleter(QObject *parent = nullptr);
    ~AiCompleter() override;

    bool enabled() const { return m_enabled; }
    void setEnabled(bool enabled);
    bool mouseFlickAccept() const { return m_mouseFlickAccept; }
    void setMouseFlickAccept(bool enabled);
    int contextTokens() const { return m_contextTokens; }
    void setContextTokens(int tokens);
    bool configured() const;
    bool active() const { return m_enabled && configured(); }
    QString baseUrl() const { return m_baseUrl; }
    QString apiKey() const { return m_apiKey; }
    QString model() const { return m_model; }
    QString activeReasoningEffort() const;
    QStringList availableModels() const { return m_availableModels; }
    bool fetchingModels() const { return m_fetchingModels; }
    QString fetchError() const { return m_fetchError; }
    QString fetchStatus() const { return m_fetchStatus; }
    bool loading() const { return m_loading; }
    QString suggestion() const { return m_suggestion; }
    int suggestionAnchor() const { return m_suggestionAnchor; }
    bool hasSuggestion() const { return !m_suggestion.isEmpty(); }
    QString lastError() const { return m_lastError; }
    QVariantList baseUrlPresets() const;

    void setDebounceMs(int ms);

    Q_INVOKABLE void configure(bool enabled, const QString &baseUrl,
                               const QString &apiKey, const QString &model);
    Q_INVOKABLE void fetchModels(const QString &baseUrl, const QString &apiKey, bool force = true);
    Q_INVOKABLE void refreshModelsIfStale();
    Q_INVOKABLE void onDocumentEdited(const QString &text, int cursorPosition,
                                      bool hasSelection, bool hasFocus);
    Q_INVOKABLE void onCursorMoved(const QString &text, int cursorPosition,
                                   bool hasSelection);
    Q_INVOKABLE void triggerNow(const QString &text, int cursorPosition,
                                bool hasSelection);
    Q_INVOKABLE void dismiss();
    Q_INVOKABLE QString takeFullSuggestion();
    Q_INVOKABLE QString takeNextWord();
    Q_INVOKABLE void finishAccept(const QString &text, int cursorPosition,
                                  bool hasSelection, bool hasFocus);
    Q_INVOKABLE QVariantMap splitInlinePreview(const QString &text, const QFont &font,
                                               qreal firstLineMaxWidth) const;

    static QString normalizeBaseUrl(const QString &url);
    static bool isLocalBaseUrl(const QString &url);
    static QStringList parseModelsResponse(const QByteArray &body, QString *errorOut = nullptr,
                                           QHash<QString, QString> *reasoningEffortsOut = nullptr);
    static QString pickLowestReasoningEffort(const QStringList &efforts);
    static QString extractCompletionText(const QByteArray &body, QString *errorOut = nullptr);
    static QString sanitizeSuggestion(const QString &raw, const QString &prefix,
                                      const QString &suffix);
    static QString extractNextWordChunk(const QString &suggestion);

signals:
    void settingsChanged();
    void availableModelsChanged();
    void fetchingModelsChanged();
    void fetchStatusChanged();
    void loadingChanged();
    void suggestionChanged();
    void lastErrorChanged();

private:
    void loadSettings();
    void saveSettings();
    void setSuggestion(const QString &text, int anchor);
    void clearSuggestion();
    void setLoading(bool loading);
    void setLastError(const QString &error);
    void abortCompletionRequest();
    void abortModelsRequest();
    void sendPendingCompletion(bool allowRetry = true);
    bool canTriggerAt(const QString &text, int cursorPosition, bool hasSelection) const;

    QNetworkAccessManager m_network;
    QPointer<QNetworkReply> m_completionReply;
    QPointer<QNetworkReply> m_modelsReply;
    QTimer m_debounceTimer;
    QTimer m_modelsRefreshTimer;

    bool m_enabled = true;
    bool m_mouseFlickAccept = true;
    int m_contextTokens = 400;
    QString m_baseUrl;
    QString m_apiKey;
    QString m_model;
    QStringList m_availableModels;
    QHash<QString, QString> m_modelReasoningEfforts;
    qint64 m_lastModelsFetchMs = 0;
    bool m_fetchingModels = false;
    QString m_fetchError;
    QString m_fetchStatus;
    bool m_loading = false;
    QString m_suggestion;
    int m_suggestionAnchor = -1;
    QString m_lastError;

    // State captured for debounced / in-flight completion requests.
    QString m_pendingText;
    int m_pendingCursor = -1;
    QString m_lastDocumentText;
    int m_lastCursorPosition = -1;
    quint64 m_requestGeneration = 0;
    bool m_suppressNextEditTrigger = false;
    bool m_consumingAcceptedChunk = false;
};
