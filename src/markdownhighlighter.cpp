#include "markdownhighlighter.h"

#include <QAbstractTextDocumentLayout>
#include <QColor>
#include <QFont>
#include <QFontMetricsF>
#include <QTextBlock>
#include <QTextBoundaryFinder>
#include <QTextDocument>
#include <QTextLayout>

#include <algorithm>
#include <utility>
#include <vector>

namespace {

bool hasInlineDelimiters(const QString &text) {
    return text.contains(QLatin1Char('*')) || text.contains(QLatin1Char('_'))
        || text.contains(QLatin1Char('[')) || text.contains(QLatin1Char('~'));
}

// Unescaped pipes only: \| is cell text, not a cell boundary.
QList<int> tablePipePositions(const QString &text) {
    QList<int> pipes;
    for (int i = 0; i < text.length(); ++i) {
        if (text.at(i) != QLatin1Char('|'))
            continue;
        int backslashes = 0;
        for (int j = i - 1; j >= 0 && text.at(j) == QLatin1Char('\\'); --j)
            ++backslashes;
        if (backslashes % 2 == 0)
            pipes.append(i);
    }
    return pipes;
}

// A separator cell is only an optional colon, dashes, and an optional colon,
// so a rule like "- - -" or a cell holding just ":" never qualifies.
bool isTableSeparator(const QString &text) {
    static const QRegularExpression separatorRe(QStringLiteral("^\\s*\\|?[\\s:|-]+\\|?\\s*$"));
    static const QRegularExpression cellRe(QStringLiteral("^:?-+:?$"));
    if (!separatorRe.match(text).hasMatch())
        return false;
    const auto cells = text.split(QLatin1Char('|'));
    bool anyCell = false;
    for (int i = 0; i < cells.size(); ++i) {
        const QString cell = cells.at(i).trimmed();
        if (cell.isEmpty()) {
            if (i != 0 && i != cells.size() - 1)
                return false;
            continue;
        }
        if (!cellRe.match(cell).hasMatch())
            return false;
        anyCell = true;
    }
    return anyCell;
}

// Some pipe has non-empty trimmed cells on both sides, as in "| a | b |"
// or "a | b". Heading, quote, fence, and list starts are never headers.
bool isTableHeader(const QString &text) {
    if (MarkdownHighlighter::isThematicBreak(text))
        return false;
    int first = 0;
    while (first < text.length() && text.at(first).isSpace())
        ++first;
    if (first >= text.length())
        return false;
    const QChar firstChar = text.at(first);
    if (firstChar == QLatin1Char('#') || firstChar == QLatin1Char('>')
            || firstChar == QLatin1Char('`') || firstChar == QLatin1Char('~'))
        return false;
    static const QRegularExpression listRe(QStringLiteral("^\\s*(?:[-+*]|\\d+[.)])\\s+"));
    if (listRe.match(text).hasMatch())
        return false;
    const QList<int> pipes = tablePipePositions(text);
    for (int i = 0; i < pipes.size(); ++i) {
        const int pipe = pipes.at(i);
        const int leftStart = i == 0 ? 0 : pipes.at(i - 1) + 1;
        const int rightEnd = i + 1 < pipes.size() ? pipes.at(i + 1) : text.length();
        if (!text.mid(leftStart, pipe - leftStart).trimmed().isEmpty()
                && !text.mid(pipe + 1, rightEnd - pipe - 1).trimmed().isEmpty())
            return true;
    }
    return false;
}

bool isSeparatorForHeader(const QString &header, const QString &separator) {
    if (!isTableHeader(header) || !isTableSeparator(separator))
        return false;
    return qAbs(tablePipePositions(header).size() - tablePipePositions(separator).size()) <= 1;
}

} // namespace

MarkdownHighlighter::MarkdownHighlighter(QTextDocument *document)
    : QSyntaxHighlighter(document) {
    rebuildFormats();
}

// One setter for the whole theme, so a theme change rehighlights once.
void MarkdownHighlighter::setTheme(bool darkMode, const QString &background,
                                   const QString &foreground, const QString &accent,
                                   const QString &codeBackground) {
    if (m_darkMode == darkMode && m_customBackground == background
            && m_customForeground == foreground && m_customAccent == accent
            && m_customCodeBackground == codeBackground)
        return;

    m_darkMode = darkMode;
    m_customBackground = background;
    m_customForeground = foreground;
    m_customAccent = accent;
    m_customCodeBackground = codeBackground;
    rebuildFormats();
    rehighlightAll();
}

// The hidden marker spacing is measured from the document's default font, so
// it has to be remeasured whenever the editor switches typeface.
void MarkdownHighlighter::refreshFont() {
    rebuildFormats();
    rehighlightAll();
}

void MarkdownHighlighter::setSearch(const QString &query, int currentMatchStart) {
    // An edit can carry the painted match away from an offset another match
    // now holds, so the offset matching is not enough to leave things be.
    const bool matchStayed = m_currentMatch.isNull() ? currentMatchStart < 0
                                                     : m_currentMatch.position() == currentMatchStart;
    if (m_searchQuery == query && m_currentMatchStart == currentMatchStart && matchStayed)
        return;
    const bool sameQuery = m_searchQuery == query;
    const QTextBlock left = m_currentMatch.isNull() ? QTextBlock() : m_currentMatch.block();
    m_searchQuery = query;
    if (!sameQuery)
        m_searchPattern = buildSearchPattern(query);
    m_currentMatchStart = currentMatchStart;
    m_currentMatch = QTextCursor();
    if (currentMatchStart >= 0 && document()) {
        m_currentMatch = QTextCursor(document());
        m_currentMatch.setPosition(qBound(0, currentMatchStart, document()->characterCount() - 1));
    }
    if (!sameQuery) {
        rehighlightAll();
        return;
    }

    // Only the current match moved, so restyle just the blocks it left and
    // entered rather than the whole document.
    const QTextBlock entered = m_currentMatch.isNull() ? QTextBlock() : m_currentMatch.block();
    if (left.isValid())
        rehighlightBlock(left);
    if (entered.isValid() && entered != left)
        rehighlightBlock(entered);
}

void MarkdownHighlighter::clearCurrentMatch() {
    m_currentMatchStart = -1;
    m_currentMatch = QTextCursor();
}

