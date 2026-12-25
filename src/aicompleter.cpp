#include "aicompleter.h"

#include <QDateTime>
#include <QDir>
#include <QFile>
#include <QFileDevice>
#include <QFontMetricsF>
#include <QJsonArray>
#include <QJsonDocument>
#include <QJsonObject>
#include <QNetworkReply>
#include <QNetworkRequest>
#include <QRegularExpression>
#include <QSet>
#include <QSettings>
#include <QUrl>
#include <memory>

namespace {

constexpr int defaultDebounceMs = 200;
constexpr int completionTimeoutMs = 20000;
constexpr int modelsTimeoutMs = 15000;
constexpr int modelsRefreshIntervalMs = 30 * 60 * 1000;
constexpr int defaultContextTokens = 400;
constexpr int minContextTokens = 50;
constexpr int maxContextTokens = 4000;
constexpr int maxSuggestionChars = 240;
constexpr int minNonWhitespacePrefixChars = 2;
constexpr int latencyLimitMs = 1500;
constexpr int negativeCachePrefixChars = 200;
constexpr int negativeCacheSuffixChars = 8000;

const QString enabledSetting = QStringLiteral("ai/enabled");
const QString mouseFlickSetting = QStringLiteral("ai/mouseFlickAccept");
const QString contextTokensSetting = QStringLiteral("ai/contextTokens");
const QString baseUrlSetting = QStringLiteral("ai/baseUrl");
const QString apiKeySetting = QStringLiteral("ai/apiKey");
const QString modelSetting = QStringLiteral("ai/model");
const QString reasoningCacheSetting = QStringLiteral("ai/modelReasoningEfforts");
const QString reasoningModeSetting = QStringLiteral("ai/reasoningMode");
const QString defaultBaseUrl = QStringLiteral("https://api.openai.com/v1");

QString systemPrompt() {
    return QStringLiteral(
        "Inline autocomplete engine. Output ONLY the text to insert at <CURSOR> (no quotes, fences, commentary, or repeated text).\n"
        "Use ASD-STE100 (Simplified Technical English): simple everyday approved words with one clear meaning and one part of speech, active voice, clear grammar, consistent technical nouns/verbs, and NEVER use em dashes (—) or en dashes (–).\n"
        "Suggest the next 1-4 natural words, or finish the current sentence if obvious. Always output a natural continuation.\n"
        "Start with a leading space if <CURSOR> follows a completed word with no trailing space. Stay on one line.");
}

QString buildUserPrompt(const QString &prefix, const QString &suffix, int contextTokens) {
    const int totalChars = qBound(minContextTokens, contextTokens, maxContextTokens) * 4;
    const int maxPrefixChars = qMax(120, (totalChars * 85) / 100);
    const int maxSuffixChars = qMax(40, totalChars - maxPrefixChars);

    const QString clippedPrefix = prefix.size() > maxPrefixChars
        ? prefix.right(maxPrefixChars)
        : prefix;
    const QString clippedSuffix = suffix.size() > maxSuffixChars
        ? suffix.left(maxSuffixChars)
        : suffix;

    // Document/section context from the clipped prefix: first H1 and the
    // last heading before the cursor. Lines inside ``` fences are ignored.
    QString documentTitle;
    QString lastHeading;
    bool inFence = false;
    const QStringList lines = clippedPrefix.split(QLatin1Char('\n'));
    for (const QString &line : lines) {
        const QString trimmed = line.trimmed();
        if (trimmed.startsWith(QStringLiteral("```"))) {
            inFence = !inFence;
            continue;
        }
        if (inFence)
            continue;
        int hashCount = 0;
        while (hashCount < trimmed.size() && trimmed.at(hashCount) == QLatin1Char('#'))
            ++hashCount;
        if (hashCount < 1 || hashCount > 6)
            continue;
        if (hashCount < trimmed.size() && !trimmed.at(hashCount).isSpace())
            continue;
        QString headingText = trimmed.mid(hashCount).trimmed();
        // Strip an optional ATX closing hash run preceded by whitespace.
        while (headingText.endsWith(QLatin1Char('#'))) {
            int prefixEnd = headingText.size() - 1;
            while (prefixEnd >= 0 && headingText.at(prefixEnd) == QLatin1Char('#'))
                --prefixEnd;
            if (prefixEnd < 0 || !headingText.at(prefixEnd).isSpace())
                break;
            headingText = headingText.left(prefixEnd).trimmed();
        }
        if (headingText.isEmpty())
            continue;
        if (hashCount == 1 && documentTitle.isEmpty())
            documentTitle = headingText;
        lastHeading = headingText;
    }

    QString prompt;
    prompt.reserve(clippedPrefix.size() + clippedSuffix.size() + documentTitle.size()
                   + lastHeading.size() + 64);
    if (!documentTitle.isEmpty())
        prompt += QStringLiteral("Document: %1\n").arg(documentTitle);
    if (!lastHeading.isEmpty() && lastHeading != documentTitle)
        prompt += QStringLiteral("Section: %1\n").arg(lastHeading);
    prompt += QStringLiteral("Complete at <CURSOR>:\n");
    prompt += clippedPrefix;
    prompt += QStringLiteral("<CURSOR>");
    prompt += clippedSuffix;
    return prompt;
}

bool isWordChar(QChar ch) {
    return ch.isLetterOrNumber() || ch == QLatin1Char('_');
}

bool isSentenceTerminator(QChar ch) {
    return ch == QLatin1Char('.') || ch == QLatin1Char('!') || ch == QLatin1Char('?')
        || ch == QChar(0x3002) || ch == QChar(0xFF01) || ch == QChar(0xFF1F);
}

QString normalizeReasoningMode(const QString &mode) {
    const QString clean = mode.trimmed().toLower();
    if (clean == QStringLiteral("none") || clean == QStringLiteral("minimal")
            || clean == QStringLiteral("low") || clean == QStringLiteral("medium")
            || clean == QStringLiteral("high") || clean == QStringLiteral("xhigh"))
        return clean;
    return QStringLiteral("auto");
}

bool isNonChatModelId(const QString &id) {
    const QString lower = id.toLower();
    static const QStringList tokens = {
        QStringLiteral("embedding"), QStringLiteral("tts"), QStringLiteral("whisper"),
        QStringLiteral("moderation"), QStringLiteral("image"), QStringLiteral("dall-e"),
        QStringLiteral("stable-diffusion"), QStringLiteral("realtime"), QStringLiteral("audio"),
        QStringLiteral("translate"),
    };
    for (const QString &token : tokens) {
        if (lower.contains(token))
            return true;
    }
    return false;
}

const QRegularExpression &thinkOpenTagRegex() {
    static const QRegularExpression regex(QStringLiteral("<think(?:ing)?\\b[^>]*>"),
                                          QRegularExpression::CaseInsensitiveOption);
    return regex;
}

const QRegularExpression &thinkCloseTagRegex() {
    static const QRegularExpression regex(QStringLiteral("</think(?:ing)?\\b[^>]*>"),
                                          QRegularExpression::CaseInsensitiveOption);
    return regex;
}

QString stripReasoningTags(const QString &input) {
    static const QRegularExpression thinkBlock(
        QStringLiteral("<think(?:ing)?\\b[^>]*>[\\s\\S]*?</think(?:ing)?\\b[^>]*>"),
        QRegularExpression::CaseInsensitiveOption);
    QString out = input;
    out.remove(thinkBlock);
    // Drop an unclosed block and everything after it: that tail was never
    // previewed and may be reasoning. Same rule as streamingPreviewRaw, so
    // the settled text never resurrects text the preview held back.
    const QRegularExpressionMatch open = thinkOpenTagRegex().match(out);
    if (!open.hasMatch())
        return out;
    return out.left(open.capturedStart());
}

// State shared by the readyRead and finished lambdas of one completion.
struct CompletionStreamState {
    QByteArray buffer; // received bytes not yet terminated by '\n'
    QByteArray allBody; // every byte read, for the on-finished error/fallback paths
    QString rawText; // accumulated choices[0] delta text
    QString errorMessage; // first mid-stream {"error": ...} chunk message
    bool sawDataPayload = false; // a "data:" payload (incl. [DONE]) parsed successfully
    bool sawDone = false; // a data: [DONE] terminator arrived; the stream is complete
    qint64 firstPreviewElapsedMs = -1; // elapsed at first non-empty cleaned preview, or -1
};

void appendStreamContentArray(const QJsonArray &parts, CompletionStreamState *state) {
    for (const QJsonValue &part : parts) {
        if (!part.isObject())
            continue;
        const QJsonObject obj = part.toObject();
        // A present non-"text" type (e.g. "thinking") is not completion text.
        // Parts without a type keep the legacy text-only behaviour.
        if (obj.contains(QStringLiteral("type"))
                && obj.value(QStringLiteral("type")).toString() != QStringLiteral("text"))
            continue;
        state->rawText += obj.value(QStringLiteral("text")).toString();
    }
}

void processStreamPayload(const QString &payloadText, CompletionStreamState *state,
                          bool fromDataLine) {
    const QString payload = payloadText.trimmed();
    if (payload.isEmpty())
        return;
    if (payload == QStringLiteral("[DONE]")) {
        if (fromDataLine)
            state->sawDataPayload = true;
        state->sawDone = true;
        return;
    }

    QJsonParseError parseError{};
    const QJsonDocument doc = QJsonDocument::fromJson(payload.toUtf8(), &parseError);
    if (parseError.error != QJsonParseError::NoError || !doc.isObject())
        return;
    if (fromDataLine)
        state->sawDataPayload = true;

    const QJsonObject root = doc.object();
    const QJsonValue errorValue = root.value(QStringLiteral("error"));
    const bool hasError = errorValue.isObject()
        || (errorValue.isString() && !errorValue.toString().trimmed().isEmpty());
    if (hasError) {
        if (state->errorMessage.isEmpty()) {
            const QString message = errorValue.isObject()
                ? errorValue.toObject().value(QStringLiteral("message")).toString().trimmed()
                : errorValue.toString().trimmed();
            state->errorMessage = message.isEmpty() ? QStringLiteral("Completion error.")
                                                     : message;
        }
        return;
    }

    const QJsonArray choices = root.value(QStringLiteral("choices")).toArray();
    if (choices.isEmpty())
        return;
    const QJsonObject choice = choices.first().toObject();

    // finish_reason is ignored; final sanitization decides. Reasoning
    // fields (delta.reasoning_content / delta.reasoning) are deliberately
    // not read, matching extractCompletionText's content-only behaviour.
    bool handled = false;
    if (choice.value(QStringLiteral("delta")).isObject()) {
        const QJsonObject delta = choice.value(QStringLiteral("delta")).toObject();
        const QJsonValue content = delta.value(QStringLiteral("content"));
        if (content.isString()) {
            handled = true;
            state->rawText += content.toString();
        } else if (content.isArray()) {
            handled = true;
            appendStreamContentArray(content.toArray(), state);
        }
        if (!handled && delta.value(QStringLiteral("text")).isString()) {
            handled = true;
            state->rawText += delta.value(QStringLiteral("text")).toString();
        }
    }
    if (!handled && choice.value(QStringLiteral("text")).isString()) {
        handled = true;
        state->rawText += choice.value(QStringLiteral("text")).toString();
    }
    if (!handled && choice.value(QStringLiteral("message")).isObject()) {
        const QJsonValue content = choice.value(QStringLiteral("message")).toObject()
                                       .value(QStringLiteral("content"));
        if (content.isString()) {
            state->rawText += content.toString();
        } else if (content.isArray()) {
            appendStreamContentArray(content.toArray(), state);
        }
    }
}

void processStreamLine(const QByteArray &rawLine, CompletionStreamState *state) {
    QString line = QString::fromUtf8(rawLine);
    while (line.endsWith(QLatin1Char('\r')) || line.endsWith(QLatin1Char('\n')))
        line.chop(1);
    if (line.startsWith(QLatin1Char(':')))
        return; // SSE comment / ping
    if (line.startsWith(QStringLiteral("data:"))) {
        processStreamPayload(line.mid(5), state, true);
    } else if (line.trimmed().startsWith(QLatin1Char('{'))) {
        // Tolerate bare-JSON-line (NDJSON) providers that omit the data: prefix.
        processStreamPayload(line, state, false);
    }
    // event:, id:, retry: and blank lines carry no content.
}

void drainStreamLines(CompletionStreamState *state, bool flushPartialLine) {
    int newlineIndex = -1;
    while ((newlineIndex = state->buffer.indexOf('\n')) >= 0) {
        const QByteArray line = state->buffer.left(newlineIndex);
        state->buffer.remove(0, newlineIndex + 1);
        processStreamLine(line, state);
    }
    if (flushPartialLine && !state->buffer.isEmpty()) {
        const QByteArray line = state->buffer;
        state->buffer.clear();
        processStreamLine(line, state);
    }
}

QString streamingPreviewRaw(const QString &accumulated) {
    QString out = accumulated;
    // Hold back a trailing fragment that may be a think tag split across
    // chunks ("<thi", "</th", ...); the rest of the tag arrives later.
    static const QStringList thinkTags = {
        QStringLiteral("<think>"), QStringLiteral("</think>"),
        QStringLiteral("<thinking>"), QStringLiteral("</thinking>")};
    int holdback = 0;
    for (const QString &tag : thinkTags) {
        const int maxLen = qMin(tag.size() - 1, out.size());
        for (int len = maxLen; len > holdback; --len) {
            if (tag.startsWith(out.right(len), Qt::CaseInsensitive)) {
                holdback = len;
                break;
            }
        }
    }
    // Also hold back a think-family tag split inside its attributes
    // ("<think attr=" with no closing '>' yet).
    static const QRegularExpression trailingPartialTag(
        QStringLiteral("</?(?:think|thinking)\\b[^>]*$"),
        QRegularExpression::CaseInsensitiveOption);
    const QRegularExpressionMatch partial = trailingPartialTag.match(out);
    if (partial.hasMatch())
        holdback = qMax(holdback, out.size() - partial.capturedStart());
    if (holdback > 0)
        out.chop(holdback);

    // Never preview text from inside an unclosed <think> block. Final
    // sanitization (stripReasoningTags) drops the same tail, so preview
    // and settled text stay monotonic.
    int searchFrom = 0;
    while (searchFrom <= out.size()) {
        const QRegularExpressionMatch open = thinkOpenTagRegex().match(out, searchFrom);
        if (!open.hasMatch())
            break;
        const QRegularExpressionMatch close =
            thinkCloseTagRegex().match(out, open.capturedEnd());
        if (!close.hasMatch())
            return out.left(open.capturedStart());
        searchFrom = close.capturedEnd();
    }
    return out;
}

QString transformInstruction(const QString &preset) {
    const QString key = preset.trimmed();
    if (key == QStringLiteral("rewrite"))
        return QStringLiteral("Rewrite the text to be clearer and more concise.");
    if (key == QStringLiteral("shorten"))
        return QStringLiteral("Shorten the text while keeping its essential meaning.");
    if (key == QStringLiteral("expand"))
        return QStringLiteral("Expand the text with more detail while keeping its meaning.");
    if (key == QStringLiteral("fix"))
        return QStringLiteral("Fix grammar, spelling, and punctuation.");
    if (key.startsWith(QStringLiteral("custom:"))) {
        const QString custom = key.mid(7).trimmed();
        if (!custom.isEmpty())
            return custom;
        return QStringLiteral("Rewrite the text to be clearer and more concise.");
    }
    if (!key.isEmpty())
        return key;
    return QStringLiteral("Rewrite the text to be clearer and more concise.");
}

QString transformSystemPrompt(const QString &preset) {
    return QStringLiteral(
               "You are a writing editor. %1 Output ONLY the transformed text "
               "(no quotes, fences, commentary, or repeated text). "
               "Keep the same language as the input. "
               "Never use em dashes (—) or en dashes (–).")
        .arg(transformInstruction(preset));
}

QString sanitizeTransformResult(const QString &raw) {
    QString out = stripReasoningTags(raw).trimmed();
    if (out.startsWith(QStringLiteral("```"))) {
        const int firstNl = out.indexOf(QLatin1Char('\n'));
        out = firstNl >= 0 ? out.mid(firstNl + 1) : out.mid(3);
        out = out.trimmed();
        if (out.endsWith(QStringLiteral("```")))
            out.chop(3);
        out = out.trimmed();
    }
    if (out.size() >= 2 && out.startsWith(QLatin1Char('"')) && out.endsWith(QLatin1Char('"')))
        out = out.mid(1, out.size() - 2).trimmed();
    return out;
}

QString extractApiErrorMessage(const QByteArray &body, const QString &fallback) {
    const QJsonDocument doc = QJsonDocument::fromJson(body);
    if (doc.isObject()) {
        const QJsonObject root = doc.object();
        const QJsonValue errVal = root.value(QStringLiteral("error"));
        if (errVal.isObject()) {
            const QString msg = errVal.toObject().value(QStringLiteral("message")).toString().trimmed();
            if (!msg.isEmpty())
                return msg;
        } else if (errVal.isString() && !errVal.toString().trimmed().isEmpty()) {
            return errVal.toString().trimmed();
        }
        const QString msg = root.value(QStringLiteral("message")).toString().trimmed();
        if (!msg.isEmpty())
            return msg;
    }
    return fallback;
}

} // namespace

