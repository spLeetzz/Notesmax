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

    QString prompt;
    prompt.reserve(clippedPrefix.size() + clippedSuffix.size() + 32);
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

QString stripReasoningTags(const QString &input) {
    static const QRegularExpression thinkBlock(
        QStringLiteral("<think>[\\s\\S]*?</think>"),
        QRegularExpression::CaseInsensitiveOption);
    QString out = input;
    out.remove(thinkBlock);
    const int unclosed = out.indexOf(QStringLiteral("<think>"), 0, Qt::CaseInsensitive);
    if (unclosed < 0)
        return out;
    const QString before = out.left(unclosed);
    QString afterTag = out.mid(unclosed + 7);
    afterTag.replace(QStringLiteral("\r\n"), QStringLiteral("\n"));
    afterTag.replace(QLatin1Char('\r'), QLatin1Char('\n'));
    static const QRegularExpression blankLine(QStringLiteral("\n[ \t]*\n"));
    QRegularExpressionMatch lastMatch;
    bool found = false;
    auto it = blankLine.globalMatch(afterTag);
    while (it.hasNext()) {
        lastMatch = it.next();
        found = true;
    }
    if (!found)
        return before;
    const QString tail = afterTag.mid(lastMatch.capturedEnd());
    if (tail.trimmed().isEmpty())
        return before;
    return before + tail;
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
    if (m_reasoningMode == QStringLiteral("none"))
        return {};
    if (m_reasoningMode == QStringLiteral("minimal") || m_reasoningMode == QStringLiteral("low")
            || m_reasoningMode == QStringLiteral("medium") || m_reasoningMode == QStringLiteral("high")
            || m_reasoningMode == QStringLiteral("xhigh"))
        return m_reasoningMode;
    return m_modelReasoningEfforts.value(m_model.trimmed());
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
        m_lastModelsFetchMs = 0;
    }

    saveSettings();
    dismiss();
    if (valuesChanged) {
        clearLatencyLatch();
        clearNegativeCache();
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

    // Protect stored API key on disk with owner-only read/write permissions.
    if (!m_apiKey.isEmpty() && !settings.fileName().isEmpty()) {
        QFile::setPermissions(settings.fileName(),
                              QFileDevice::ReadOwner | QFileDevice::WriteOwner);
    }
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
                if (part.isObject() && part.toObject().value(QStringLiteral("text")).isString())
                    extracted += part.toObject().value(QStringLiteral("text")).toString();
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
    out.replace(QRegularExpression(QStringLiteral("\\s*[\\x{2014}\\x{2013}]\\s*")), QStringLiteral(", "));
    out.replace(QRegularExpression(QStringLiteral("^,\\s+")), QStringLiteral(", "));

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
            int wordEnd = 0;
            while (wordEnd < out.size() && (out.at(wordEnd).isLetter() || out.at(wordEnd) == QLatin1Char('\'')))
                ++wordEnd;
            const QString firstToken = out.left(wordEnd).toLower();
            const bool tokenEndsAtBoundary = (wordEnd == out.size())
                || out.at(wordEnd).isSpace()
                || !isWordChar(out.at(wordEnd));
            static const QSet<QString> standaloneStarters = {
                QStringLiteral("the"), QStringLiteral("a"), QStringLiteral("an"),
                QStringLiteral("and"), QStringLiteral("or"), QStringLiteral("but"),
                QStringLiteral("is"), QStringLiteral("are"), QStringLiteral("was"),
                QStringLiteral("were"), QStringLiteral("be"), QStringLiteral("been"),
                QStringLiteral("being"), QStringLiteral("to"), QStringLiteral("of"),
                QStringLiteral("in"), QStringLiteral("on"), QStringLiteral("at"),
                QStringLiteral("for"), QStringLiteral("with"), QStringLiteral("from"),
                QStringLiteral("by"), QStringLiteral("about"), QStringLiteral("as"),
                QStringLiteral("into"), QStringLiteral("that"), QStringLiteral("this"),
                QStringLiteral("these"), QStringLiteral("those"), QStringLiteral("it"),
                QStringLiteral("it's"), QStringLiteral("you"), QStringLiteral("you're"),
                QStringLiteral("we"), QStringLiteral("we're"), QStringLiteral("they"),
                QStringLiteral("they're"), QStringLiteral("he"), QStringLiteral("she"),
                QStringLiteral("i"), QStringLiteral("i'm"), QStringLiteral("my"),
                QStringLiteral("your"), QStringLiteral("our"), QStringLiteral("their"),
                QStringLiteral("not"), QStringLiteral("no"), QStringLiteral("do"),
                QStringLiteral("does"), QStringLiteral("did"), QStringLiteral("don't"),
                QStringLiteral("can"), QStringLiteral("can't"), QStringLiteral("could"),
                QStringLiteral("will"), QStringLiteral("won't"), QStringLiteral("would"),
                QStringLiteral("should"), QStringLiteral("must"), QStringLiteral("may"),
                QStringLiteral("have"), QStringLiteral("has"), QStringLiteral("had"),
                QStringLiteral("if"), QStringLiteral("when"), QStringLiteral("where"),
                QStringLiteral("what"), QStringLiteral("why"), QStringLiteral("how"),
                QStringLiteral("who"), QStringLiteral("which"), QStringLiteral("so"),
                QStringLiteral("then"), QStringLiteral("than"), QStringLiteral("just"),
                QStringLiteral("very"), QStringLiteral("more"), QStringLiteral("most"),
                QStringLiteral("all"), QStringLiteral("some"), QStringLiteral("any"),
                QStringLiteral("now"), QStringLiteral("here"), QStringLiteral("there"),
                QStringLiteral("also"), QStringLiteral("still"), QStringLiteral("even"),
                QStringLiteral("only"), QStringLiteral("because"), QStringLiteral("while"),
                QStringLiteral("before"), QStringLiteral("after"), QStringLiteral("use"),
                QStringLiteral("make"), QStringLiteral("get"), QStringLiteral("go"),
                QStringLiteral("take"), QStringLiteral("give"), QStringLiteral("need"),
                QStringLiteral("want"), QStringLiteral("know"), QStringLiteral("think"),
                QStringLiteral("see"), QStringLiteral("work"), QStringLiteral("works"),
                QStringLiteral("help"), QStringLiteral("keep"), QStringLiteral("show"),
            };
            if (firstCh.isUpper() || (tokenEndsAtBoundary && standaloneStarters.contains(firstToken))) {
                out.prepend(QLatin1Char(' '));
            }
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
    int fit = 0;
    for (int i = 1; i <= text.size(); ++i) {
        if (metrics.horizontalAdvance(text.left(i)) > firstLineMaxWidth)
            break;
        fit = i;
    }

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

    connect(reply, &QNetworkReply::finished, this, [this, reply]() {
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

        m_availableModels = models;
        m_modelReasoningEfforts = discoveredEfforts;
        m_lastModelsFetchMs = QDateTime::currentMSecsSinceEpoch();
        saveSettings();
        m_fetchError.clear();
        m_fetchStatus = QStringLiteral("Loaded %1 models").arg(models.size());
        emit availableModelsChanged();
        emit fetchStatusChanged();
    });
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
    if (m_suggestion.isEmpty())
        return {};

    const QString text = m_suggestion;
    m_debounceTimer.stop();
    abortCompletionRequest();
    m_consumingAcceptedChunk = true;
    clearSuggestion();
    return text;
}