// QSyntaxHighlighter::rehighlight() marks the blocks dirty one at a time, and
// a laid-out document redoes layout work for the rest of itself after each
// one, so a full restyle grows with the square of its length: 40 s for a 2 MB
// file. A null page size makes the layout skip that work, so restyle under one
// and lay the document out once when the real size comes back.
//
// That layout has to finish here. Restoring the size only starts a lazy one,
// and Qt Quick's render thread would lay out whatever it reaches first,
// starting the layout's timers from the wrong thread.
void MarkdownHighlighter::rehighlightAll() {
    QTextDocument *doc = document();
    if (!doc) {
        rehighlight();
        return;
    }
    const QSizeF pageSize = doc->pageSize();
    doc->setPageSize(QSizeF(0, 0));
    rehighlight();
    doc->setPageSize(pageSize);
    if (QAbstractTextDocumentLayout *layout = doc->documentLayout())
        layout->documentSize();
}

bool MarkdownHighlighter::isCaretBlock() const {
    if (!document() || m_caret.isNull())
        return false;
    return document()->findBlock(m_caret.position()).blockNumber() == currentBlock().blockNumber();
}

void MarkdownHighlighter::setCaret(int position) {
    if (!document())
        return;

    const int clamped = qBound(0, position, document()->characterCount() - 1);
    if (!m_caret.isNull() && m_caret.position() == clamped)
        return;

    const bool hadCaret = !m_caret.isNull();
    const QTextBlock left = hadCaret ? m_caret.block() : QTextBlock();
    const int oldOffset = hadCaret ? m_caret.positionInBlock() : -1;
    if (!hadCaret) {
        m_caret = QTextCursor(document());
        // Loading a file inserts at the caret, which must not drag it along
        // to the end; the editor reports where it really went.
        m_caret.setKeepPositionOnInsert(true);
    }
    m_caret.setPosition(clamped);

    // Only the lines the caret left and entered can show different markers.
    // Block markers (headings, lists, quotes, checkboxes, wikilink brackets)
    // toggle with the caret line too, so both blocks always rehighlight on
    // a line change; within one line only inline-span crossings matter.
    const QTextBlock entered = m_caret.block();
    const int newOffset = m_caret.positionInBlock();
    if (left != entered) {
        if (left.isValid())
            rehighlightBlock(left);
        if (entered.isValid())
            rehighlightBlock(entered);
        return;
    }

    if (!entered.isValid() || entered.userState() >= InsideFence
            || entered.previous().userState() >= InsideFence)
        return;
    const QString text = entered.text();
    if (!hasInlineDelimiters(text))
        return;
    const QList<InlineMarkup> markup = inlineMarkup(text);
    const bool visibilityChanged = std::any_of(markup.cbegin(), markup.cend(), [&](const InlineMarkup &item) {
        const int start = item.markers[0].start;
        const int end = item.markers[1].start + item.markers[1].length;
        return (oldOffset >= start && oldOffset <= end) != (newOffset >= start && newOffset <= end);
    });
    if (visibilityChanged)
        rehighlightBlock(entered);
}