AiCompleter::AiCompleter(QObject *parent)
    : QObject(parent)
    , m_baseUrl(defaultBaseUrl) {
    m_debounceTimer.setSingleShot(true);
    m_debounceTimer.setInterval(defaultDebounceMs);
    connect(&m_debounceTimer, &QTimer::timeout, this, [this]() { sendPendingCompletion(true); });

    m_modelsRefreshTimer.setSingleShot(false);
    m_modelsRefreshTimer.setInterval(modelsRefreshIntervalMs);
    connect(&m_modelsRefreshTimer, &QTimer::timeout, this, &AiCompleter::refreshModelsIfStale);

    loadSettings();
    if (configured()) {
        m_modelsRefreshTimer.start();
        QTimer::singleShot(1500, this, &AiCompleter::refreshModelsIfStale);
    }
}

AiCompleter::~AiCompleter() {
    abortCompletionRequest();
    abortModelsRequest();
    abortTransformRequest();
}

bool AiCompleter::configured() const {
    const QString url = normalizeBaseUrl(m_baseUrl);
    if (url.isEmpty() || m_model.trimmed().isEmpty())
        return false;
    return !m_apiKey.trimmed().isEmpty() || isLocalBaseUrl(url);
}

QVariantList AiCompleter::baseUrlPresets() const {
    auto preset = [](const QString &name, const QString &url, bool needsKey) {
        return QVariantMap{
            {QStringLiteral("name"), name},
            {QStringLiteral("url"), url},
            {QStringLiteral("needsKey"), needsKey},
        };
    };

    return QVariantList{
        preset(QStringLiteral("OpenAI"), QStringLiteral("https://api.openai.com/v1"), true),
        preset(QStringLiteral("OpenRouter"), QStringLiteral("https://openrouter.ai/api/v1"), true),
        preset(QStringLiteral("SubQ"), QStringLiteral("https://api.subq.ai/v1"), true),
        preset(QStringLiteral("Groq"), QStringLiteral("https://api.groq.com/openai/v1"), true),
        preset(QStringLiteral("Cerebras"), QStringLiteral("https://api.cerebras.ai/v1"), true),
        preset(QStringLiteral("Together"), QStringLiteral("https://api.together.xyz/v1"), true),
        preset(QStringLiteral("Fireworks"), QStringLiteral("https://api.fireworks.ai/inference/v1"), true),
        preset(QStringLiteral("DeepSeek"), QStringLiteral("https://api.deepseek.com/v1"), true),
        preset(QStringLiteral("xAI"), QStringLiteral("https://api.x.ai/v1"), true),
        preset(QStringLiteral("Mistral"), QStringLiteral("https://api.mistral.ai/v1"), true),
        preset(QStringLiteral("Gemini"), QStringLiteral("https://generativelanguage.googleapis.com/v1beta/openai"), true),
        preset(QStringLiteral("Ollama"), QStringLiteral("http://localhost:11434/v1"), false),
        preset(QStringLiteral("LM Studio"), QStringLiteral("http://localhost:1234/v1"), false),
    };
}