QString AiCompleter::takeNextWord() {
    if (m_suggestion.isEmpty())
        return {};

    const QString chunk = extractNextWordChunk(m_suggestion);
    if (chunk.isEmpty())
        return {};

    m_debounceTimer.stop();
    abortCompletionRequest();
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
        {QStringLiteral("stream"), false},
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

    connect(reply, &QNetworkReply::finished, this,
            [this, reply, generation, anchor, prefix, suffix, allowRetry, manual, startedMs,
             hadEffort, isRetry]() {
        const bool isCurrent = (m_completionReply == reply && generation == m_requestGeneration);
        if (m_completionReply == reply)
            m_completionReply = nullptr;

        const QByteArray body = reply->readAll();
        const auto netErr = reply->error();
        const QString errStr = reply->errorString();
        const int httpStatus = reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt();
        reply->deleteLater();

        if (!isCurrent)
            return;

        setLoading(false);

        if (netErr == QNetworkReply::OperationCanceledError)
            return;

        const qint64 elapsedMs = qMax<qint64>(0, QDateTime::currentMSecsSinceEpoch() - startedMs);
        const QString requestText = prefix + suffix;

        if (netErr != QNetworkReply::NoError) {
            if (httpStatus == 400 && allowRetry && hadEffort && body.contains("reasoning_effort")) {
                // Provider rejected the explicit effort: retry once without it
                // instead of negative-caching the spot.
                recordLatency(elapsedMs, manual, false, isRetry);
                sendPendingCompletion(false, manual, true, true);
                return;
            }
            recordLatency(elapsedMs, manual, false);
            const QString fallback = httpStatus > 0
                ? QStringLiteral("HTTP %1: %2").arg(httpStatus).arg(errStr)
                : errStr;
            setLastError(extractApiErrorMessage(body, fallback));
            rememberNegativeCache(requestText, anchor);
            return;
        }

        // Verify caret hasn't moved since this request was dispatched.
        if (m_lastCursorPosition != anchor || m_lastDocumentText.left(anchor) != prefix) {
            recordLatency(elapsedMs, manual, false);
            return;
        }

        QString parseErr;
        const QString rawText = extractCompletionText(body, &parseErr);
        if (!parseErr.isEmpty()) {
            recordLatency(elapsedMs, manual, false);
            setLastError(parseErr);
            rememberNegativeCache(requestText, anchor);
            return;
        }

        setLastError(QString());
        const QString cleaned = sanitizeSuggestion(rawText, prefix, suffix);
        if (!cleaned.isEmpty()) {
            recordLatency(elapsedMs, manual, true, isRetry);
            clearMatchingNegativeCache(requestText, anchor);
            setSuggestion(cleaned, anchor);
        } else if (allowRetry && hadEffort) {
            // Cleaned reply is empty. Retry once, differently: drop reasoning_effort.
            recordLatency(elapsedMs, manual, false);
            sendPendingCompletion(false, manual, true, true);
        } else {
            recordLatency(elapsedMs, manual, false);
            rememberNegativeCache(requestText, anchor);
        }
    });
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

void AiCompleter::clearSuggestion() {
    if (m_suggestion.isEmpty() && m_suggestionAnchor == -1)
        return;
    m_suggestion.clear();
    m_suggestionAnchor = -1;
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

void AiCompleter::abortCompletionRequest() {
    ++m_requestGeneration;
    if (m_completionReply) {
        QNetworkReply *reply = m_completionReply;
        m_completionReply = nullptr;
        reply->abort();
    }
    setLoading(false);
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