void MarkdownHighlighter::rebuildFormats() {
    const QColor marker = m_darkMode ? QColor(QStringLiteral("#4f525a"))
                                     : QColor(QStringLiteral("#aeb1b5"));
    const QColor background = !m_customBackground.isEmpty() ? QColor(m_customBackground)
        : (m_darkMode ? QColor(QStringLiteral("#101010")) : QColor(QStringLiteral("#ffffff")));
    const QColor text = !m_customForeground.isEmpty() ? QColor(m_customForeground)
        : (m_darkMode ? QColor(QStringLiteral("#eeeeee")) : QColor(QStringLiteral("#222324")));
    const QColor link = !m_customAccent.isEmpty() ? QColor(m_customAccent)
        : (m_darkMode ? QColor(QStringLiteral("#5584aa")) : QColor(QStringLiteral("#2077b2")));
    const auto blendedTowardBackground = [](const QColor &foreground, const QColor &background,
                                            qreal backgroundShare) {
        const qreal foregroundShare = 1.0 - backgroundShare;
        return QColor(qRound(foreground.red() * foregroundShare + background.red() * backgroundShare),
                      qRound(foreground.green() * foregroundShare
                             + background.green() * backgroundShare),
                      qRound(foreground.blue() * foregroundShare + background.blue() * backgroundShare),
                      qRound(foreground.alpha() * foregroundShare
                             + background.alpha() * backgroundShare));
    };
    // A quote recedes only partway toward the page: far enough to sit behind
    // the prose, near enough to read on the scrim behind the editor.
    const QColor quote = blendedTowardBackground(text, background, 0.35);

    QColor fadedMarker = marker;
    fadedMarker.setAlphaF(0.45);

    m_markerFormat = QTextCharFormat();
    m_markerFormat.setForeground(fadedMarker);

    // A sub-pixel font size combined with a stretch factor used to make these
    // markers occupy (close to) zero space, but that combination deadlocks Qt's
    // font metrics engine on some platforms. Instead, use a normal font size and
    // cancel out its advance width with negative absolute letter-spacing.
    m_hiddenMarkerFormat = QTextCharFormat();
    m_hiddenMarkerFormat.setForeground(background);
    m_hiddenMarkerFormat.setFontPointSize(1.0);

    QFont hiddenFont = document() ? document()->defaultFont() : QFont();
    hiddenFont.setPointSizeF(1.0);
    const qreal charWidth = QFontMetricsF(hiddenFont).horizontalAdvance(QLatin1Char('['));

    m_hiddenMarkerFormat.setFontLetterSpacingType(QFont::AbsoluteSpacing);
    m_hiddenMarkerFormat.setFontLetterSpacing(-charWidth);

    // Headings scale the document font itself, keeping how it is sized
    // (points or pixels), and refreshFont() remeasures them whenever the
    // editor font changes.
    const QFont baseFont = document() ? document()->defaultFont() : QFont();
    const auto scaledHeadingFormat = [&text, &baseFont](qreal scale) {
        QFont font = baseFont;
        if (font.pixelSize() > 0)
            font.setPixelSize(qMax(1, qRound(font.pixelSize() * scale)));
        else
            font.setPointSizeF((font.pointSizeF() > 0.0 ? font.pointSizeF() : 12.0) * scale);
        QTextCharFormat format;
        format.setFont(font);
        format.setForeground(text);
        format.setFontWeight(QFont::Bold);
        return format;
    };
    m_heading1Format = scaledHeadingFormat(1.7);
    m_heading2Format = scaledHeadingFormat(1.4);
    m_heading3Format = scaledHeadingFormat(1.2);
    m_heading4Format = scaledHeadingFormat(1.15);
    m_heading5Format = scaledHeadingFormat(1.05);
    m_heading6Format = scaledHeadingFormat(1.0);

    m_boldFormat = QTextCharFormat();
    m_boldFormat.setFontWeight(QFont::Bold);

    m_italicFormat = QTextCharFormat();
    m_italicFormat.setFontItalic(true);

    m_codeFormat = QTextCharFormat();
    m_codeFormat.setForeground(text);
    // Without a theme panel, code sits on the accent blended toward the
    // page, so it stays distinct from tags, which keep the plain panel.
    m_codeFormat.setBackground(!m_customCodeBackground.isEmpty()
        ? QColor(m_customCodeBackground)
        : blendedTowardBackground(link, background, 0.15));

    // A fence recedes the way a heading's `#` does, over the panel it opens.
    // Off the caret line only the foreground fades: the panel stays, so the
    // fence still reads as part of the code block around it.
    m_fenceFormat = m_codeFormat;
    m_fenceFormat.setForeground(marker);
    m_fadedFenceFormat = m_fenceFormat;
    m_fadedFenceFormat.setForeground(fadedMarker);

    m_tableHeaderFormat = QTextCharFormat();
    m_tableHeaderFormat.setForeground(text);
    m_tableHeaderFormat.setFontWeight(QFont::Bold);
    m_tableHeaderFormat.setBackground(blendedTowardBackground(background, link, 0.15));

    m_quoteFormat = QTextCharFormat();
    m_quoteFormat.setForeground(quote);
    m_quoteFormat.setFontItalic(true);

    m_linkFormat = QTextCharFormat();
    m_linkFormat.setForeground(link);
    m_linkFormat.setFontUnderline(true);

    m_tagFormat = QTextCharFormat();
    m_tagFormat.setForeground(link);
    m_tagFormat.setBackground(
        !m_customCodeBackground.isEmpty() && QColor(m_customCodeBackground).isValid()
            ? QColor(m_customCodeBackground)
            : background);

    m_wikilinkFormat = QTextCharFormat();
    m_wikilinkFormat.setForeground(link);
    m_wikilinkFormat.setFontUnderline(true);

    m_completedTaskFormat = QTextCharFormat();
    m_completedTaskFormat.setForeground(blendedTowardBackground(text, background, 0.5));
    m_completedTaskFormat.setFontStrikeOut(true);

    m_searchFormat = QTextCharFormat();
    m_searchFormat.setBackground(m_darkMode ? QColor(QStringLiteral("#725b18"))
                                            : QColor(QStringLiteral("#ffe58a")));
    m_currentSearchFormat = QTextCharFormat();
    m_currentSearchFormat.setBackground(m_darkMode ? QColor(QStringLiteral("#b36b20"))
                                                   : QColor(QStringLiteral("#ffad42")));
}

void MarkdownHighlighter::highlightBlock(const QString &text) {
    // A fenced run of code is literal from its opening fence through its
    // closing one, so no markup runs inside it. The state rides from block to
    // block, and Qt rehighlights the rest of the document when it changes.
    const int previous = previousBlockState();
    if (previous >= InsideFence) {
        const int fence = previous - InsideFence;
        const bool closing = closesFence(text, fence / 2 + 3,
                                         fence % 2 ? QLatin1Char('~') : QLatin1Char('`'));
        setCurrentBlockState(closing ? Prose : previous);
        // A closing fence shows in full only on the caret line, while the
        // code it ends keeps the code panel either way.
        setFormat(0, text.length(),
                  closing ? (isCaretBlock() ? m_fenceFormat : m_fadedFenceFormat) : m_codeFormat);
        highlightSearch(text);
        return;
    }

    const int opening = openingFenceLength(text);
    if (opening > 0) {
        const bool tildes = text.trimmed().startsWith(QLatin1Char('~'));
        setCurrentBlockState(InsideFence + (opening - 3) * 2 + (tildes ? 1 : 0));
        setFormat(0, text.length(), isCaretBlock() ? m_fenceFormat : m_fadedFenceFormat);
        highlightSearch(text);
        return;
    }
    setCurrentBlockState(Prose);

    if (!text.isEmpty()) {
        highlightMarkers(text);
        if (text.contains(QLatin1Char('`')) || text.contains(QLatin1Char('#'))
            || hasInlineDelimiters(text))
            highlightInline(text);
        if (text.contains(QLatin1Char('|')))
            highlightTable(text);
    }
    highlightSearch(text);
}

// Three or more backticks or tildes, indented at most three spaces. An info
// string may follow, but a backtick fence's may not hold a backtick:
// "```code```" is inline code.
int MarkdownHighlighter::openingFenceLength(const QString &text) {
    static const QRegularExpression openingRe(
        QStringLiteral("^ {0,3}(?:(`{3,})[^`]*|(~{3,}).*)$"));
    const QRegularExpressionMatch match = openingRe.match(text);
    return match.hasMatch() ? int(qMax(match.capturedLength(1), match.capturedLength(2))) : 0;
}

// At least as many of the same fence character as opened it, and nothing after.
bool MarkdownHighlighter::closesFence(const QString &text, int openingLength, QChar marker) {
    static const QRegularExpression closingRe(QStringLiteral("^ {0,3}(`{3,}|~{3,})\\s*$"));
    const QRegularExpressionMatch match = closingRe.match(text);
    return match.hasMatch() && match.capturedLength(1) >= openingLength
        && match.captured(1).at(0) == marker;
}