void AiCompleter::setDebounceMs(int ms) {
    m_debounceTimer.setInterval(qMax(0, ms));
}

void AiCompleter::setEnabled(bool enabled) {
    if (m_enabled == enabled)
        return;
    m_enabled = enabled;
    saveSettings();
    if (!active())
        dismiss();
    clearLatencyLatch();
    clearNegativeCache();
    emit settingsChanged();
}

void AiCompleter::setMouseFlickAccept(bool enabled) {
    if (m_mouseFlickAccept == enabled)
        return;
    m_mouseFlickAccept = enabled;
    saveSettings();
    emit settingsChanged();
}

void AiCompleter::setContextTokens(int tokens) {
    const int bounded = qBound(minContextTokens, tokens, maxContextTokens);
    if (m_contextTokens == bounded)
        return;
    m_contextTokens = bounded;
    saveSettings();
    clearLatencyLatch();
    clearNegativeCache();
    emit settingsChanged();
}

void AiCompleter::setReasoningMode(const QString &mode) {
    const QString normalized = normalizeReasoningMode(mode);
    if (m_reasoningMode == normalized)
        return;
    m_reasoningMode = normalized;
    saveSettings();
    clearLatencyLatch();
    clearNegativeCache();
    emit settingsChanged();
    emit availableModelsChanged();
}

QString AiCompleter::activeReasoningEffort() const {
    const QString normalized = normalizeReasoningMode(m_reasoningMode);
    if (normalized == QStringLiteral("none"))
        return {};
    if (normalized != QStringLiteral("auto"))
        return normalized;
    return m_modelReasoningEfforts.value(m_model.trimmed());
}

QString AiCompleter::effectiveReasoningEffort(const QString &mode, const QString &model) const {
    const QString normalized = normalizeReasoningMode(mode);
    if (normalized == QStringLiteral("none"))
        return {};
    if (normalized != QStringLiteral("auto"))
        return normalized;
    const QString cleanModel = model.trimmed();
    if (!m_draftModelsUrl.isEmpty()) {
        const QString draftEffort = m_draftModelReasoningEfforts.value(cleanModel);
        if (!draftEffort.isEmpty())
            return draftEffort;
    }
    return m_modelReasoningEfforts.value(cleanModel);
}

void AiCompleter::configure(bool enabled, const QString &baseUrl,
                            const QString &apiKey, const QString &model) {
    const QString normalizedUrl = normalizeBaseUrl(baseUrl);
    const QString cleanKey = apiKey.trimmed();
    const QString cleanModel = model.trimmed();
    const QString effectiveUrl = normalizedUrl.isEmpty() ? defaultBaseUrl : normalizedUrl;
    const bool endpointChanged = (m_baseUrl != effectiveUrl);
    const bool valuesChanged = endpointChanged || m_enabled != enabled
                               || m_apiKey != cleanKey || m_model != cleanModel;

    m_enabled = enabled;
    m_baseUrl = effectiveUrl;
    m_apiKey = cleanKey;
    m_model = cleanModel;
    if (endpointChanged) {
        if (!m_draftModelsUrl.isEmpty() && m_draftModelsUrl == effectiveUrl) {
            // A draft /models fetch already loaded this endpoint from the
            // settings dialog: promote it instead of refetching.
            m_availableModels = m_draftAvailableModels;
            m_modelReasoningEfforts = m_draftModelReasoningEfforts;
            m_lastModelsFetchMs = m_draftModelsFetchMs;
        } else {
            m_lastModelsFetchMs = 0;
        }
        m_draftModelsUrl.clear();
        m_draftAvailableModels.clear();
        m_draftModelReasoningEfforts.clear();
        m_draftModelsFetchMs = 0;
    }

    saveSettings();
    dismiss();
    if (valuesChanged) {
        clearLatencyLatch();
        clearNegativeCache();
    }
    if (!m_fetchError.isEmpty() || !m_fetchStatus.isEmpty()) {
        m_fetchError.clear();
        m_fetchStatus.clear();
        emit fetchStatusChanged();
    }
    setLastError(QString());
    if (configured()) {
        if (!m_modelsRefreshTimer.isActive())
            m_modelsRefreshTimer.start();
        if (endpointChanged || m_lastModelsFetchMs == 0)
            refreshModelsIfStale();
    } else {
        m_modelsRefreshTimer.stop();
    }
    emit settingsChanged();
    emit availableModelsChanged();
}

void AiCompleter::loadSettings() {
    QSettings settings;
    m_enabled = settings.value(enabledSetting, true).toBool();
    m_mouseFlickAccept = settings.value(mouseFlickSetting, true).toBool();
    m_contextTokens = qBound(minContextTokens,
                             settings.value(contextTokensSetting, defaultContextTokens).toInt(),
                             maxContextTokens);
    const QString savedUrl = normalizeBaseUrl(settings.value(baseUrlSetting).toString());
    m_baseUrl = savedUrl.isEmpty() ? defaultBaseUrl : savedUrl;
    m_apiKey = settings.value(apiKeySetting).toString().trimmed();
    m_model = settings.value(modelSetting).toString().trimmed();
    m_reasoningMode = normalizeReasoningMode(
        settings.value(reasoningModeSetting, QStringLiteral("auto")).toString());

    m_modelReasoningEfforts.clear();
    const QJsonObject effortObj = QJsonDocument::fromJson(
        settings.value(reasoningCacheSetting).toString().toUtf8()).object();
    for (auto it = effortObj.constBegin(); it != effortObj.constEnd(); ++it) {
        if (it.value().isString() && !it.value().toString().isEmpty())
            m_modelReasoningEfforts.insert(it.key(), it.value().toString());
    }
}

void AiCompleter::saveSettings() {
    QSettings settings;
    const QString fileName = settings.fileName();
    // Tighten a pre-existing config to owner-only BEFORE sync writes
    // new contents (possibly including the API key) into it, so the
    // secret never lands in a world-readable file. Unconditional, not
    // key-only: a stale or later key must never sit in a 0644 file.
    // A not-yet-created file is skipped; umask(077) in main governs it.
    if (!fileName.isEmpty() && QFile::exists(fileName))
        QFile::setPermissions(fileName,
                              QFileDevice::ReadOwner | QFileDevice::WriteOwner);
    settings.setValue(enabledSetting, m_enabled);
    settings.setValue(mouseFlickSetting, m_mouseFlickAccept);
    settings.setValue(contextTokensSetting, m_contextTokens);
    settings.setValue(baseUrlSetting, m_baseUrl);
    settings.setValue(apiKeySetting, m_apiKey);
    settings.setValue(modelSetting, m_model);
    settings.setValue(reasoningModeSetting, m_reasoningMode);

    QJsonObject effortObj;
    for (auto it = m_modelReasoningEfforts.constBegin(); it != m_modelReasoningEfforts.constEnd(); ++it)
        effortObj.insert(it.key(), it.value());
    settings.setValue(reasoningCacheSetting,
                      QString::fromUtf8(QJsonDocument(effortObj).toJson(QJsonDocument::Compact)));
    settings.sync();

    // Re-assert owner-only after sync in case sync (re)created the
    // file (the pre-sync chmod cannot cover a file that did not exist).
    if (!fileName.isEmpty() && QFile::exists(fileName))
        QFile::setPermissions(fileName,
                              QFileDevice::ReadOwner | QFileDevice::WriteOwner);
}

QString AiCompleter::normalizeBaseUrl(const QString &url) {
    QString trimmed = url.trimmed();
    while (trimmed.endsWith(QLatin1Char('/')))
        trimmed.chop(1);
    return trimmed;
}

bool AiCompleter::isLocalBaseUrl(const QString &url) {
    const QUrl parsed(normalizeBaseUrl(url));
    const QString host = parsed.host().toLower();
    return host == QStringLiteral("localhost")
        || host == QStringLiteral("127.0.0.1")
        || host == QStringLiteral("::1")
        || host == QStringLiteral("0.0.0.0")
        || host.endsWith(QStringLiteral(".local"));
}

QString AiCompleter::pickLowestReasoningEffort(const QStringList &efforts) {
    static const QStringList preference = {
        QStringLiteral("none"),
        QStringLiteral("minimal"),
        QStringLiteral("low"),
        QStringLiteral("medium"),
        QStringLiteral("high"),
        QStringLiteral("xhigh"),
    };
    QSet<QString> normalized;
    for (const QString &e : efforts) {
        const QString clean = e.trimmed().toLower();
        if (!clean.isEmpty())
            normalized.insert(clean);
    }
    for (const QString &candidate : preference) {
        if (normalized.contains(candidate))
            return candidate;
    }
    return {};
}

static QString extractModelReasoningEffort(const QJsonObject &item) {
    auto collectStrings = [](const QJsonArray &arr) {
        QStringList out;
        for (const QJsonValue &v : arr) {
            if (v.isString())
                out.append(v.toString());
        }
        return out;
    };

    // Check explicit lists of supported reasoning effort levels exposed by /models.
    const QStringList directListKeys = {
        QStringLiteral("reasoning_efforts"),
        QStringLiteral("supported_reasoning_efforts"),
        QStringLiteral("reasoning_effort_levels"),
    };
    for (const QString &key : directListKeys) {
        if (item.value(key).isArray()) {
            const QString lowest = AiCompleter::pickLowestReasoningEffort(
                collectStrings(item.value(key).toArray()));
            if (!lowest.isEmpty())
                return lowest;
        }
    }

    if (item.value(QStringLiteral("reasoning")).isObject()) {
        const QJsonObject r = item.value(QStringLiteral("reasoning")).toObject();
        for (const QString &key : {QStringLiteral("efforts"), QStringLiteral("supported_efforts"),
                                   QStringLiteral("levels"), QStringLiteral("allowed")}) {
            if (r.value(key).isArray()) {
                const QString lowest = AiCompleter::pickLowestReasoningEffort(
                    collectStrings(r.value(key).toArray()));
                if (!lowest.isEmpty())
                    return lowest;
            }
        }
        if (r.value(QStringLiteral("default_effort")).isString()) {
            const QString def = r.value(QStringLiteral("default_effort")).toString().trimmed().toLower();
            if (!def.isEmpty())
                return def;
        }
    }

    if (item.value(QStringLiteral("capabilities")).isObject()) {
        const QJsonObject cap = item.value(QStringLiteral("capabilities")).toObject();
        for (const QString &key : directListKeys) {
            if (cap.value(key).isArray()) {
                const QString lowest = AiCompleter::pickLowestReasoningEffort(
                    collectStrings(cap.value(key).toArray()));
                if (!lowest.isEmpty())
                    return lowest;
            }
        }
    }

    if (item.value(QStringLiteral("reasoning_effort")).isString()) {
        return item.value(QStringLiteral("reasoning_effort")).toString().trimmed().toLower();
    }

    return {};
}

