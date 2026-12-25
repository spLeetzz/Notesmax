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
    Q_PROPERTY(QString reasoningMode READ reasoningMode WRITE setReasoningMode NOTIFY settingsChanged)
    Q_PROPERTY(bool autoLatencyLimited READ autoLatencyLimited NOTIFY latencyChanged)
    Q_PROPERTY(qint64 lastLatencyMs READ lastLatencyMs NOTIFY latencyChanged)
    Q_PROPERTY(QStringList availableModels READ availableModels NOTIFY availableModelsChanged)
    Q_PROPERTY(bool fetchingModels READ fetchingModels NOTIFY fetchingModelsChanged)
    Q_PROPERTY(QString fetchError READ fetchError NOTIFY fetchStatusChanged)
    Q_PROPERTY(QString fetchStatus READ fetchStatus NOTIFY fetchStatusChanged)
    Q_PROPERTY(bool loading READ loading NOTIFY loadingChanged)
    Q_PROPERTY(QString suggestion READ suggestion NOTIFY suggestionChanged)
    Q_PROPERTY(int suggestionAnchor READ suggestionAnchor NOTIFY suggestionChanged)
    Q_PROPERTY(bool hasSuggestion READ hasSuggestion NOTIFY suggestionChanged)
    Q_PROPERTY(bool provisional READ provisional NOTIFY provisionalChanged)
    Q_PROPERTY(QString lastError READ lastError NOTIFY lastErrorChanged)
    Q_PROPERTY(QString transformResult READ transformResult WRITE setTransformResult NOTIFY transformChanged)
    Q_PROPERTY(bool transformBusy READ transformBusy NOTIFY transformChanged)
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
    QString reasoningMode() const { return m_reasoningMode; }
    void setReasoningMode(const QString &mode);
    bool autoLatencyLimited() const { return m_autoLatencyLimited; }
    qint64 lastLatencyMs() const { return m_lastLatencyMs; }
    QStringList availableModels() const {
        return m_draftModelsUrl.isEmpty() ? m_availableModels : m_draftAvailableModels;
    }
    bool fetchingModels() const { return m_fetchingModels; }
    QString fetchError() const { return m_fetchError; }
    QString fetchStatus() const { return m_fetchStatus; }
    bool loading() const { return m_loading; }
    QString suggestion() const { return m_suggestion; }
    int suggestionAnchor() const { return m_suggestionAnchor; }
    bool hasSuggestion() const { return !m_suggestion.isEmpty(); }
    bool provisional() const { return m_provisional; }
    QString lastError() const { return m_lastError; }
    QString transformResult() const { return m_transformResult; }
    void setTransformResult(const QString &result);
    bool transformBusy() const { return m_transformBusy; }
    QVariantList baseUrlPresets() const;

    void setDebounceMs(int ms);

    Q_INVOKABLE void configure(bool enabled, const QString &baseUrl,
                               const QString &apiKey, const QString &model);
    Q_INVOKABLE void fetchModels(const QString &baseUrl, const QString &apiKey, bool force = true);
    Q_INVOKABLE void refreshModelsIfStale();
    Q_INVOKABLE void clearFetchedModelsDraft();
    Q_INVOKABLE QString effectiveReasoningEffort(const QString &mode,
                                                 const QString &model) const;
    Q_INVOKABLE void onDocumentEdited(const QString &text, int cursorPosition,
                                      bool hasSelection, bool hasFocus);
    Q_INVOKABLE void onCursorMoved(const QString &text, int cursorPosition,
                                   bool hasSelection);
    Q_INVOKABLE void triggerNow(const QString &text, int cursorPosition,
                                bool hasSelection);
    Q_INVOKABLE void dismiss();
    Q_INVOKABLE bool isProvisional() const { return m_provisional; }
    Q_INVOKABLE QString takeFullSuggestion();
    Q_INVOKABLE QString takeNextWord();
    Q_INVOKABLE void finishAccept(const QString &text, int cursorPosition,
                                  bool hasSelection, bool hasFocus);
    Q_INVOKABLE void transformSelection(const QString &selectedText, const QString &preset);
    Q_INVOKABLE void cancelTransform();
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
    void provisionalChanged();
    void lastErrorChanged();
    void latencyChanged();
    void transformChanged();
    void transformFinished(bool ok);

private:
    void loadSettings();
    void saveSettings();
    void setSuggestion(const QString &text, int anchor);
    void setProvisional(bool provisional);
    void clearSuggestion();
    void setLoading(bool loading);
    void setLastError(const QString &error);
    void abortCompletionRequest();
    void abortModelsRequest();
    void abortTransformRequest();
    void sendPendingCompletion(bool allowRetry = true, bool manual = false,
                               bool omitReasoningEffort = false, bool isRetry = false);
    void sendTransformRequest(const QString &cleanText, const QString &preset,
                              bool omitReasoningEffort = false, bool allowRetry = true);
    bool canTriggerAt(const QString &text, int cursorPosition, bool hasSelection,
                      bool manual = false) const;
    void recordLatency(qint64 elapsedMs, bool manual, bool success, bool isRetryLeg = false);
    void clearLatencyLatch();
    void rememberNegativeCache(const QString &text, int anchor);
    void clearNegativeCache();
    void clearMatchingNegativeCache(const QString &text, int anchor);
    void refreshNegativeCache(const QString &text, int cursorPosition);
    bool isNegativeCached(const QString &text, int cursorPosition) const;

    QNetworkAccessManager m_network;
    QPointer<QNetworkReply> m_completionReply;
    QPointer<QNetworkReply> m_modelsReply;
    QPointer<QNetworkReply> m_transformReply;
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
    QString m_draftModelsUrl;
    QStringList m_draftAvailableModels;
    QHash<QString, QString> m_draftModelReasoningEfforts;
    qint64 m_draftModelsFetchMs = 0;
    QString m_reasoningMode = QStringLiteral("auto");
    bool m_autoLatencyLimited = false;
    qint64 m_lastLatencyMs = 0;
    QString m_negativePrefixTail;
    int m_negativeAnchor = -1;
    QString m_negativeSuffixAtAnchor;
    qint64 m_lastModelsFetchMs = 0;
    bool m_fetchingModels = false;
    QString m_fetchError;
    QString m_fetchStatus;
    bool m_loading = false;
    QString m_suggestion;
    int m_suggestionAnchor = -1;
    bool m_provisional = false;
    QString m_lastError;
    QString m_transformResult;
    bool m_transformBusy = false;
    quint64 m_transformGeneration = 0;

    // State captured for debounced / in-flight completion requests.
    QString m_pendingText;
    int m_pendingCursor = -1;
    QString m_lastDocumentText;
    int m_lastCursorPosition = -1;
    quint64 m_requestGeneration = 0;
    qint64 m_lastPreviewEmitMs = 0; // last ghost preview emit; 0 = none this request
    qint64 m_lastTransformPreviewEmitMs = 0; // last transform preview emit; 0 = none this request
    bool m_suppressNextEditTrigger = false;
    bool m_consumingAcceptedChunk = false;
};