namespace {

// Each UTF-16 unit case-folded and, for Latin and Greek letters, stripped of
// its canonical diacritics: 'Ț' becomes 't'. Other scripts keep their marks,
// since there they tell letters apart (и and й, か and が), and Hangul
// syllables would fold to their first jamo. Surrogates map to themselves here
// and are folded in pairs by searchFolded.
const char16_t *searchFoldTable() {
    static const std::vector<char16_t> table = [] {
        std::vector<char16_t> folded(0x10000);
        for (int unit = 0; unit < 0x10000; ++unit) {
            const QChar original{char16_t(unit)};
            if (original.isSurrogate()) {
                folded[unit] = char16_t(unit);
                continue;
            }
            const QChar caseFolded = original.toCaseFolded();
            QChar base = caseFolded;
            while (base.decompositionTag() == QChar::Canonical) {
                const QChar next = base.decomposition().at(0);
                if (next.isSurrogate())
                    break;
                base = next.toCaseFolded();
            }
            const bool strips = base.script() == QChar::Script_Latin
                || base.script() == QChar::Script_Greek;
            folded[unit] = strips ? base.unicode() : caseFolded.unicode();
        }
        // A stroke or a missing dot is part of the letter, not a mark on it,
        // so these have no decomposition to strip.
        const std::pair<char16_t, char16_t> plain[] = {
            {u'\u0142', u'l'}, {u'\u0111', u'd'}, {u'\u00f8', u'o'},
            {u'\u0127', u'h'}, {u'\u0131', u'i'}};
        for (char16_t &unit : folded) {
            for (const auto &[from, to] : plain) {
                if (unit == from)
                    unit = to;
            }
        }
        return folded;
    }();
    return table.data();
}

// Romanian is written with ș and ț but much text has the older ş and ţ.
QChar commaBelow(QChar c) {
    if (c == QChar(0x015F))
        return QChar(0x0219);
    if (c == QChar(0x0163))
        return QChar(0x021B);
    return c;
}

// The text folded unit by unit through the table, folding surrogate pairs as
// the single letter each pair encodes, which stays a pair: 𐐀 becomes 𐐨.
QString searchFolded(const QString &text) {
    const char16_t *fold = searchFoldTable();
    const qsizetype size = text.size();
    QString folded(size, Qt::Uninitialized);
    const QChar *source = text.constData();
    QChar *target = folded.data();
    for (qsizetype i = 0; i < size; ++i) {
        const char16_t unit = source[i].unicode();
        if (QChar::isHighSurrogate(unit) && i + 1 < size && source[i + 1].isLowSurrogate()) {
            const char32_t caseFolded = QChar::toCaseFolded(
                QChar::surrogateToUcs4(unit, source[i + 1].unicode()));
            if (QChar::requiresSurrogates(caseFolded)) {
                target[i] = QChar(QChar::highSurrogate(caseFolded));
                target[i + 1] = QChar(QChar::lowSurrogate(caseFolded));
                ++i;
                continue;
            }
        }
        target[i] = QChar(fold[unit]);
    }
    return folded;
}

// NFC-normalized text plus, per output unit, the original span it came
// from. Built grapheme by grapheme (UAX #29 keeps a starter with its
// marks and Hangul jamo together), concatenating per-grapheme NFC and
// merging neighboring graphemes while their combined NFC differs from
// the concatenation (composition can cross a grapheme boundary, e.g.
// two Bengali spacing vowel signs), so the output is that
// concatenation by construction. Unchanged segments map unit-for-unit;
// a changed segment maps every output unit to the whole segment (a
// sub-match inside it inherits the full span).
struct NormalizedWithMap {
    QString text;
    QList<std::pair<int, int>> origSpanPerUnit;
    bool identity = false;
};

NormalizedWithMap normalizeWithMap(const QString &text) {
    const QString whole = text.normalized(QString::NormalizationForm_C);
    if (whole == text)
        return {text, {}, true};
    NormalizedWithMap result;
    result.text.reserve(text.size());
    QTextBoundaryFinder finder(QTextBoundaryFinder::Grapheme, text);
    int start = 0;
    while (start < text.size()) {
        finder.setPosition(start);
        int segEnd = finder.toNextBoundary();
        if (segEnd <= start || segEnd > text.size())
            segEnd = start + 1;
        QString segNorm = text.mid(start, segEnd - start)
                              .normalized(QString::NormalizationForm_C);
        // Composition can still cross a grapheme boundary (e.g. two
        // Bengali spacing vowel signs composing into one letter): merge
        // neighboring graphemes while their combined NFC differs from
        // the concatenation of their individual NFC forms.
        while (segEnd < text.size()) {
            finder.setPosition(segEnd);
            int nextEnd = finder.toNextBoundary();
            if (nextEnd <= segEnd || nextEnd > text.size())
                nextEnd = segEnd + 1;
            const QString nextSeg = text.mid(segEnd, nextEnd - segEnd);
            const QString nextNorm = nextSeg.normalized(QString::NormalizationForm_C);
            const QString merged = text.mid(start, nextEnd - start)
                                   .normalized(QString::NormalizationForm_C);
            if (merged == segNorm + nextNorm)
                break;
            segEnd = nextEnd;
            segNorm = merged;
        }
        const QString segment = text.mid(start, segEnd - start);
        result.text += segNorm;
        if (segNorm == segment) {
            for (int j = start; j < segEnd; ++j)
                result.origSpanPerUnit.append({j, j + 1});
        } else {
            for (int j = 0; j < segNorm.size(); ++j)
                result.origSpanPerUnit.append({start, segEnd});
        }
        start = segEnd;
    }
    Q_ASSERT(result.origSpanPerUnit.size() == result.text.size());
    return result;
}

MarkdownHighlighter::Span spanFor(const NormalizedWithMap &m, qsizetype from, qsizetype len) {
    if (m.identity)
        return {int(from), int(len)};
    const int s = m.origSpanPerUnit.at(from).first;
    const int e = m.origSpanPerUnit.at(from + len - 1).second;
    return {s, e - s};
}

} // namespace

MarkdownHighlighter::SearchPattern MarkdownHighlighter::buildSearchPattern(const QString &query) {
    SearchPattern pattern;
    const QString normalizedQuery = query.normalized(QString::NormalizationForm_C);
    pattern.length = normalizedQuery.size();
    if (pattern.length == 0)
        return pattern;

    pattern.foldedQuery = searchFolded(normalizedQuery);
    // The query's accented letters, case-folded, which the text must match
    // as written rather than folded.
    for (qsizetype i = 0; i < pattern.length; ++i) {
        const QChar unit = normalizedQuery.at(i);
        const QChar caseFolded = unit.toCaseFolded();
        if (!unit.isSurrogate() && pattern.foldedQuery.at(i) != caseFolded)
            pattern.exact.append({i, commaBelow(caseFolded)});
    }
    return pattern;
}