QStringList AiCompleter::parseModelsResponse(const QByteArray &body, QString *errorOut,
                                             QHash<QString, QString> *reasoningEffortsOut) {
    QJsonParseError parseError{};
    const QJsonDocument doc = QJsonDocument::fromJson(body, &parseError);
    if (parseError.error != QJsonParseError::NoError) {
        if (errorOut)
            *errorOut = QStringLiteral("Invalid JSON response from /models.");
        return {};
    }

    QJsonArray array;
    if (doc.isObject()) {
        const QJsonObject obj = doc.object();
        if (obj.value(QStringLiteral("data")).isArray())
            array = obj.value(QStringLiteral("data")).toArray();
        else if (obj.value(QStringLiteral("models")).isArray())
            array = obj.value(QStringLiteral("models")).toArray();
        else if (obj.contains(QStringLiteral("error"))) {
            if (errorOut)
                *errorOut = extractApiErrorMessage(body, QStringLiteral("Provider returned an error."));
            return {};
        }
    } else if (doc.isArray()) {
        array = doc.array();
    }

    QSet<QString> seen;
    QStringList models;
    for (const QJsonValue &entry : array) {
        QString id;
        QString effort;
        if (entry.isString()) {
            id = entry.toString().trimmed();
        } else if (entry.isObject()) {
            const QJsonObject item = entry.toObject();
            id = item.value(QStringLiteral("id")).toString().trimmed();
            if (id.isEmpty())
                id = item.value(QStringLiteral("name")).toString().trimmed();
            if (!id.isEmpty())
                effort = extractModelReasoningEffort(item);
        }
        if (id.isEmpty() || seen.contains(id) || isNonChatModelId(id))
            continue;
        seen.insert(id);
        models.append(id);
        if (reasoningEffortsOut && !effort.isEmpty())
            reasoningEffortsOut->insert(id, effort);
    }

    models.sort(Qt::CaseInsensitive);
    if (models.isEmpty() && errorOut)
        *errorOut = QStringLiteral("No models returned by endpoint.");
    return models;
}

QString AiCompleter::extractCompletionText(const QByteArray &body, QString *errorOut) {
    QJsonParseError parseError{};
    const QJsonDocument doc = QJsonDocument::fromJson(body, &parseError);
    if (parseError.error != QJsonParseError::NoError || !doc.isObject()) {
        if (errorOut)
            *errorOut = QStringLiteral("Invalid JSON from completion endpoint.");
        return {};
    }

    const QJsonObject root = doc.object();
    if (root.contains(QStringLiteral("error"))) {
        if (errorOut)
            *errorOut = extractApiErrorMessage(body, QStringLiteral("Completion error."));
        return {};
    }

    const QJsonArray choices = root.value(QStringLiteral("choices")).toArray();
    if (choices.isEmpty())
        return {};

    const QJsonObject first = choices.first().toObject();
    QString extracted;
    if (first.value(QStringLiteral("message")).isObject()) {
        const QJsonValue content = first.value(QStringLiteral("message")).toObject()
            .value(QStringLiteral("content"));
        if (content.isString()) {
            extracted = content.toString();
        } else if (content.isArray()) {
            for (const QJsonValue &part : content.toArray()) {
                if (!part.isObject())
                    continue;
                const QJsonObject obj = part.toObject();
                // A present non-"text" type (e.g. "thinking") is not completion
                // text, matching appendStreamContentArray. Parts without a
                // type keep the legacy text-only behaviour.
                if (obj.contains(QStringLiteral("type"))
                        && obj.value(QStringLiteral("type")).toString() != QStringLiteral("text"))
                    continue;
                if (obj.value(QStringLiteral("text")).isString())
                    extracted += obj.value(QStringLiteral("text")).toString();
            }
        }
    } else if (first.value(QStringLiteral("text")).isString()) {
        extracted = first.value(QStringLiteral("text")).toString();
    }

    if (extracted.isEmpty() && first.value(QStringLiteral("finish_reason")).toString() == QStringLiteral("length")) {
        if (errorOut)
            *errorOut = QStringLiteral("Model used all tokens before outputting text.");
    }
    return extracted;
}

QString AiCompleter::sanitizeSuggestion(const QString &raw, const QString &prefix,
                                        const QString &suffix) {
    if (raw.isEmpty())
        return {};

    QString out = stripReasoningTags(raw);
    out.replace(QStringLiteral("\r\n"), QStringLiteral("\n"));
    out.replace(QLatin1Char('\r'), QLatin1Char('\n'));

    // Strip accidental markdown code fences wrapping the whole output.
    if (out.startsWith(QStringLiteral("```"))) {
        const int firstNl = out.indexOf(QLatin1Char('\n'));
        if (firstNl >= 0)
            out = out.mid(firstNl + 1);
        if (out.endsWith(QStringLiteral("```")))
            out.chop(3);
    }

    // Strip accidental <CURSOR> tag echo.
    out.remove(QStringLiteral("<CURSOR>"));

    // Strip leading newlines and continue with the rest of the suggestion.
    // Truncate any multi-line tail at the first remaining newline below.
    while (out.startsWith(QLatin1Char('\n')))
        out.remove(0, 1);
    const int newlineIdx = out.indexOf(QLatin1Char('\n'));
    if (newlineIdx >= 0)
        out = out.left(newlineIdx);

    // Strip matching outer double quotes if the writer wasn't opening a quote.
    if (out.size() >= 2 && out.startsWith(QLatin1Char('"')) && out.endsWith(QLatin1Char('"'))
            && !prefix.endsWith(QLatin1Char('"'))) {
        out = out.mid(1, out.size() - 2);
    }

    // Remove echoed tail of prefix (longest suffix of prefix matching start of out).
    if (!prefix.isEmpty() && !out.isEmpty()) {
        const int maxOverlap = qMin(qMin(prefix.size(), out.size()), 80);
        for (int len = maxOverlap; len >= 2; --len) {
            const int startInPrefix = prefix.size() - len;
            // Only cut at a boundary or whole-tail overlap so we don't eat mid-word syllables.
            const bool boundary = startInPrefix == 0
                || !isWordChar(prefix.at(startInPrefix - 1))
                || !isWordChar(prefix.at(startInPrefix));
            if (boundary && prefix.right(len) == out.left(len)) {
                out = out.mid(len);
                break;
            }
        }
    }

    // Never allow em dashes (—) or en dashes (–) in replies (STE plain style).
    // A suggestion-initial dash is dropped; embedded ones become a comma.
    static const QRegularExpression leadingDashPattern(
        QStringLiteral("^\\s*[\\x{2014}\\x{2013}]+\\s*"));
    static const QRegularExpression dashPattern(
        QStringLiteral("\\s*[\\x{2014}\\x{2013}]+\\s*"));
    out.remove(leadingDashPattern);
    out.replace(dashPattern, QStringLiteral(", "));

    // Avoid duplicate leading whitespace when prefix already ends with whitespace.
    if (!prefix.isEmpty() && prefix.back().isSpace()) {
        while (!out.isEmpty() && out.front() == QLatin1Char(' '))
            out.remove(0, 1);
    } else if (!prefix.isEmpty() && !out.isEmpty() && !out.front().isSpace()) {
        const QChar prevCh = prefix.back();
        const QChar firstCh = out.front();
        const bool prevClosingPunct = prevCh == QLatin1Char('.') || prevCh == QLatin1Char(',')
            || prevCh == QLatin1Char('!') || prevCh == QLatin1Char('?')
            || prevCh == QLatin1Char(':') || prevCh == QLatin1Char(';')
            || prevCh == QLatin1Char(')') || prevCh == QLatin1Char(']');
        if (prevClosingPunct && isWordChar(firstCh)) {
            out.prepend(QLatin1Char(' '));
        } else if (isWordChar(prevCh) && firstCh.isLetter()) {
            // Detect standalone next words when models omit leading space (e.g. "how" + "are you").
            // Only suffix-like fragments that extend the previous word stay glued
            // ("I am writ" + "ing a note"); everything else gets the separating space.
            int wordEnd = 0;
            while (wordEnd < out.size()
                   && (out.at(wordEnd).isLetter() || out.at(wordEnd) == QLatin1Char('\'')))
                ++wordEnd;
            const QString firstToken = out.left(wordEnd).toLower();
            const bool tokenEndsAtBoundary = (wordEnd == out.size())
                || out.at(wordEnd).isSpace()
                || !isWordChar(out.at(wordEnd));
            static const QSet<QString> continuationSuffixes = {
                QStringLiteral("s"), QStringLiteral("es"), QStringLiteral("ed"),
                QStringLiteral("d"), QStringLiteral("ing"), QStringLiteral("ings"),
                QStringLiteral("er"), QStringLiteral("ers"), QStringLiteral("est"),
                QStringLiteral("ly"), QStringLiteral("ies"), QStringLiteral("ied"),
                QStringLiteral("ying"), QStringLiteral("ion"), QStringLiteral("ions"),
                QStringLiteral("tion"), QStringLiteral("tions"), QStringLiteral("en"),
                QStringLiteral("e"), QStringLiteral("y"),
            };
            // Inside an open [[wikilink]] the reply usually finishes the link
            // target, so a lowercase fragment stays glued to the link text.
            const int lastOpen = prefix.lastIndexOf(QStringLiteral("[["));
            const int lastClose = prefix.lastIndexOf(QStringLiteral("]]"));
            const bool inOpenWikilink = lastOpen > lastClose;
            const bool isContinuation = tokenEndsAtBoundary
                && continuationSuffixes.contains(firstToken);
            if (firstCh.isUpper() || (!isContinuation && !inOpenWikilink))
                out.prepend(QLatin1Char(' '));
        }
    }

    // Cap to at most one sentence so chatty models never flood the editor.
    for (int i = 0; i < out.size(); ++i) {
        if (!isSentenceTerminator(out.at(i)))
            continue;
        // Skip decimals like "3.14" or ellipses "...".
        if (out.at(i) == QLatin1Char('.') && i + 1 < out.size()
                && (out.at(i + 1).isDigit() || out.at(i + 1) == QLatin1Char('.'))) {
            continue;
        }
        // Only terminate when followed by whitespace (a second sentence begins).
        if (i + 1 < out.size() && out.at(i + 1).isSpace()) {
            // Avoid cutting on single-letter abbreviations like "e.g. " or "Mr. ".
            int wordLen = 0;
            for (int j = i - 1; j >= 0 && out.at(j).isLetter(); --j)
                ++wordLen;
            if (wordLen >= 3 || out.at(i) != QLatin1Char('.')) {
                out = out.left(i + 1);
                break;
            }
        }
    }

    // Avoid repeating text that already immediately follows the cursor.
    if (!suffix.isEmpty() && !out.isEmpty()) {
        const int maxOverlap = qMin(qMin(suffix.size(), out.size()), 60);
        for (int len = maxOverlap; len >= 2; --len) {
            if (out.right(len) == suffix.left(len)) {
                out.chop(len);
                break;
            }
        }
    }

    // Trim trailing whitespace-only tails.
    while (!out.isEmpty() && out.back().isSpace())
        out.chop(1);

    if (out.size() > maxSuggestionChars) {
        out = out.left(maxSuggestionChars);
        const int lastSpace = out.lastIndexOf(QLatin1Char(' '));
        if (lastSpace > 20)
            out = out.left(lastSpace);
    }

    if (out.trimmed().isEmpty())
        return {};
    return out;
}