QList<MarkdownHighlighter::Span>
MarkdownHighlighter::findMatchSpans(const QString &text, const SearchPattern &pattern) {
    QList<Span> matches;
    if (pattern.length == 0)
        return matches;

    const NormalizedWithMap norm = normalizeWithMap(text);
    if (norm.text.size() < pattern.length)
        return matches;
    const QString foldedText = searchFolded(norm.text);

    qsizetype from = 0;
    while ((from = foldedText.indexOf(pattern.foldedQuery, from)) >= 0) {
        const bool accentsMatch = std::all_of(
            pattern.exact.cbegin(), pattern.exact.cend(), [&](const auto &letter) {
                return commaBelow(norm.text.at(from + letter.first).toCaseFolded()) == letter.second;
            });
        if (accentsMatch) {
            matches.append(spanFor(norm, from, pattern.length));
            from += pattern.length;
        } else {
            ++from;
        }
    }
    return matches;
}

QList<int> MarkdownHighlighter::findMatches(const QString &text, const QString &query) {
    QList<int> starts;
    if (query.isEmpty())
        return starts;
    // No raw-size pre-check: length gating lives in the normalized guard
    // above, so NFC text can match a longer NFD query (and vice versa).
    for (const Span &span : findMatchSpans(text, buildSearchPattern(query)))
        starts.append(span.start);
    return starts;
}

QList<MarkdownHighlighter::Span>
MarkdownHighlighter::findMatchSpans(const QString &text, const QString &query) {
    if (query.isEmpty())
        return {};
    return findMatchSpans(text, buildSearchPattern(query));
}

QList<MarkdownHighlighter::Span>
MarkdownHighlighter::visibleSearchSpans(const QString &query) const {
    QList<Span> matches;
    const QTextDocument *doc = document();
    if (!doc || query.isEmpty())
        return matches;

    const SearchPattern pattern = buildSearchPattern(query);
    for (QTextBlock block = doc->firstBlock(); block.isValid(); block = block.next()) {
        const QString text = block.text();
        QList<bool> hidden(text.length(), false);
        if (const QTextLayout *layout = block.layout()) {
            for (const QTextLayout::FormatRange &range : layout->formats()) {
                if (range.format != m_hiddenMarkerFormat)
                    continue;
                const int end = qMin(text.length(), range.start + range.length);
                for (int i = qMax(0, range.start); i < end; ++i)
                    hidden[i] = true;
            }
        }
        for (const Span span : findMatchSpans(text, pattern)) {
            bool touchesHidden = false;
            for (int i = span.start; i < span.start + span.length && !touchesHidden; ++i)
                touchesHidden = hidden.at(i);
            if (!touchesHidden)
                matches.append({block.position() + span.start, span.length});
        }
    }
    return matches;
}

QList<int> MarkdownHighlighter::visibleSearchMatches(const QString &query) const {
    QList<int> matches;
    for (const Span &span : visibleSearchSpans(query))
        matches.append(span.start);
    return matches;
}

void MarkdownHighlighter::highlightSearch(const QString &text) {
    if (m_searchPattern.length == 0)
        return;

    for (const Span span : findMatchSpans(text, m_searchPattern)) {
        const int documentStart = currentBlock().position() + span.start;
        const QBrush background = documentStart == m_currentMatchStart
            ? m_currentSearchFormat.background()
            : m_searchFormat.background();
        for (int i = span.start; i < span.start + span.length; ++i) {
            // Hidden-marker characters stay hidden; the visible remainder
            // of the match still paints (a match may start on a marker,
            // e.g. searching "**bold**" — the word paints, markers don't).
            QTextCharFormat format = this->format(i);
            if (format == m_hiddenMarkerFormat)
                continue;
            format.setBackground(background);
            setFormat(i, 1, format);
        }
    }
}

void MarkdownHighlighter::highlightMarkers(const QString &text) {
    int first = 0;
    while (first < text.length() && text.at(first).isSpace())
        ++first;
    if (first >= text.length())
        return;

    const QChar firstChar = text.at(first);
    const bool caretHere = isCaretBlock();
    const QTextCharFormat &markerFmt = caretHere ? m_markerFormat : m_hiddenMarkerFormat;

    if (firstChar == QLatin1Char('#')) {
        static const QRegularExpression headingRe(QStringLiteral("^(\\s{0,3})(#{1,6})(\\s+)(.*)$"));
        const QRegularExpressionMatch heading = headingRe.match(text);
        if (heading.hasMatch()) {
            const QTextCharFormat &headingFormat =
                heading.capturedLength(2) == 1 ? m_heading1Format
                : heading.capturedLength(2) == 2
                    ? m_heading2Format
                    : heading.capturedLength(2) == 3
                        ? m_heading3Format
                        : heading.capturedLength(2) == 4
                            ? m_heading4Format
                            : heading.capturedLength(2) == 5 ? m_heading5Format : m_heading6Format;
            // On the caret line the shown '#' takes the heading's font, so
            // its scaled size (points or pixels) matches the heading text
            // instead of sitting shrunken beside it; its marker foreground
            // is kept. Off the caret line the hidden marker is unchanged.
            QTextCharFormat headingMarkerFormat = markerFmt;
            if (caretHere)
                headingMarkerFormat.setFont(headingFormat.font());
            setFormat(0, heading.capturedLength(1) + heading.capturedLength(2)
                             + heading.capturedLength(3),
                      headingMarkerFormat);
            setFormat(heading.capturedStart(4), heading.capturedLength(4), headingFormat);
            return;
        }
    }

    if (firstChar == QLatin1Char('>')) {
        static const QRegularExpression quoteRe(QStringLiteral("^(\\s*>+\\s?)(.*)$"));
        const QRegularExpressionMatch quote = quoteRe.match(text);
        if (quote.hasMatch()) {
            setFormat(0, quote.capturedLength(1), markerFmt);
            setFormat(quote.capturedStart(2), quote.capturedLength(2), m_quoteFormat);
        }
    }

    if (firstChar == QLatin1Char('-') || firstChar == QLatin1Char('+')
            || firstChar == QLatin1Char('*') || firstChar.isDigit()) {
        static const QRegularExpression listRe(
            QStringLiteral("^(\\s*(?:[-+*]|\\d+[.)])\\s+)(.*)$"));
        const QRegularExpressionMatch list = listRe.match(text);
        if (list.hasMatch())
            setFormat(0, list.capturedLength(1), markerFmt);
    }

    // A done checkbox strikes its text. The checkbox itself uses the
    // caret-gated marker: faded where it can be unticked, hidden elsewhere
    // like the other block markers above.
    if (firstChar == QLatin1Char('-') || firstChar == QLatin1Char('+')
            || firstChar == QLatin1Char('*')) {
        static const QRegularExpression taskRe(
            QStringLiteral("^(\\s*(?:[-+*])\\s+)(\\[(?:[xX]|\\s)\\])(\\s+)(.*)$"));
        const QRegularExpressionMatch task = taskRe.match(text);
        if (task.hasMatch()) {
            setFormat(task.capturedStart(2), task.capturedLength(2), markerFmt);
            if (task.captured(2).at(1) == QLatin1Char('x')
                    || task.captured(2).at(1) == QLatin1Char('X'))
                setFormat(task.capturedStart(4), task.capturedLength(4), m_completedTaskFormat);
        }
    }

    if (isThematicBreak(text))
        setFormat(0, text.length(), markerFmt);
}

// Tables are character formats only. Runs after the inline pass so pipes
// can win over it, in header rows as in data rows, while header cells keep
// markup merged underneath: only hidden markers and code spans are left
// exactly as they were.
void MarkdownHighlighter::highlightTable(const QString &text) {
    const QTextCharFormat &markerFmt = isCaretBlock() ? m_markerFormat : m_hiddenMarkerFormat;
    const QTextBlock block = currentBlock();

    // Header row: the next line is this row's separator.
    const QTextBlock next = block.next();
    if (next.isValid() && isSeparatorForHeader(text, next.text())) {
        const QList<Span> code = codeSpans(text);
        QList<bool> inCode(text.length(), false);
        for (const Span &span : code) {
            for (int i = span.start; i < span.start + span.length; ++i)
                inCode[i] = true;
        }
        QList<bool> isPipe(text.length(), false);
        for (const int pipe : tablePipePositions(text))
            isPipe[pipe] = true;
        for (int i = 0; i < text.length(); ++i) {
            if (inCode.at(i))
                continue;
            QTextCharFormat merged = format(i);
            if (merged == m_hiddenMarkerFormat)
                continue;
            // Pipes take the marker format whole, hidden off the caret
            // line and faded on it, exactly as in data and separator
            // rows; the header bold and panel stay on the cell text.
            if (isPipe.at(i)) {
                setFormat(i, 1, markerFmt);
                continue;
            }
            merged.merge(m_tableHeaderFormat);
            setFormat(i, 1, merged);
        }
        return;
    }

    // Separator row: the previous line is its header.
    const QTextBlock previous = block.previous();
    if (previous.isValid() && previous.userState() < InsideFence
            && isSeparatorForHeader(previous.text(), text)) {
        setFormat(0, text.length(), markerFmt);
        return;
    }

    // Data row: walk back over pipe rows to the separator and its header.
    QTextBlock above = previous;
    while (above.isValid() && above.userState() < InsideFence
           && !isTableSeparator(above.text()) && !tablePipePositions(above.text()).isEmpty()
           && !isThematicBreak(above.text()))
        above = above.previous();
    if (!above.isValid() || above.userState() >= InsideFence || !isTableSeparator(above.text()))
        return;
    const QTextBlock header = above.previous();
    if (!header.isValid() || header.userState() >= InsideFence
            || !isSeparatorForHeader(header.text(), above.text()))
        return;

    const QList<Span> code = codeSpans(text);
    QList<bool> inCode(text.length(), false);
    for (const Span &span : code) {
        for (int i = span.start; i < span.start + span.length; ++i)
            inCode[i] = true;
    }
    for (const int pipe : tablePipePositions(text)) {
        if (!inCode.at(pipe))
            setFormat(pipe, 1, markerFmt);
    }
}

// A line of three or more -, * or _ (spaces allowed between) is a rule, not
// emphasis: "***" and "___" draw a line.
bool MarkdownHighlighter::isThematicBreak(const QString &text) {
    static const QRegularExpression ruleRe(QStringLiteral("^\\s{0,3}([-*_])(?:\\s*\\1){2,}\\s*$"));
    return ruleRe.match(text).hasMatch();
}