QString AiCompleter::extractNextWordChunk(const QString &suggestion) {
    if (suggestion.isEmpty())
        return {};

    int i = 0;
    const int n = suggestion.size();

    // 1. Consume leading spaces.
    while (i < n && suggestion.at(i).isSpace())
        ++i;

    if (i >= n)
        return suggestion;

    // 2. Consume a word (letters/digits/apostrophes/hyphens inside words) or non-space token.
    if (isWordChar(suggestion.at(i))) {
        while (i < n && (isWordChar(suggestion.at(i))
                         || ((suggestion.at(i) == QLatin1Char('\'') || suggestion.at(i) == QLatin1Char('-'))
                             && i + 1 < n && isWordChar(suggestion.at(i + 1))))) {
            ++i;
        }
        // Attach trailing punctuation glued directly to the word (e.g. "world," or "fast.").
        while (i < n && !suggestion.at(i).isSpace() && !isWordChar(suggestion.at(i)))
            ++i;
    } else {
        // Starts with punctuation/symbol — consume until space or next word start.
        while (i < n && !suggestion.at(i).isSpace() && !isWordChar(suggestion.at(i)))
            ++i;
    }

    return suggestion.left(i);
}

QVariantMap AiCompleter::splitInlinePreview(const QString &text, const QFont &font,
                                            qreal firstLineMaxWidth) const {
    if (text.isEmpty() || firstLineMaxWidth <= 0) {
        return {
            {QStringLiteral("firstLine"), text},
            {QStringLiteral("rest"), QString()},
        };
    }

    const QFontMetricsF metrics(font);
    if (metrics.horizontalAdvance(text) <= firstLineMaxWidth) {
        return {
            {QStringLiteral("firstLine"), text},
            {QStringLiteral("rest"), QString()},
        };
    }

    // Find the largest prefix fitting in firstLineMaxWidth, preferring a space boundary.
    int low = 0;
    int high = text.size();
    while (low < high) {
        const int mid = low + (high - low + 1) / 2;
        if (metrics.horizontalAdvance(text.left(mid)) <= firstLineMaxWidth)
            low = mid;
        else
            high = mid - 1;
    }
    const int fit = low;

    if (fit == 0) {
        return {
            {QStringLiteral("firstLine"), QString()},
            {QStringLiteral("rest"), text},
        };
    }

    int splitAt = fit;
    const int lastSpace = text.left(fit).lastIndexOf(QLatin1Char(' '));
    if (lastSpace > 0)
        splitAt = lastSpace + 1;

    return {
        {QStringLiteral("firstLine"), text.left(splitAt)},
        {QStringLiteral("rest"), text.mid(splitAt)},
    };
}

void AiCompleter::refreshModelsIfStale() {
    if (!configured())
        return;
    const qint64 now = QDateTime::currentMSecsSinceEpoch();
    if (m_lastModelsFetchMs > 0 && (now - m_lastModelsFetchMs) < modelsRefreshIntervalMs)
        return;
    fetchModels(m_baseUrl, m_apiKey, false);
}

void AiCompleter::fetchModels(const QString &baseUrl, const QString &apiKey, bool force) {
    const qint64 now = QDateTime::currentMSecsSinceEpoch();
    if (!force && m_fetchingModels)
        return;
    if (!force && m_lastModelsFetchMs > 0 && (now - m_lastModelsFetchMs) < modelsRefreshIntervalMs
            && normalizeBaseUrl(baseUrl) == m_baseUrl && !m_availableModels.isEmpty()) {
        return;
    }

    abortModelsRequest();

    const QString normalized = normalizeBaseUrl(baseUrl);
    if (normalized.isEmpty()) {
        m_fetchError = QStringLiteral("Enter a Base URL first.");
        m_fetchStatus.clear();
        emit fetchStatusChanged();
        return;
    }

    // A fetch for an endpoint other than the saved one is dialog draft state:
    // clear any earlier draft so stale models never linger while loading.
    if (normalized != m_baseUrl) {
        m_draftModelsUrl.clear();
        m_draftAvailableModels.clear();
        m_draftModelReasoningEfforts.clear();
        m_draftModelsFetchMs = 0;
        emit availableModelsChanged();
    }

    const QUrl url(normalized + QStringLiteral("/models"));
    if (!url.isValid() || (url.scheme() != QStringLiteral("http") && url.scheme() != QStringLiteral("https"))) {
        m_fetchError = QStringLiteral("Base URL must start with http:// or https://");
        m_fetchStatus.clear();
        emit fetchStatusChanged();
        return;
    }

    QNetworkRequest req(url);
    req.setTransferTimeout(modelsTimeoutMs);
    req.setHeader(QNetworkRequest::UserAgentHeader, QStringLiteral("notesmax/ai"));
    req.setRawHeader("Accept", "application/json");
    const QString trimmedKey = apiKey.trimmed();
    if (!trimmedKey.isEmpty())
        req.setRawHeader("Authorization", QByteArray("Bearer ") + trimmedKey.toUtf8());

    m_fetchingModels = true;
    m_fetchError.clear();
    m_fetchStatus = QStringLiteral("Fetching models...");
    emit fetchingModelsChanged();
    emit fetchStatusChanged();

    QNetworkReply *reply = m_network.get(req);
    m_modelsReply = reply;

    connect(reply, &QNetworkReply::finished, this, [this, reply, normalized]() {
        const bool isCurrent = (m_modelsReply == reply);
        if (isCurrent)
            m_modelsReply = nullptr;

        const QByteArray body = reply->readAll();
        const auto netErr = reply->error();
        const QString errStr = reply->errorString();
        const int httpStatus = reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt();
        reply->deleteLater();

        if (!isCurrent)
            return;

        m_fetchingModels = false;
        emit fetchingModelsChanged();

        if (netErr != QNetworkReply::NoError) {
            const QString fallback = httpStatus > 0
                ? QStringLiteral("HTTP %1: %2").arg(httpStatus).arg(errStr)
                : errStr;
            m_fetchError = extractApiErrorMessage(body, fallback);
            m_fetchStatus.clear();
            emit fetchStatusChanged();
            return;
        }

        QString parseErr;
        QHash<QString, QString> discoveredEfforts;
        const QStringList models = parseModelsResponse(body, &parseErr, &discoveredEfforts);
        if (!parseErr.isEmpty()) {
            m_fetchError = parseErr;
            m_fetchStatus.clear();
            emit fetchStatusChanged();
            return;
        }

        const qint64 fetchedMs = QDateTime::currentMSecsSinceEpoch();
        if (normalized == m_baseUrl) {
            m_availableModels = models;
            m_modelReasoningEfforts = discoveredEfforts;
            m_lastModelsFetchMs = fetchedMs;
            m_draftModelsUrl.clear();
            m_draftAvailableModels.clear();
            m_draftModelReasoningEfforts.clear();
            m_draftModelsFetchMs = 0;
            saveSettings();
        } else {
            // Draft fetch from the settings dialog: keep the saved endpoint's
            // effort cache and refresh timestamp untouched.
            m_draftModelsUrl = normalized;
            m_draftAvailableModels = models;
            m_draftModelReasoningEfforts = discoveredEfforts;
            m_draftModelsFetchMs = fetchedMs;
        }
        m_fetchError.clear();
        m_fetchStatus = QStringLiteral("Loaded %1 models").arg(models.size());
        emit availableModelsChanged();
        emit fetchStatusChanged();
    });
}

void AiCompleter::clearFetchedModelsDraft() {
    if (m_draftModelsUrl.isEmpty() && m_draftAvailableModels.isEmpty()
            && m_draftModelReasoningEfforts.isEmpty()) {
        return;
    }
    m_draftModelsUrl.clear();
    m_draftAvailableModels.clear();
    m_draftModelReasoningEfforts.clear();
    m_draftModelsFetchMs = 0;
    emit availableModelsChanged();
}