void MarkdownHighlighter::highlightInline(const QString &text) {
    // Inline styles merge onto what the block already set, so a heading stays
    // bold and a quote keeps its colour under emphasis. setFormat replaces, so
    // merge one character at a time.
    const auto mergeFormat = [this](int position, const QTextCharFormat &extra) {
        QTextCharFormat merged = format(position);
        merged.merge(extra);
        setFormat(position, 1, merged);
    };

    // Code keeps its own styling even when emphasis or a link encloses it.
    const QList<Span> code = codeSpans(text);
    QList<bool> inCode(text.length(), false);
    for (const Span &span : code) {
        for (int i = span.start; i < span.start + span.length; ++i) {
            mergeFormat(i, m_codeFormat);
            inCode[i] = true;
        }
    }

    // Outer markup first, so what it encloses has the last word: a link inside
    // bold keeps its colour. Strikethrough draws over code too.
    static const QTextCharFormat struck = [] {
        QTextCharFormat format;
        format.setFontStrikeOut(true);
        return format;
    }();
    QList<InlineMarkup> markup = inlineMarkup(text, code);
    std::stable_sort(markup.begin(), markup.end(),
                     [](const InlineMarkup &a, const InlineMarkup &b) {
                         return a.content.length > b.content.length;
                     });
    for (const InlineMarkup &item : markup) {
        const QTextCharFormat &contentFormat =
            item.kind == InlineKind::Bold ? m_boldFormat
            : item.kind == InlineKind::Italic ? m_italicFormat
            : item.kind == InlineKind::Strikethrough ? struck
                                                     : m_linkFormat;
        for (int i = item.content.start; i < item.content.start + item.content.length; ++i) {
            if (!inCode[i] || item.kind == InlineKind::Strikethrough)
                mergeFormat(i, contentFormat);
        }
    }

    // Wikilinks and tags are coloured as a whole, brackets and '#' included,
    // and never inside a code span.
    QList<Span> wikilinks;
    if (text.contains(QLatin1String("[["))) {
        // Manual scan: Qt's PCRE rejects the equivalent regex character class.
        int from = 0;
        while (from < text.size()) {
            const int start = text.indexOf(QLatin1String("[["), from);
            if (start < 0)
                break;
            const int close = text.indexOf(QLatin1String("]]"), start + 2);
            if (close < 0)
                break;
            bool valid = close > start + 2;
            for (int i = start + 2; valid && i < close; ++i) {
                if (text.at(i) == QLatin1Char('[') || text.at(i) == QLatin1Char(']'))
                    valid = false;
            }
            if (!valid) {
                from = start + 2;
                continue;
            }
            const Span whole{start, close + 2 - start};
            int backslashes = 0;
            for (int i = whole.start - 1; i >= 0 && text.at(i) == QLatin1Char('\\'); --i)
                ++backslashes;
            from = close + 2;
            if (backslashes % 2 != 0)
                continue;
            wikilinks.append(whole);
            const bool wikilinkCaretHere = isCaretBlock();
            for (int i = whole.start; i < whole.start + whole.length; ++i) {
                if (inCode[i])
                    continue;
                const bool bracket = i < whole.start + 2
                                     || i >= whole.start + whole.length - 2;
                if (bracket && !wikilinkCaretHere)
                    // Replaced, not merged, as for inline markers below:
                    // a merged hidden format keeps the wikilink's
                    // underline and colour, so it is neither truly
                    // hidden nor recognised as hidden by search.
                    setFormat(i, 1, m_hiddenMarkerFormat);
                else
                    mergeFormat(i, m_wikilinkFormat);
            }
        }
    }

    if (text.contains(QLatin1Char('#'))) {
        static const QRegularExpression tagRe(
            QStringLiteral("#[\\p{L}_][\\p{L}0-9_\\-]*(?:/[\\p{L}0-9_\\-]+)*"),
            QRegularExpression::UseUnicodePropertiesOption);
        QRegularExpressionMatchIterator matches = tagRe.globalMatch(text);
        while (matches.hasNext()) {
            const QRegularExpressionMatch match = matches.next();
            const int start = int(match.capturedStart(0));
            const int length = int(match.capturedLength(0));
            if (start > 0) {
                const QChar before = text.at(start - 1);
                if (before.isLetterOrNumber() || before == QLatin1Char('_')
                        || before == QLatin1Char('#') || before == QLatin1Char('/'))
                    continue;
            }
            int backslashes = 0;
            for (int i = start - 1; i >= 0 && text.at(i) == QLatin1Char('\\'); --i)
                ++backslashes;
            if (backslashes % 2 != 0 || inCode[start])
                continue;
            if (std::any_of(wikilinks.cbegin(), wikilinks.cend(), [start, length](const Span &span) {
                    return start < span.start + span.length && span.start < start + length;
                }))
                continue;
            for (int i = start; i < start + length; ++i) {
                if (!inCode[i])
                    mergeFormat(i, m_tagFormat);
            }
        }
    }

    // Last, so no enclosing style shows a marker that should be hidden.
    const int caret = !m_caret.isNull() && m_caret.block() == currentBlock()
        ? m_caret.positionInBlock() : -1;
    for (const InlineMarkup &item : markup) {
        const bool atCaret = caret >= item.markers[0].start
            && caret <= item.markers[1].start + item.markers[1].length;
        for (const Span &marker : item.markers) {
            if (!atCaret) {
                setFormat(marker.start, marker.length, m_hiddenMarkerFormat);
                continue;
            }
            for (int i = marker.start; i < marker.start + marker.length; ++i)
                mergeFormat(i, m_markerFormat);
        }
    }
}

QList<MarkdownHighlighter::Span> MarkdownHighlighter::codeSpans(const QString &text) {
    QList<Span> spans;
    int from = text.indexOf(QLatin1Char('`'));
    if (from < 0)
        return spans;

    while (from >= 0) {
        int backslashes = 0;
        for (int i = from - 1; i >= 0 && text.at(i) == QLatin1Char('\\'); --i)
            ++backslashes;
        if (backslashes % 2 != 0) {
            from = text.indexOf(QLatin1Char('`'), from + 1);
            continue;
        }

        // Backslashes escape opening backticks in prose, but are literal once
        // inside code, including immediately before the closing backtick.
        const int close = text.indexOf(QLatin1Char('`'), from + 1);
        if (close < 0)
            break;
        if (close == from + 1) {
            from = text.indexOf(QLatin1Char('`'), from + 1);
            continue;
        }
        spans.append({from, close - from + 1});
        from = text.indexOf(QLatin1Char('`'), close + 1);
    }
    return spans;
}

QList<MarkdownHighlighter::InlineMarkup> MarkdownHighlighter::inlineMarkup(const QString &text) {
    if (!hasInlineDelimiters(text))
        return {};
    return inlineMarkup(text, codeSpans(text));
}