bool AiCompleter::canTriggerAt(const QString &text, int cursorPosition, bool hasSelection,
                               bool manual) const {
    if (!active() || hasSelection)
        return false;
    if (cursorPosition < 0 || cursorPosition > text.size())
        return false;
    if (!manual && m_autoLatencyLimited)
        return false;
    if (!manual && isNegativeCached(text, cursorPosition))
        return false;

    // Require a small amount of context before the cursor.
    int nonSpace = 0;
    for (int i = 0; i < cursorPosition; ++i) {
        if (!text.at(i).isSpace()) {
            if (++nonSpace >= minNonWhitespacePrefixChars)
                break;
        }
    }
    if (nonSpace < minNonWhitespacePrefixChars)
        return false;

    // Don't suggest when editing in the middle of an existing word, except
    // inside an open wikilink where a later completion can hook in.
    if (cursorPosition < text.size() && isWordChar(text.at(cursorPosition))) {
        static const QRegularExpression openWikilink(QStringLiteral("\\[\\[[^\\]]*$"));
        if (!openWikilink.match(text.left(cursorPosition)).hasMatch())
            return false;
    }

    return true;
}

void AiCompleter::onDocumentEdited(const QString &text, int cursorPosition,
                                   bool hasSelection, bool hasFocus) {
    if (m_consumingAcceptedChunk)
        return;

    refreshNegativeCache(text, cursorPosition);

    // Fast path: if the user typed characters that match the start of the active
    // ghost suggestion, consume that prefix immediately with zero flicker and no API call.
    if (!m_suggestion.isEmpty() && !hasSelection
            && m_suggestionAnchor == m_lastCursorPosition
            && cursorPosition > m_lastCursorPosition
            && text.size() - m_lastDocumentText.size() == cursorPosition - m_lastCursorPosition) {
        const int delta = cursorPosition - m_lastCursorPosition;
        const bool beforeMatches = text.left(m_lastCursorPosition)
            == m_lastDocumentText.left(m_lastCursorPosition);
        const bool afterMatches = text.mid(cursorPosition)
            == m_lastDocumentText.mid(m_lastCursorPosition);
        if (beforeMatches && afterMatches) {
            const QString inserted = text.mid(m_lastCursorPosition, delta);
            if (m_suggestion.startsWith(inserted)) {
                // Typed-ahead text consumed: stop any in-flight stream so
                // billing ends; the remaining ghost below stays as previewed.
                abortCompletionRequest();
                setProvisional(false); // stream stopped: frozen preview remainder is settled
                m_lastDocumentText = text;
                m_lastCursorPosition = cursorPosition;
                const QString remaining = m_suggestion.mid(delta);
                if (!remaining.isEmpty()) {
                    setSuggestion(remaining, cursorPosition);
                    return;
                }
                // User typed the entire suggestion manually — clear and schedule next.
                clearSuggestion();
                if (hasFocus && canTriggerAt(text, cursorPosition, hasSelection)) {
                    m_pendingText = text;
                    m_pendingCursor = cursorPosition;
                    m_debounceTimer.start();
                }
                return;
            }
        }
    }

    m_lastDocumentText = text;
    m_lastCursorPosition = cursorPosition;

    abortCompletionRequest();
    clearSuggestion();

    if (m_suppressNextEditTrigger) {
        m_suppressNextEditTrigger = false;
        return;
    }

    if (!hasFocus || !canTriggerAt(text, cursorPosition, hasSelection)) {
        m_debounceTimer.stop();
        return;
    }

    m_pendingText = text;
    m_pendingCursor = cursorPosition;
    m_debounceTimer.start();
}

void AiCompleter::onCursorMoved(const QString &text, int cursorPosition, bool hasSelection) {
    if (m_consumingAcceptedChunk)
        return;

    if (text != m_lastDocumentText) {
        // QQuickTextEdit emits cursorPositionChanged before textChanged during typing.
        // Preserve active suggestions/pending state so onDocumentEdited can run its
        // zero-flicker type-ahead match.
        if (!m_suggestion.isEmpty() || m_debounceTimer.isActive() || m_loading)
            return;
        m_lastDocumentText = text;
        m_lastCursorPosition = cursorPosition;
        return;
    }

    m_lastCursorPosition = cursorPosition;

    if (hasSelection || cursorPosition != m_suggestionAnchor) {
        m_debounceTimer.stop();
        abortCompletionRequest();
        clearSuggestion();
    }
}

void AiCompleter::triggerNow(const QString &text, int cursorPosition, bool hasSelection) {
    m_debounceTimer.stop();
    abortCompletionRequest();
    clearSuggestion();
    m_lastDocumentText = text;
    m_lastCursorPosition = cursorPosition;

    if (!canTriggerAt(text, cursorPosition, hasSelection, true))
        return;

    m_pendingText = text;
    m_pendingCursor = cursorPosition;
    sendPendingCompletion(true, true);
}

void AiCompleter::dismiss() {
    const bool hasSuggestion = !m_suggestion.isEmpty() && m_suggestionAnchor >= 0;
    const bool hasPending = m_loading || m_completionReply || m_debounceTimer.isActive();
    QString cacheText;
    int cacheAnchor = -1;
    if (hasSuggestion) {
        cacheText = m_lastDocumentText;
        cacheAnchor = m_suggestionAnchor;
    } else if (hasPending && m_pendingCursor >= 0) {
        cacheText = m_pendingText;
        cacheAnchor = m_pendingCursor;
    }
    // No ghost and nothing pending: dismissing must not poison the spot
    // (e.g. Main.qml dismisses on selection, and undo dismisses after an
    // accept already consumed the suggestion).
    m_debounceTimer.stop();
    abortCompletionRequest();
    clearSuggestion();
    if (cacheAnchor >= 0)
        rememberNegativeCache(cacheText, cacheAnchor);
}

QString AiCompleter::takeFullSuggestion() {
    if (m_suggestionAnchor != m_lastCursorPosition) {
        clearSuggestion();
        return {};
    }
    if (m_suggestion.isEmpty())
        return {};
    if (m_provisional)
        return {}; // Streamed preview is not settled; leave ghost and request intact.

    const QString text = m_suggestion;
    m_debounceTimer.stop();
    abortCompletionRequest();
    m_consumingAcceptedChunk = true;
    clearSuggestion();
    return text;
}

QString AiCompleter::takeNextWord() {
    if (m_suggestionAnchor != m_lastCursorPosition) {
        clearSuggestion();
        return {};
    }
    if (m_suggestion.isEmpty())
        return {};

    const QString chunk = extractNextWordChunk(m_suggestion);
    if (chunk.isEmpty())
        return {};
    if (m_provisional) {
        // Only a boundary-terminated chunk is stable mid-stream. Never
        // hand back the to-end-of-string partial token as a "word".
        const bool hasBoundary = chunk.size() < m_suggestion.size()
                                 && m_suggestion.at(chunk.size()).isSpace();
        if (!hasBoundary)
            return {};
    }

    m_debounceTimer.stop();
    abortCompletionRequest();
    setProvisional(false); // accepted chunk frozen the stream; remainder is settled
    m_consumingAcceptedChunk = true;

    const QString remaining = m_suggestion.mid(chunk.size());
    if (remaining.isEmpty())
        clearSuggestion();
    else
        setSuggestion(remaining, m_suggestionAnchor + chunk.size());

    return chunk;
}

void AiCompleter::finishAccept(const QString &text, int cursorPosition,
                               bool hasSelection, bool hasFocus) {
    m_consumingAcceptedChunk = false;
    m_lastDocumentText = text;
    m_lastCursorPosition = cursorPosition;
    refreshNegativeCache(text, cursorPosition);
    if (!m_suggestion.isEmpty()) {
        setSuggestion(m_suggestion, cursorPosition);
        return;
    }
    if (hasFocus && canTriggerAt(text, cursorPosition, hasSelection)) {
        m_pendingText = text;
        m_pendingCursor = cursorPosition;
        m_debounceTimer.start();
    }
}