QList<MarkdownHighlighter::InlineMarkup> MarkdownHighlighter::inlineMarkup(
    const QString &text, const QList<Span> &code) {
    QList<InlineMarkup> markup;
    const bool hasStar = text.contains(QLatin1Char('*'));
    const bool hasUnderscore = text.contains(QLatin1Char('_'));
    const bool hasBracket = text.contains(QLatin1Char('['));
    const bool hasTilde = text.contains(QLatin1Char('~'));
    if (!hasStar && !hasUnderscore && !hasBracket && !hasTilde)
        return markup;
    if (isThematicBreak(text))
        return markup;

    const auto span = [](const QRegularExpressionMatch &match, int group) {
        return Span{int(match.capturedStart(group)), int(match.capturedLength(group))};
    };

    // Inline code is literal, so a `*`, `_` or `[` inside backticks is not a
    // marker: `default_line_height` keeps its underscores. Markup whose
    // markers land in a code span is dropped; markup that merely wraps one
    // (**bold with `code` inside**) still applies.
    // A backslash escapes a marker, as it does a backtick: \\*literal\\*.
    const auto escaped = [&text](int position) {
        int backslashes = 0;
        for (int i = position - 1; i >= 0 && text.at(i) == QLatin1Char('\\'); --i)
            ++backslashes;
        return backslashes % 2 != 0;
    };
    const auto append = [&](const InlineMarkup &item) {
        for (const Span &marker : item.markers) {
            if (escaped(marker.start))
                return false;
            for (const Span &span : code) {
                if (marker.start < span.start + span.length
                        && span.start < marker.start + marker.length)
                    return false;
            }
        }
        markup.append(item);
        return true;
    };

    // "***word***" is bold and italic at once, as Ctrl+B then Ctrl+I writes it:
    // the outer two asterisks of each run are bold, the inner one italic. Its
    // runs are then masked so the patterns below do not split them again.
    QString unclaimed;
    if (hasStar && text.contains(QLatin1String("***"))) {
        static const QRegularExpression boldItalicRe(
            QStringLiteral("(?<!\\*)\\*\\*\\*(?![\\s*])(.*?[^\\s*])\\*\\*\\*(?!\\*)"));
        QRegularExpressionMatchIterator boldItalicMatches = boldItalicRe.globalMatch(text);
        while (boldItalicMatches.hasNext()) {
            const QRegularExpressionMatch match = boldItalicMatches.next();
            const Span whole = span(match, 0);
            const int end = whole.start + whole.length;
            if (!append({InlineKind::Bold, {whole.start + 2, whole.length - 4},
                         {{whole.start, 2}, {end - 2, 2}}}))
                continue;
            markup.append({InlineKind::Italic, span(match, 1),
                           {{whole.start + 2, 1}, {end - 3, 1}}});
            if (unclaimed.isEmpty())
                unclaimed = text;
            for (int i : {whole.start, whole.start + 1, whole.start + 2, end - 3, end - 2, end - 1})
                unclaimed[i] = QChar::ObjectReplacementCharacter;
        }
    }
    const QString &remaining = unclaimed.isEmpty() ? text : unclaimed;

    // Underscores only delimit emphasis at a word boundary, so identifiers such
    // as snake_case_name read as themselves. Asterisks delimit anywhere.
    if ((hasStar && remaining.contains(QLatin1String("**")))
            || (hasUnderscore && remaining.contains(QLatin1String("__")))) {
        static const QRegularExpression boldRe(
            QStringLiteral("\\*\\*(.+?)\\*\\*|(?<!\\w)__(.+?)__(?!\\w)"),
            QRegularExpression::UseUnicodePropertiesOption);
        QRegularExpressionMatchIterator boldMatches = boldRe.globalMatch(remaining);
        while (boldMatches.hasNext()) {
            const QRegularExpressionMatch match = boldMatches.next();
            const Span whole = span(match, 0);
            const int contentIndex = match.capturedStart(1) >= 0 ? 1 : 2;
            append({InlineKind::Bold, span(match, contentIndex),
                    {{whole.start, 2}, {whole.start + whole.length - 2, 2}}});
        }
    }

    // An asterisk delimiter may not be followed (opening) or preceded
    // (closing) by whitespace, so `* first *important* point` keeps its bullet
    // and `2 * 3 * 4` stays literal instead of pairing stray asterisks.
    if (hasStar || hasUnderscore) {
        static const QRegularExpression italicRe(
            QStringLiteral("(?<!\\*)\\*(?![\\s*])([^*\\n]*[^\\s*])\\*(?!\\*)|(?<!\\w)_([^_\\n]+)_(?!\\w)"),
            QRegularExpression::UseUnicodePropertiesOption);
        QRegularExpressionMatchIterator italicMatches = italicRe.globalMatch(remaining);
        while (italicMatches.hasNext()) {
            const QRegularExpressionMatch match = italicMatches.next();
            const Span whole = span(match, 0);
            const int contentIndex = match.capturedStart(1) >= 0 ? 1 : 2;
            append({InlineKind::Italic, span(match, contentIndex),
                    {{whole.start, 1}, {whole.start + whole.length - 1, 1}}});
        }
    }

    // Exactly two tildes, opening before text and closing after it.
    if (hasTilde && remaining.contains(QLatin1String("~~"))) {
        static const QRegularExpression strikeRe(
            QStringLiteral("(?<!~)~~(?![\\s~])(.*?[^\\s~])~~(?!~)"));
        QRegularExpressionMatchIterator strikeMatches = strikeRe.globalMatch(remaining);
        while (strikeMatches.hasNext()) {
            const QRegularExpressionMatch match = strikeMatches.next();
            const Span whole = span(match, 0);
            append({InlineKind::Strikethrough, span(match, 1),
                    {{whole.start, 2}, {whole.start + whole.length - 2, 2}}});
        }
    }

    if (hasBracket && remaining.contains(QLatin1String("]("))) {
        static const QRegularExpression linkRe(
            QStringLiteral("\\[([^\\]]+)\\]\\(((?:\\\\.|\\([^()]*\\)|[^()])+)\\)"));
        QRegularExpressionMatchIterator linkMatches = linkRe.globalMatch(remaining);
        while (linkMatches.hasNext()) {
            const QRegularExpressionMatch match = linkMatches.next();
            const Span whole = span(match, 0);
            const Span content = span(match, 1);
            const int contentEnd = content.start + content.length;
            append({InlineKind::Link, content,
                    {{whole.start, 1},
                     {contentEnd, whole.start + whole.length - contentEnd}},
                    span(match, 2)});
        }
    }

    return markup;
}

QString MarkdownHighlighter::linkUrlAt(const QString &text, int position) {
    if (position < 0 || position >= text.length())
        return {};

    const QList<InlineMarkup> markup = inlineMarkup(text);
    for (const InlineMarkup &item : markup) {
        if (item.kind != InlineKind::Link
                || position < item.content.start
                || position >= item.content.start + item.content.length) {
            continue;
        }
        // Markdown escapes punctuation in a destination, as the editor does
        // for parentheses; show the URL itself.
        static const QRegularExpression escapedPunctuation(
            QStringLiteral(R"(\\([!-/:-@\[-`{-~]))"));
        return text.mid(item.destination.start, item.destination.length)
            .replace(escapedPunctuation, QStringLiteral("\\1"));
    }
    return {};
}