void AiCompleter::sendPendingCompletion(bool allowRetry, bool manual, bool omitReasoningEffort,
                                        bool isRetry) {
    if (!canTriggerAt(m_pendingText, m_pendingCursor, false, manual || isRetry))
        return;

    abortCompletionRequest();

    const QString normalized = normalizeBaseUrl(m_baseUrl);
    const QUrl url(normalized + QStringLiteral("/chat/completions"));
    if (!url.isValid())
        return;

    const QString prefix = m_pendingText.left(m_pendingCursor);
    const QString suffix = m_pendingText.mid(m_pendingCursor);
    const int anchor = m_pendingCursor;
    const qint64 startedMs = QDateTime::currentMSecsSinceEpoch();
    const quint64 generation = ++m_requestGeneration;
    m_lastPreviewEmitMs = 0;

    QJsonArray messages;
    messages.append(QJsonObject{
        {QStringLiteral("role"), QStringLiteral("system")},
        {QStringLiteral("content"), systemPrompt()},
    });
    messages.append(QJsonObject{
        {QStringLiteral("role"), QStringLiteral("user")},
        {QStringLiteral("content"), buildUserPrompt(prefix, suffix, m_contextTokens)},
    });

    QJsonObject payload{
        {QStringLiteral("model"), m_model},
        {QStringLiteral("messages"), messages},
        {QStringLiteral("stream"), true},
    };
    const QString effort = omitReasoningEffort ? QString() : activeReasoningEffort();
    if (!effort.isEmpty())
        payload.insert(QStringLiteral("reasoning_effort"), effort);
    const bool hadEffort = payload.contains(QStringLiteral("reasoning_effort"));

    QNetworkRequest req(url);
    req.setTransferTimeout(completionTimeoutMs);
    req.setHeader(QNetworkRequest::ContentTypeHeader, QStringLiteral("application/json"));
    req.setHeader(QNetworkRequest::UserAgentHeader, QStringLiteral("notesmax/ai"));
    req.setRawHeader("Accept", "application/json");
    if (!m_apiKey.isEmpty())
        req.setRawHeader("Authorization", QByteArray("Bearer ") + m_apiKey.toUtf8());

    setLoading(true);
    QNetworkReply *reply = m_network.post(req, QJsonDocument(payload).toJson(QJsonDocument::Compact));
    m_completionReply = reply;

    // Shared by the readyRead (live preview) and finished (final text)
    // lambdas. allBody keeps the complete body for the existing
    // HTTP-error and non-streaming fallback paths below, which read the
    // body on finished; readyRead consumes each chunk exactly once.
    auto streamState = std::make_shared<CompletionStreamState>();

    connect(reply, &QNetworkReply::readyRead, this,
            [this, reply, generation, anchor, prefix, suffix, startedMs, streamState]() {
        if (generation != m_requestGeneration || m_completionReply != reply)
            return;
        const QByteArray chunk = reply->readAll();
        if (chunk.isEmpty())
            return;
        streamState->allBody.append(chunk);
        streamState->buffer.append(chunk);
        drainStreamLines(streamState.get(), false);
        if (!streamState->sawDone) {
            // Tolerate a final "data: [DONE]" the provider sent without a newline.
            const QByteArray partial = streamState->buffer.trimmed();
            if (partial == "data: [DONE]" || partial == "data:[DONE]") {
                streamState->sawDataPayload = true;
                streamState->sawDone = true;
                streamState->buffer.clear();
            }
        }
        if (streamState->sawDone) {
            // SSE [DONE] is terminal even if the provider keeps the socket open.
            // Aborting now finishes the reply; finished() treats this as success.
            reply->abort();
            return;
        }

        if (streamState->rawText.isEmpty() || m_lastCursorPosition != anchor
                || m_lastDocumentText.left(anchor) != prefix)
            return;
        // Coalesce previews to at most one emit per 40ms. Throttled chunks
        // still accumulate in streamState; the next chunk or the finished
        // handler (which always emits the final text) picks up the latest.
        const qint64 nowMs = QDateTime::currentMSecsSinceEpoch();
        if (m_lastPreviewEmitMs > 0 && nowMs - m_lastPreviewEmitMs < 40)
            return;
        const QString cleaned = sanitizeSuggestion(streamingPreviewRaw(streamState->rawText),
                                                   prefix, suffix);
        if (cleaned.isEmpty()) {
            if (m_suggestionAnchor == anchor)
                clearSuggestion();
            return;
        }
        if (cleaned == m_suggestion && m_suggestionAnchor == anchor)
            return;
        if (streamState->firstPreviewElapsedMs < 0)
            streamState->firstPreviewElapsedMs =
                qMax<qint64>(0, nowMs - startedMs);
        m_lastPreviewEmitMs = nowMs;
        setProvisional(true);
        setSuggestion(cleaned, anchor);
    });

    connect(reply, &QNetworkReply::finished, this,
            [this, reply, generation, anchor, prefix, suffix, allowRetry, manual, startedMs,
             hadEffort, isRetry, streamState]() {
        const bool isCurrent = (m_completionReply == reply && generation == m_requestGeneration);
        if (m_completionReply == reply)
            m_completionReply = nullptr;

        // readyRead already consumed earlier chunks; append the remainder
        // once and flush a final line the provider sent without '\n'.
        const QByteArray remainder = reply->readAll();
        if (!remainder.isEmpty()) {
            streamState->allBody.append(remainder);
            streamState->buffer.append(remainder);
        }
        drainStreamLines(streamState.get(), true);
        const QByteArray body = streamState->allBody;
        const auto netErr = reply->error();
        const QString errStr = reply->errorString();
        const int httpStatus = reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt();
        reply->deleteLater();

        if (!isCurrent)
            return;

        setLoading(false);

        const qint64 totalElapsedMs =
            qMax<qint64>(0, QDateTime::currentMSecsSinceEpoch() - startedMs);
        // Latency latch measures time-to-first-preview for streamed
        // requests; non-streamed replies fall back to total elapsed.
        const qint64 elapsedMs = streamState->firstPreviewElapsedMs >= 0
            ? streamState->firstPreviewElapsedMs
            : totalElapsedMs;
        const QString requestText = prefix + suffix;

        if (netErr == QNetworkReply::OperationCanceledError && !streamState->sawDone) {
            // Transfer timeout (or an unexpected cancel) on the current
            // generation: roll back any provisional preview and surface an
            // error instead of leaving a stuck, un-acceptable ghost.
            recordLatency(elapsedMs, manual, false);
            setLastError(QStringLiteral("AI request timed out."));
            if (m_suggestionAnchor == anchor)
                clearSuggestion();
            rememberNegativeCache(requestText, anchor);
            return;
        }
        // We abort the reply ourselves right after reading data: [DONE]; the
        // resulting OperationCanceledError is a successful completion.
        const auto effectiveNetErr =
            (netErr == QNetworkReply::OperationCanceledError && streamState->sawDone)
                ? QNetworkReply::NoError
                : netErr;

        if (effectiveNetErr != QNetworkReply::NoError) {
            if (httpStatus == 400 && allowRetry && hadEffort && body.contains("reasoning_effort")) {
                // Provider rejected the explicit effort: retry once without it
                // instead of negative-caching the spot.
                recordLatency(elapsedMs, manual, false, isRetry);
                if (m_suggestionAnchor == anchor)
                    clearSuggestion();
                sendPendingCompletion(false, manual, true, true);
                return;
            }
            recordLatency(elapsedMs, manual, false);
            const QString fallback = httpStatus > 0
                ? QStringLiteral("HTTP %1: %2").arg(httpStatus).arg(errStr)
                : errStr;
            QString errorText = extractApiErrorMessage(body, fallback);
            if (errorText == fallback && !streamState->errorMessage.isEmpty())
                errorText = streamState->errorMessage;
            setLastError(errorText);
            if (m_suggestionAnchor == anchor)
                clearSuggestion();
            rememberNegativeCache(requestText, anchor);
            return;
        }

        // Verify caret hasn't moved since this request was dispatched.
        if (m_lastCursorPosition != anchor || m_lastDocumentText.left(anchor) != prefix) {
            recordLatency(elapsedMs, manual, false);
            if (m_suggestionAnchor == anchor)
                clearSuggestion();
            return;
        }

        // A mid-stream error chunk (HTTP 200) makes the completion
        // incomplete even if content already streamed: drop the preview
        // exactly like the transport-error path above (no success latency,
        // no negative-cache clear, spot negative-cached instead).
        if (!streamState->errorMessage.isEmpty()) {
            if (allowRetry && hadEffort
                    && streamState->errorMessage.contains(QStringLiteral("reasoning_effort"))) {
                recordLatency(elapsedMs, manual, false, isRetry);
                if (m_suggestionAnchor == anchor)
                    clearSuggestion();
                sendPendingCompletion(false, manual, true, true);
                return;
            }
            recordLatency(elapsedMs, manual, false);
            setLastError(streamState->errorMessage);
            if (m_suggestionAnchor == anchor)
                clearSuggestion();
            rememberNegativeCache(requestText, anchor);
            return;
        }

        QString parseErr;
        QString rawText;
        if (!streamState->rawText.isEmpty()) {
            rawText = streamState->rawText;
        } else if (streamState->sawDataPayload) {
            rawText = {}; // Streamed empty completion; cleaned-empty logic below.
        } else {
            // Provider ignored stream:true and returned a plain JSON body.
            rawText = extractCompletionText(body, &parseErr);
        }
        if (!parseErr.isEmpty()) {
            recordLatency(elapsedMs, manual, false);
            setLastError(parseErr);
            if (m_suggestionAnchor == anchor)
                clearSuggestion();
            rememberNegativeCache(requestText, anchor);
            return;
        }

        setLastError(QString());
        const QString cleaned = sanitizeSuggestion(rawText, prefix, suffix);
        if (!cleaned.isEmpty()) {
            recordLatency(elapsedMs, manual, true, isRetry);
            clearMatchingNegativeCache(requestText, anchor);
            setProvisional(false);
            setSuggestion(cleaned, anchor);
        } else if (allowRetry && hadEffort) {
            // Cleaned reply is empty. Retry once, differently: drop reasoning_effort.
            recordLatency(elapsedMs, manual, false);
            if (m_suggestionAnchor == anchor)
                clearSuggestion();
            sendPendingCompletion(false, manual, true, true);
        } else {
            recordLatency(elapsedMs, manual, false);
            // Retract any live preview the final sanitization emptied.
            if (m_suggestionAnchor == anchor)
                clearSuggestion();
            rememberNegativeCache(requestText, anchor);
        }
    });
}

void AiCompleter::transformSelection(const QString &selectedText, const QString &preset) {
    const QString cleanText = selectedText.trimmed();
    if (cleanText.isEmpty())
        return;
    if (!configured() || !m_enabled) {
        setLastError(tr("AI is not configured."));
        emit transformFinished(false);
        return;
    }
    const int maxSelectionChars = qBound(minContextTokens, m_contextTokens, maxContextTokens) * 4;
    if (cleanText.size() > maxSelectionChars) {
        setLastError(tr("Selection is too large for AI transform."));
        emit transformFinished(false);
        return;
    }

    sendTransformRequest(cleanText, preset);
}

void AiCompleter::sendTransformRequest(const QString &cleanText, const QString &preset,
                                       bool omitReasoningEffort, bool allowRetry) {
    const QString normalized = normalizeBaseUrl(m_baseUrl);
    const QUrl url(normalized + QStringLiteral("/chat/completions"));
    if (!url.isValid()) {
        setLastError(tr("AI is not configured."));
        emit transformFinished(false);
        return;
    }

    abortTransformRequest();
    const quint64 generation = ++m_transformGeneration;
    m_lastTransformPreviewEmitMs = 0;

    QJsonArray messages;
    messages.append(QJsonObject{
        {QStringLiteral("role"), QStringLiteral("system")},
        {QStringLiteral("content"), transformSystemPrompt(preset)},
    });
    messages.append(QJsonObject{
        {QStringLiteral("role"), QStringLiteral("user")},
        {QStringLiteral("content"), cleanText},
    });

    QJsonObject payload{
        {QStringLiteral("model"), m_model},
        {QStringLiteral("messages"), messages},
        {QStringLiteral("stream"), true},
    };
    const QString effort = omitReasoningEffort ? QString() : activeReasoningEffort();
    if (!effort.isEmpty())
        payload.insert(QStringLiteral("reasoning_effort"), effort);
    const bool hadEffort = payload.contains(QStringLiteral("reasoning_effort"));

    QNetworkRequest req(url);
    req.setTransferTimeout(completionTimeoutMs);
    req.setHeader(QNetworkRequest::ContentTypeHeader, QStringLiteral("application/json"));
    req.setHeader(QNetworkRequest::UserAgentHeader, QStringLiteral("notesmax/ai"));
    req.setRawHeader("Accept", "application/json");
    if (!m_apiKey.isEmpty())
        req.setRawHeader("Authorization", QByteArray("Bearer ") + m_apiKey.toUtf8());

    setLastError(QString());
    const bool changed = !m_transformBusy || !m_transformResult.isEmpty();
    m_transformResult.clear();
    m_transformBusy = true;
    if (changed)
        emit transformChanged();

    QNetworkReply *reply = m_network.post(req, QJsonDocument(payload).toJson(QJsonDocument::Compact));
    m_transformReply = reply;

    // Shared by the readyRead (live preview) and finished (final text)
    // lambdas, mirroring the ghost completion path: allBody keeps every
    // byte for the HTTP-error and plain-JSON fallback paths on finished.
    auto streamState = std::make_shared<CompletionStreamState>();

    connect(reply, &QNetworkReply::readyRead, this, [this, reply, generation, streamState]() {
        if (generation != m_transformGeneration || m_transformReply != reply)
            return;
        const QByteArray chunk = reply->readAll();
        if (chunk.isEmpty())
            return;
        streamState->allBody.append(chunk);
        streamState->buffer.append(chunk);
        drainStreamLines(streamState.get(), false);

        if (streamState->rawText.isEmpty())
            return;
        // Live preview only: hold back partial think tags / unclosed blocks
        // and strip closed reasoning. Full sanitizeTransformResult runs
        // once, on the settled text in finished.
        const QString preview = stripReasoningTags(streamingPreviewRaw(streamState->rawText));
        if (preview == m_transformResult)
            return;
        // Coalesce previews to at most one emit per 40ms. Throttled chunks
        // still accumulate in streamState; the next chunk or the finished
        // handler (which always emits the final text) picks up the latest.
        const qint64 nowMs = QDateTime::currentMSecsSinceEpoch();
        if (m_lastTransformPreviewEmitMs > 0 && nowMs - m_lastTransformPreviewEmitMs < 40)
            return;
        m_lastTransformPreviewEmitMs = nowMs;
        m_transformResult = preview;
        emit transformChanged();
    });

    connect(reply, &QNetworkReply::finished, this,
            [this, reply, generation, cleanText, preset, allowRetry, hadEffort, streamState]() {
        const bool isCurrent = (m_transformReply == reply && generation == m_transformGeneration);
        if (m_transformReply == reply)
            m_transformReply = nullptr;

        const QByteArray remainder = reply->readAll();
        if (!remainder.isEmpty()) {
            streamState->allBody.append(remainder);
            streamState->buffer.append(remainder);
        }
        drainStreamLines(streamState.get(), true);
        const QByteArray body = streamState->allBody;
        const auto netErr = reply->error();
        const QString errStr = reply->errorString();
        const int httpStatus = reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt();
        reply->deleteLater();

        if (!isCurrent)
            return;

        if (netErr != QNetworkReply::NoError || httpStatus >= 400) {
            if (httpStatus == 400 && allowRetry && hadEffort
                    && body.contains("reasoning_effort")) {
                // Provider rejected the explicit effort: retry once without
                // it, like the ghost path, instead of surfacing the error.
                sendTransformRequest(cleanText, preset, true, false);
                return;
            }
            const QString fallback = httpStatus > 0
                ? QStringLiteral("HTTP %1: %2").arg(httpStatus).arg(errStr)
                : errStr;
            QString errorText = extractApiErrorMessage(body, fallback);
            if (errorText == fallback && !streamState->errorMessage.isEmpty())
                errorText = streamState->errorMessage;
            setLastError(errorText);
            m_transformResult.clear();
            m_transformBusy = false;
            emit transformChanged();
            emit transformFinished(false);
            return;
        }

        if (!streamState->errorMessage.isEmpty()) {
            if (allowRetry && hadEffort
                    && streamState->errorMessage.contains(QStringLiteral("reasoning_effort"))) {
                sendTransformRequest(cleanText, preset, true, false);
                return;
            }
            setLastError(streamState->errorMessage);
            m_transformResult.clear();
            m_transformBusy = false;
            emit transformChanged();
            emit transformFinished(false);
            return;
        }

        QString parseErr;
        QString rawText;
        if (!streamState->rawText.isEmpty()) {
            rawText = streamState->rawText;
        } else if (streamState->sawDataPayload) {
            rawText = {}; // Streamed empty result; cleaned-empty logic below.
        } else {
            // Provider ignored stream:true and returned a plain JSON body.
            rawText = extractCompletionText(body, &parseErr);
        }
        if (!parseErr.isEmpty()) {
            setLastError(parseErr);
            m_transformResult.clear();
            m_transformBusy = false;
            emit transformChanged();
            emit transformFinished(false);
            return;
        }

        const QString cleaned = sanitizeTransformResult(rawText);
        if (cleaned.isEmpty()) {
            setLastError(QStringLiteral("AI returned an empty result."));
            m_transformResult.clear();
            m_transformBusy = false;
            emit transformChanged();
            emit transformFinished(false);
            return;
        }

        setLastError(QString());
        m_transformResult = cleaned;
        m_transformBusy = false;
        emit transformChanged();
        emit transformFinished(true);
    });
}

void AiCompleter::cancelTransform() {
    const bool wasActive = m_transformBusy || m_transformReply;
    abortTransformRequest();
    ++m_transformGeneration;
    setLastError(QString());
    const bool changed = wasActive || !m_transformResult.isEmpty();
    m_transformResult.clear();
    m_transformBusy = false;
    if (changed)
        emit transformChanged();
    if (wasActive)
        emit transformFinished(false);
}

void AiCompleter::recordLatency(qint64 elapsedMs, bool manual, bool success, bool isRetryLeg) {
    const qint64 elapsed = qMax<qint64>(0, elapsedMs);
    bool changed = (m_lastLatencyMs != elapsed);
    m_lastLatencyMs = elapsed;
    if (elapsed > latencyLimitMs && !m_autoLatencyLimited) {
        m_autoLatencyLimited = true;
        changed = true;
    } else if ((manual || isRetryLeg) && success && elapsed < latencyLimitMs && m_autoLatencyLimited) {
        m_autoLatencyLimited = false;
        changed = true;
    }
    if (changed)
        emit latencyChanged();
}

void AiCompleter::clearLatencyLatch() {
    if (!m_autoLatencyLimited && m_lastLatencyMs == 0)
        return;
    m_autoLatencyLimited = false;
    m_lastLatencyMs = 0;
    emit latencyChanged();
}

void AiCompleter::rememberNegativeCache(const QString &text, int anchor) {
    if (anchor <= 0 || anchor > text.size())
        return;
    m_negativePrefixTail = text.left(anchor).right(negativeCachePrefixChars);
    m_negativeAnchor = anchor;
    m_negativeSuffixAtAnchor = text.mid(anchor).left(negativeCacheSuffixChars);
}

void AiCompleter::clearNegativeCache() {
    m_negativeAnchor = -1;
    m_negativePrefixTail.clear();
    m_negativeSuffixAtAnchor.clear();
}

bool AiCompleter::isNegativeCached(const QString &text, int cursorPosition) const {
    if (m_negativeAnchor < 0 || cursorPosition != m_negativeAnchor)
        return false;
    if (text.size() < m_negativeAnchor)
        return false;
    if (text.left(m_negativeAnchor).right(negativeCachePrefixChars) != m_negativePrefixTail)
        return false;
    return text.mid(m_negativeAnchor).left(negativeCacheSuffixChars) == m_negativeSuffixAtAnchor;
}

void AiCompleter::clearMatchingNegativeCache(const QString &text, int anchor) {
    if (isNegativeCached(text, anchor))
        clearNegativeCache();
}

void AiCompleter::refreshNegativeCache(const QString &text, int cursorPosition) {
    Q_UNUSED(cursorPosition);
    if (m_negativeAnchor < 0)
        return;
    if (text.size() < m_negativeAnchor) {
        clearNegativeCache();
        return;
    }
    if (text.left(m_negativeAnchor).right(negativeCachePrefixChars) != m_negativePrefixTail
            || text.mid(m_negativeAnchor).left(negativeCacheSuffixChars) != m_negativeSuffixAtAnchor)
        clearNegativeCache();
}

void AiCompleter::setSuggestion(const QString &text, int anchor) {
    if (m_suggestion == text && m_suggestionAnchor == anchor)
        return;
    m_suggestion = text;
    m_suggestionAnchor = anchor;
    emit suggestionChanged();
}

void AiCompleter::setProvisional(bool provisional) {
    if (m_provisional == provisional)
        return;
    m_provisional = provisional;
    emit provisionalChanged();
}

void AiCompleter::clearSuggestion() {
    const bool hadSuggestion = !m_suggestion.isEmpty() || m_suggestionAnchor != -1;
    const bool hadProvisional = m_provisional;
    if (!hadSuggestion && !hadProvisional)
        return;
    m_suggestion.clear();
    m_suggestionAnchor = -1;
    m_provisional = false;
    if (hadProvisional)
        emit provisionalChanged();
    if (hadSuggestion)
        emit suggestionChanged();
}

void AiCompleter::setLoading(bool loading) {
    if (m_loading == loading)
        return;
    m_loading = loading;
    emit loadingChanged();
}

void AiCompleter::setLastError(const QString &error) {
    if (m_lastError == error)
        return;
    m_lastError = error;
    emit lastErrorChanged();
}

void AiCompleter::setTransformResult(const QString &result) {
    if (m_transformResult == result)
        return;
    m_transformResult = result;
    emit transformChanged();
}

void AiCompleter::abortCompletionRequest() {
    ++m_requestGeneration;
    if (m_completionReply) {
        QNetworkReply *reply = m_completionReply;
        m_completionReply = nullptr;
        reply->abort();
    }
    setLoading(false);
}

void AiCompleter::abortTransformRequest() {
    ++m_transformGeneration;
    if (m_transformReply) {
        QNetworkReply *reply = m_transformReply;
        m_transformReply = nullptr;
        reply->abort();
    }
}

void AiCompleter::abortModelsRequest() {
    if (m_modelsReply) {
        QNetworkReply *reply = m_modelsReply;
        m_modelsReply = nullptr;
        reply->abort();
    }
    if (m_fetchingModels) {
        m_fetchingModels = false;
        emit fetchingModelsChanged();
    }
}
