import QtQuick
import QtQuick.Controls
import QtQuick.Controls.Material
import QtQuick.Layouts
import QtQuick.Window
import Qt.labs.settings
import "EditorMutations.js" as EditorMutations

ApplicationWindow {
    id: win
    width: 1280
    height: 820
    minimumWidth: 720
    minimumHeight: 520
    visible: true
    title: (backend.modified ? "* " : "") + backend.fileName + " - " + qsTr("Notesmax")

    readonly property bool darkMode: backend.darkMode
    readonly property color pageColor: backend.themeBackground
    readonly property color textColor: backend.themeForeground
    readonly property color mutedColor: darkMode ? "#909191" : "#aeb1b5"
    readonly property color selectionFill: backend.themeSelection
    readonly property color selectionTextColor: backend.themeSelectionForeground
    // The theme's shade for panels, which the search bar, font picker and
    // tooltips sit on.
    readonly property color panelColor: backend.themePanelBackground
    // The desktop's text size knob (GNOME's text-scaling-factor, which
    // `omarchy display text size` drives) anchored so its 12px default leaves
    // the app at the sizes it was designed around, times the user's own
    // text size set with Ctrl+= / Ctrl+- / Ctrl+wheel.
    readonly property real textScale: backend.textScale
    readonly property int editorFontPixelSize: scaledSize(20)
    readonly property int footerHeight: scaledSize(32)
    property bool sidebarOpen: true
    property bool previewOpen: false
    // Alias for previewOpen, for readers that ask for the mode by name.
    readonly property bool previewMode: previewOpen
    onPreviewOpenChanged: {
        // Focus follows visibility once the swap settles; the source
        // editor keeps its caret and selection untouched while hidden.
        if (previewOpen)
            Qt.callLater(function() { previewView.forceActiveFocus(); });
        else
            Qt.callLater(function() { editor.forceActiveFocus(); });
    }
    readonly property int sidebarWidth: sidebarOpen
        ? Math.min(scaledSize(250), Math.round(width * 0.35))
        : 0
    // Inline footer status gets only the space truly left after the
    // buttons and pills in footerStatus, the gaps around the status,
    // and the right-anchored word count (all measured, not a fixed
    // reserve), capped as before. Below a readable minimum there is
    // no honest inline room left — at 720px with the sidebar open the
    // remainder is negative — so the status moves to a chip above the
    // footer instead of running underneath the word count.
    readonly property int footerStatusMinInlineWidth: scaledSize(120)
    readonly property int footerStatusInlineWidth: Math.floor(Math.min(
        scaledSize(360), width / 3,
        Math.max(0, width - sidebarWidth - 12 - footerStatus.width
                 - scaledSize(12) - scaledSize(12) - 12
                 - wordCountLabel.implicitWidth)))
    readonly property bool footerStatusChipMode:
        footerStatusInlineWidth < footerStatusMinInlineWidth
    readonly property string breadcrumbText: {
        var tabs = backend.openTabs;
        var i = backend.activeTabIndex;
        if (i < 0 || i >= tabs.length)
            return "";
        var p = tabs[i].path || tabs[i].title || "";
        var segments = p.startsWith("/") ? [p.split("/").pop()] : p.split("/");
        var lastSegment = segments[segments.length - 1];
        if (lastSegment.toLowerCase().endsWith(".md"))
            segments[segments.length - 1] = lastSegment.slice(0, -3);
        return segments.join(" \u203a ");
    }
    // Never wider than the Flickable's viewport, whatever the floor asks for:
    // a tiling compositor can resize the window below its minimum width.
    readonly property int editorWidth: Math.min(
        Math.round(writerFontMetrics.averageCharacterWidth * 65),
        Math.max(360, (width - sidebarWidth) - Math.round(writerFontMetrics.averageCharacterWidth * 20)),
        Math.max(0, (width - sidebarWidth) - 48))
    property bool closeConfirmed: false
    property bool searchOpen: false
    property bool searchUpdating: false
    property bool searchReplacing: false
    property var searchMatches: []
    property int searchMatchIndex: -1
    property url pendingOpenUrl
    property string pendingAction: ""
    property int pendingCloseTab: -1
    property string pendingDeletePath: ""
    property url pendingDeleteUrl
    property bool replaceOpen: false
    property bool awaitingPendingSave: false
    property int lastWindowVisibility: Window.Windowed

    onVisibilityChanged: {
        if (visibility !== Window.Hidden && visibility !== Window.Minimized)
            lastWindowVisibility = visibility;
    }

    Material.theme: darkMode ? Material.Dark : Material.Light
    Material.accent: backend.themeAccent
    color: pageColor

    onClosing: function(close) {
        if (closeConfirmed || !backend.modified)
            return;

        close.accepted = false;
        pendingAction = "close";
        if (!unsavedChangesDialog.opened)
            unsavedChangesDialog.open();
    }

    function requestOpen(url) {
        var target = url ? url.toString() : "";
        if (target.length > 0 && target === backend.fileUrl.toString()) {
            editor.forceActiveFocus();
            return;
        }
        saveTabCaret();
        if (!backend.modified) {
            backend.open(url);
            return;
        }
        // A filed document auto-saves through Backend's switch guard, so
        // opening another file needs no modal; untitled work and a
        // suspended auto-save keep it.
        if (backend.fileUrl.toString().startsWith("file://")
                && !backend.autoSaveSuspended) {
            backend.openInTab(url);
            return;
        }
        pendingOpenUrl = url;
        pendingAction = "open";
        unsavedChangesDialog.open();
    }

    function completePendingAction() {
        var action = pendingAction;
        pendingAction = "";
        if (action === "close") {
            closeConfirmed = true;
            close();
        } else if (action === "open") {
            backend.open(pendingOpenUrl);
        } else if (action === "closeTab") {
            var idx = pendingCloseTab;
            pendingCloseTab = -1;
            if (pendingOpenUrl.toString().length > 0)
                backend.open(pendingOpenUrl);
            if (idx >= 0)
                backend.closeTab(idx);
        } else if (action === "deletePage") {
            var deletePath = pendingDeletePath;
            var deleteUrl = pendingDeleteUrl;
            pendingDeletePath = "";
            pendingDeleteUrl = "";
            if (closeTabsForPage(deletePath, deleteUrl))
                finishDeletePage(deletePath);
            else
                backend.setStatus(qsTr("Could not close %1; delete cancelled.").arg(deletePath));
        }
    }

    function activateTabAt(index) {
        if (index < 0 || index >= backend.openTabs.length || index === backend.activeTabIndex)
            return;
        // Filed documents auto-save through Backend's switch guard; only
        // unsaved untitled work needs the modal first.
        if (backend.modified && backend.fileUrl.toString().length === 0)
            requestOpen(backend.openTabs[index].url);
        else {
            saveTabCaret();
            backend.activateTab(index);
        }
    }

    property var tabCaretMap: ({})
    property var tabScrollMap: ({})

    function saveTabCaret() {
        var key = backend.fileUrl.toString();
        if (key.length === 0)
            return;
        tabCaretMap[key] = editor.cursorPosition;
        tabScrollMap[key] = editorFlick.contentY;
    }

    function closeTabAt(index) {
        if (index < 0 || index >= backend.openTabs.length)
            return;
        // A closed tab keeps no caret or scroll to restore on a later open;
        // pruned here so the pending-discard path in completePendingAction,
        // which closes through Backend directly, is covered too.
        var closingTab = backend.openTabs[index];
        var closingKey = closingTab && closingTab.url ? closingTab.url.toString() : "";
        if (closingKey.length > 0) {
            delete tabCaretMap[closingKey];
            delete tabScrollMap[closingKey];
        }
        if (index === backend.activeTabIndex && backend.modified
                && backend.fileUrl.toString().length === 0) {
            var nextUrl = "";
            if (index + 1 < backend.openTabs.length)
                nextUrl = backend.openTabs[index + 1].url;
            else if (index > 0)
                nextUrl = backend.openTabs[index - 1].url;
            pendingCloseTab = index;
            pendingOpenUrl = nextUrl;
            pendingAction = "closeTab";
            unsavedChangesDialog.open();
        } else {
            saveTabCaret();
            // Saving above just re-filed the active tab's caret; a tab that
            // is closing keeps neither entry.
            if (closingKey.length > 0) {
                delete tabCaretMap[closingKey];
                delete tabScrollMap[closingKey];
            }
            backend.closeTab(index);
        }
    }

    // Deleting a page from the sidebar routes through here so its tabs
    // close (and are verified gone) before anything unlinks; deleting
    // first would leave the editor watching a missing file and report
    // the user's own delete as an external removal.
    function tabMatchesPage(tab, path, pageUrl) {
        if (!tab)
            return false;
        var targetUrl = pageUrl ? pageUrl.toString() : "";
        if (targetUrl.length > 0 && (tab.fileUrl || "").toString() === targetUrl)
            return true;
        return path && tab.path === path;
    }

    function tabIndexForPage(path, pageUrl) {
        for (var i = 0; i < backend.openTabs.length; ++i) {
            if (tabMatchesPage(backend.openTabs[i], path, pageUrl))
                return i;
        }
        return -1;
    }

    function countTabsForPage(path, pageUrl) {
        var count = 0;
        for (var i = 0; i < backend.openTabs.length; ++i) {
            if (tabMatchesPage(backend.openTabs[i], path, pageUrl))
                ++count;
        }
        return count;
    }

    function closeTabsForPage(path, pageUrl) {
        // Background matches first: closing a non-current tab never
        // consumes a discard-armed switch, so a later active close in
        // the same pass still gets it.
        while (countTabsForPage(path, pageUrl) > 0) {
            var idx = -1;
            for (var i = 0; i < backend.openTabs.length; ++i) {
                if (i !== backend.activeTabIndex
                    && tabMatchesPage(backend.openTabs[i], path, pageUrl)) {
                    idx = i;
                    break;
                }
            }
            if (idx < 0)
                idx = tabIndexForPage(path, pageUrl);
            if (idx < 0)
                break;
            var before = countTabsForPage(path, pageUrl);
            closeTabAt(idx);
            if (countTabsForPage(path, pageUrl) >= before)
                break;
        }
        return countTabsForPage(path, pageUrl) === 0;
    }

    function finishDeletePage(path) {
        if (!backend.vault)
            return;
        if (backend.vault.deletePage(path))
            return;
        backend.vault.refresh();
        backend.setStatus(qsTr("Could not delete %1").arg(path));
    }

    function requestDeletePage(path, pageUrl) {
        if (!path)
            return;
        if (countTabsForPage(path, pageUrl) === 0) {
            finishDeletePage(path);
            return;
        }
        var activeIdx = backend.activeTabIndex;
        if (activeIdx >= 0 && activeIdx < backend.openTabs.length
            && tabMatchesPage(backend.openTabs[activeIdx], path, pageUrl)
            && backend.modified && backend.autoSaveSuspended) {
            pendingDeletePath = path;
            pendingDeleteUrl = pageUrl;
            pendingAction = "deletePage";
            unsavedChangesDialog.open();
            return;
        }
        if (closeTabsForPage(path, pageUrl)) {
            finishDeletePage(path);
            return;
        }
        if (backend.modified) {
            pendingDeletePath = path;
            pendingDeleteUrl = pageUrl;
            pendingAction = "deletePage";
            unsavedChangesDialog.open();
        } else {
            backend.setStatus(qsTr("Could not close %1; delete cancelled.").arg(path));
        }
    }

    // Sidebar visibility rides the same QSettings file as the window
    // geometry Backend restores (the window/* keys). The Settings default
    // applies only when no window/sidebarOpen key is stored; a stored
    // value — including false from any past toggle — is loaded over it
    // and applied in Component.onCompleted.
    Settings {
        id: appSettings
        category: "window"
        property bool sidebarOpen: true
    }

    onSidebarOpenChanged: appSettings.sidebarOpen = sidebarOpen

    FontMetrics {
        id: writerFontMetrics
        font.family: backend.editorFont
        font.pixelSize: win.editorFontPixelSize
    }

    // Every hardcoded size in the interface is expressed at text scale 1.
    function scaledSize(pixels) {
        return Math.max(1, Math.round(pixels * win.textScale));
    }

    function toggleFullScreen() {
        win.visibility = win.visibility === Window.FullScreen
            ? Window.Windowed
            : Window.FullScreen;
    }

    function togglePreview() {
        previewOpen = !previewOpen;
    }

    function toggleGraph() {
        if (graphDialog.opened)
            graphDialog.close();
        else
            graphDialog.openGraph();
    }

    function plainMarkdownInline(text) {
        return text
            .replace(/!\[([^\]]*)\]\([^)]*\)/g, "$1")
            .replace(/\[([^\]]*)\]\([^)]*\)/g, "$1")
            .replace(/\[\[([^\]|]+)(\|[^\]]+)?\]\]/g, "$1")
            .replace(/`([^`]*)`/g, "$1")
            .replace(/\*\*([^*]+)\*\*/g, "$1")
            .replace(/\*([^*]+)\*/g, "$1")
            .replace(/~~([^~]+)~~/g, "$1")
            .replace(/_([^_]+)_/g, "$1");
    }

    function previewRenderedText() {
        return previewView.getText(0, previewView.text.length + 1);
    }

    // Preview renders markdown markers away, so hits are resolved against
    // the rendered document the pointer landed in, then mapped back to the
    // source document for task toggles.
    function previewTaskHitForRenderedLine(renderedLine) {
        var lines = editor.text.split("\n");
        var offset = 0;
        var wanted = renderedLine.trim();
        for (var i = 0; i < lines.length; ++i) {
            var tm = lines[i].match(/^(\s*)([-*+]) \[([ xX])\](\s|$)(.*)$/);
            if (tm && plainMarkdownInline(tm[5]).trim() === wanted) {
                return {kind: "task", checkPos: offset + tm[1].length + 3,
                        checked: tm[3].toLowerCase() === "x", label: qsTr("Toggle task")};
            }
            offset += lines[i].length + 1;
        }
        return null;
    }

    function previewHitAt(x, y) {
        var pos = previewView.positionAt(x, y);
        if (pos < 0)
            return null;
        var rendered = previewRenderedText();
        if (pos > rendered.length)
            pos = rendered.length;
        var lineStart = pos;
        while (lineStart > 0) {
            var prev = rendered.charAt(lineStart - 1);
            if (prev === "\n" || prev === "\u2029")
                break;
            lineStart--;
        }
        var lineEnd = pos;
        while (lineEnd < rendered.length) {
            var cur = rendered.charAt(lineEnd);
            if (cur === "\n" || cur === "\u2029")
                break;
            lineEnd++;
        }
        var line = rendered.slice(lineStart, lineEnd);
        var lineOff = pos - lineStart;
        var m;
        var wre = /\[\[([^\]\n]+)\]\]/g;
        while ((m = wre.exec(line)) !== null) {
            if (lineOff >= m.index && lineOff <= m.index + m[0].length)
                return {kind: "wiki", target: m[1].split("|")[0].trim(),
                        label: m[1].split("|")[0].trim()};
        }
        var tre = /(^|\s)(#[A-Za-z_][\w/-]*)/g;
        while ((m = tre.exec(line)) !== null) {
            var s = m.index + m[1].length;
            if (lineOff >= s && lineOff < s + m[2].length)
                return {kind: "tag", target: m[2], label: m[2]};
        }
        if (lineOff <= 1 && line.trim().length > 0)
            return previewTaskHitForRenderedLine(line);
        return null;
    }

    function applyPreviewHit(hit) {
        if (!hit)
            return false;
        if (hit.kind === "task") {
            var cur = backend.documentText().slice(hit.checkPos, hit.checkPos + 1);
            EditorMutations.replaceRange(editor, hit.checkPos, hit.checkPos + 1,
                                         (cur === "x" || cur === "X") ? " " : "x");
            return true;
        }
        if (hit.kind === "wiki") {
            var clean = hit.target.trim();
            if (clean.length === 0)
                return false;
            var rel = "";
            if (backend.activeTabIndex >= 0 && backend.activeTabIndex < backend.openTabs.length)
                rel = backend.openTabs[backend.activeTabIndex].path || "";
            var resolved = backend.vault ? backend.vault.resolveWikilink(clean, rel) : "";
            if (!resolved) {
                backend.setStatus(qsTr("Page not found: %1").arg(clean));
                return true;
            }
            win.requestOpen("file://" + encodeURI(backend.vault.vaultDir + "/" + resolved));
            return true;
        }
        if (hit.kind === "tag") {
            win.sidebarOpen = true;
            vaultSidebar.applyTagFilter(hit.target);
            vaultSidebar.focusFilter();
            return true;
        }
        return false;
    }

    // Outline positions are source offsets; in preview, jump to the same
    // heading in the rendered document instead of touching the hidden editor.
    function jumpToHeading(position) {
        if (!previewOpen) {
            editor.cursorPosition = position;
            editor.forceActiveFocus();
            return;
        }
        var srcLines = editor.text.split("\n");
        var offset = 0;
        var fenceChar = "";
        var fenceLength = 0;
        var ordinal = 0;
        var title = "";
        for (var i = 0; i < srcLines.length; ++i) {
            var line = srcLines[i];
            var fence = line.match(/^ {0,3}(`{3,}|~{3,})/);
            if (fence) {
                if (fenceChar.length === 0) {
                    fenceChar = fence[1].charAt(0);
                    fenceLength = fence[1].length;
                } else if (fence[1].charAt(0) === fenceChar
                           && fence[1].length >= fenceLength
                           && /^ {0,3}[`~]+\s*$/.test(line)) {
                    fenceChar = "";
                    fenceLength = 0;
                }
            } else if (fenceChar.length === 0) {
                var hm = line.match(/^(#{1,6})\s+(.*)$/);
                if (hm) {
                    if (offset === position) {
                        title = plainMarkdownInline(hm[2].trim()).trim();
                        break;
                    }
                    ordinal++;
                }
            }
            offset += line.length + 1;
        }
        if (title.length === 0) {
            previewView.forceActiveFocus();
            return;
        }
        var rendered = previewRenderedText();
        var renderedStart = 0;
        var seen = 0;
        var targetStart = -1;
        var separators = rendered.split(/([\n\u2029])/);
        for (var j = 0; j < separators.length; j += 2) {
            var rline = separators[j];
            if (rline.trim() === title) {
                if (seen === ordinal) {
                    targetStart = renderedStart;
                    break;
                }
                seen++;
            }
            renderedStart += rline.length + (j + 1 < separators.length
                ? separators[j + 1].length : 0);
        }
        if (targetStart >= 0) {
            previewView.cursorPosition = targetStart;
            var rect = previewView.cursorRectangle;
            editorFlick.scrollTo(Math.max(0, editor.y + rect.y - win.editorFontPixelSize * 2));
        }
        previewView.forceActiveFocus();
    }

    // External links leave the app; a relative .md link names a vault page.
    function openPreviewLink(link) {
        var destination = link.toString();
        if (destination.length === 0 || destination.charAt(0) === "#")
            return;
        if (/^(https?|mailto):/i.test(destination)) {
            Qt.openUrlExternally(destination);
            return;
        }
        if (destination.startsWith("file://")) {
            win.requestOpen(destination);
            return;
        }
        if (/^[a-z][a-z0-9+.-]*:/i.test(destination)) {
            Qt.openUrlExternally(destination);
            return;
        }
        var clean = destination.split("#")[0].split("?")[0];
        try { clean = decodeURIComponent(clean); } catch (e) {}
        // Relative links resolve through the vault resolver below, same as
        // editor wikilinks (collection-aware, hash-indexed in C++).
        var rel = "";
        if (backend.activeTabIndex >= 0 && backend.activeTabIndex < backend.openTabs.length)
            rel = backend.openTabs[backend.activeTabIndex].path || "";
        var resolved = backend.vault ? backend.vault.resolveWikilink(clean, rel) : "";
        if (resolved) {
            win.requestOpen("file://" + encodeURI(backend.vault.vaultDir + "/" + resolved));
            return;
        }
        backend.setStatus(qsTr("Page not found: %1").arg(clean.split("/").pop()));
    }

    // Only the search field and the next and previous controls select a
    // match. When the document changes underneath, the matches follow along
    // without taking the writer's caret.
    function updateSearch(selectMatch) {
        searchDelay.stop();
        searchFollowDelay.stop();
        var previous = searchMatchIndex >= 0 ? searchMatches[searchMatchIndex] : 0;
        searchMatches = backend.searchMatches(searchField.text);
        searchMatchIndex = selectMatch ? (searchMatches.length > 0 ? 0 : -1)
                                       : matchAtOrAfter(previous);
        showSearchMatch(selectMatch);
    }

    function matchAtOrAfter(position) {
        for (var i = 0; i < searchMatches.length; ++i) {
            if (searchMatches[i] >= position)
                return i;
        }
        return searchMatches.length > 0 ? 0 : -1;
    }

    function showSearchMatch(selectMatch) {
        var start = searchMatchIndex >= 0 ? searchMatches[searchMatchIndex] : -1;
        searchUpdating = true;
        backend.setSearchHighlight(searchField.text, start);
        if (selectMatch && start >= 0) {
            editor.select(start, start + searchField.text.length);
            editorFlick.ensureCursorVisible();
        }
        searchUpdating = false;
    }

    // Typing in the search field waits for a pause before searching, so
    // anything that acts on the matches catches up with the field first.
    // A pending document follow settles caret-preserving instead.
    function flushSearch() {
        if (searchDelay.running)
            updateSearch(true);
        else if (searchFollowDelay.running)
            updateSearch(false);
    }

    function moveSearch(direction) {
        // A pending field search lands on its first match, which is where
        // the writer meant to go, rather than one past it. A pending
        // document follow settles caret-preserving first, then the move
        // advances from the followed match.
        if (searchDelay.running) {
            updateSearch(true);
            return;
        }
        if (searchFollowDelay.running)
            updateSearch(false);
        if (searchMatches.length === 0)
            return;
        searchMatchIndex = (searchMatchIndex + direction + searchMatches.length)
                           % searchMatches.length;
        showSearchMatch(true);
    }

    // The matches stop following the field and the text while the bar is
    // closed, and a search still waiting for a pause is dropped on closing,
    // so opening the bar searches again for what the field holds.
    function openSearch(withReplace) {
        searchOpen = true;
        if (withReplace)
            replaceOpen = true;
        searchField.forceActiveFocus();
        searchField.selectAll();
        // A field search still waiting lands on its first match; a pending
        // document follow settles without taking the caret.
        updateSearch(searchDelay.running);
    }

    function closeSearch() {
        searchDelay.stop();
        searchFollowDelay.stop();
        // Hand focus to the editor before hiding the bar. Hiding the field
        // that holds focus leaves the input method with nothing focused for
        // a moment, and fcitx5 can then miss the next Ctrl+F.
        Qt.inputMethod.reset();
        editor.forceActiveFocus();
        searchOpen = false;
        searchUpdating = true;
        backend.setSearchHighlight("", -1);
        editor.deselect();
        searchUpdating = false;
        replaceOpen = false;
    }

    // The quick switcher steals the keyboard from the editor, so anything
    // that could still accept input there — the wiki popup, the AI ghost —
    // is dismissed before the palette input takes focus, and the find bar
    // closes so the two overlays never stack.
    function openQuickSwitch() {
        editor.hideWikiPopup();
        backend.ai.dismiss();
        if (win.searchOpen)
            win.closeSearch();
        if (backend.vault)
            backend.vault.refresh();
        quickSwitchInput.text = "";
        quickSwitchDebounce.stop();
        quickSwitch.vaultRefreshPending = false;
        quickSwitch.refreshPaletteItems(true);
        quickSwitch.paletteOpen = true;
        quickSwitchInput.forceActiveFocus();
        quickSwitchInput.selectAll();
    }

    function closeQuickSwitch() {
        quickSwitchDebounce.stop();
        quickSwitch.vaultRefreshPending = false;
        quickSwitch.paletteItems = [];
        quickSwitchList.currentIndex = -1;
        quickSwitch.paletteSelectedPath = "";
        quickSwitch.paletteOpen = false;
        win.returnEditorFocus();
    }

    function returnEditorFocus() {
        if (win.previewOpen)
            previewView.forceActiveFocus();
        else
            editor.forceActiveFocus();
    }

    // Restyling a large document for each letter typed makes typing a word
    // stall, so the search waits until the typing pauses. The field path
    // selects the first match; the document path below only refreshes the
    // matches, so editing while the bar is open never takes the caret.
    Timer {
        id: searchDelay
        interval: 150
        onTriggered: win.updateSearch(true)
    }

    Timer {
        id: searchFollowDelay
        interval: 150
        onTriggered: win.updateSearch(false)
    }

    Shortcut {
        sequence: "Ctrl+S"
        onActivated: backend.save()
    }

    Shortcut {
        sequence: "Ctrl+H"
        onActivated: {
            if (!quickSwitch.paletteOpen)
                win.openSearch(true);
        }
    }

    Shortcut {
        sequence: "Ctrl+B"
        context: Qt.WindowShortcut
        enabled: !win.previewOpen
        onActivated: editor.wrapSelection("**")
    }

    Shortcut {
        sequence: "Ctrl+I"
        context: Qt.WindowShortcut
        enabled: !win.previewOpen
        onActivated: editor.wrapSelection("*")
    }

    Shortcut {
        sequence: "Ctrl+Shift+X"
        context: Qt.WindowShortcut
        enabled: !win.previewOpen
        onActivated: editor.wrapSelection("~~")
    }

    Shortcut {
        sequence: "Ctrl+K"
        context: Qt.WindowShortcut
        enabled: !win.previewOpen
        onActivated: editor.insertLink()
    }

    Shortcut {
        sequences: ["Ctrl+?", "Ctrl+/", "F1"]
        onActivated: shortcutsDialog.open()
    }

    Shortcut {
        sequence: "Ctrl+,"
        onActivated: aiSettingsDialog.open()
    }

    Shortcut {
        sequence: "Ctrl+\\"
        onActivated: {
            win.sidebarOpen = !win.sidebarOpen;
            if (win.sidebarOpen) {
                backend.vault.refresh();
                backend.vault.refreshSyncStatus();
                vaultSidebar.focusFilter();
            }
        }
    }

    // Quick switcher: Ctrl+O is the OS file picker, so the palette that
    // searches the vault rides Ctrl+Shift+O instead.
    Shortcut {
        sequence: "Ctrl+Shift+O"
        context: Qt.WindowShortcut
        onActivated: quickSwitch.paletteOpen ? win.closeQuickSwitch()
                                              : win.openQuickSwitch()
    }

    Shortcut {
        sequence: "Ctrl+Shift+Y"
        onActivated: syncDialog.open()
    }

    Shortcut {
        sequence: "Ctrl+Tab"
        context: Qt.WindowShortcut
        onActivated: {
            if (backend.openTabs.length > 1)
                win.activateTabAt((backend.activeTabIndex + 1) % backend.openTabs.length);
        }
    }

    Shortcut {
        sequence: "Ctrl+Shift+Tab"
        context: Qt.WindowShortcut
        onActivated: {
            if (backend.openTabs.length > 1)
                win.activateTabAt((backend.activeTabIndex - 1 + backend.openTabs.length)
                                    % backend.openTabs.length);
        }
    }

    Repeater {
        model: 9

        Shortcut {
            required property int index
            sequence: "Ctrl+" + (index + 1)
            context: Qt.WindowShortcut
            onActivated: win.activateTabAt(
                             index === 8 ? backend.openTabs.length - 1 : index)
        }
    }

    Shortcut {
        sequence: "Ctrl+W"
        context: Qt.WindowShortcut
        onActivated: win.closeTabAt(backend.activeTabIndex)
    }

    Shortcut {
        sequence: "Alt+Left"
        context: Qt.WindowShortcut
        onActivated: {
            win.saveTabCaret();
            backend.goBack();
        }
    }

    Shortcut {
        sequence: "Alt+Right"
        context: Qt.WindowShortcut
        onActivated: {
            win.saveTabCaret();
            backend.goForward();
        }
    }

    Shortcut {
        sequence: "Ctrl+Alt+Z"
        context: Qt.WindowShortcut
        enabled: !win.previewOpen
        onActivated: {
            if (!editor.undoLastAiAccept())
                editor.undo();
        }
    }

    Shortcut {
        // Ctrl++ is a different shortcut to Qt, not a shifted Ctrl+=, and it is
        // the only one a layout that puts + on its own key can reach.
        sequences: ["Ctrl+=", "Ctrl++"]
        onActivated: backend.increaseTextSize()
    }

    Shortcut {
        sequence: "Ctrl+-"
        onActivated: backend.decreaseTextSize()
    }

    Shortcut {
        sequence: "Ctrl+0"
        onActivated: backend.resetTextSize()
    }

    Shortcut {
        sequence: "Ctrl+O"
        onActivated: backend.openDialog()
    }

    Shortcut {
        sequence: "Ctrl+N"
        onActivated: backend.newWindow()
    }

    Shortcut {
        sequence: "Ctrl+Shift+S"
        onActivated: backend.saveAsDialog()
    }

    Shortcut {
        sequence: "Ctrl+P"
        onActivated: backend.printDocument()
    }

    Shortcut {
        sequence: "Ctrl+Shift+P"
        context: Qt.WindowShortcut
        onActivated: win.togglePreview()
    }

    Shortcut {
        sequence: "Ctrl+Shift+G"
        context: Qt.WindowShortcut
        onActivated: {
            if (!quickSwitch.paletteOpen)
                win.toggleGraph();
        }
    }

    Shortcut {
        sequence: "Ctrl+Shift+C"
        onActivated: backend.copyAsHtml()
    }

    Shortcut {
        sequence: "Ctrl+Shift+T"
        context: Qt.WindowShortcut
        onActivated: themePicker.opened ? themePicker.close() : themePicker.open()
    }

    Shortcut {
        sequences: ["Meta+F", "F11"]
        onActivated: toggleFullScreen()
    }

    Shortcut {
        sequence: "Ctrl+Z"
        context: Qt.WindowShortcut
        enabled: !win.previewOpen
        onActivated: editor.undo()
    }

    Shortcut {
        sequences: ["Ctrl+Shift+Z", "Ctrl+Y"]
        context: Qt.WindowShortcut
        enabled: !win.previewOpen
        onActivated: editor.redo()
    }

    Shortcut {
        sequence: "Ctrl+F"
        onActivated: {
            if (!quickSwitch.paletteOpen)
                win.openSearch(false);
        }
    }

    Shortcut {
        sequence: "Ctrl+G"
        enabled: win.searchOpen
        onActivated: win.moveSearch(1)
    }

    Connections {
        target: backend

        function onOpenDialogRequested() {
            if (typeof filePicker !== "undefined" && filePicker)
                filePicker.openFile(backend.suggestedOpenDirectory());
        }

        function onSaveDialogRequested(suggestedUrl) {
            if (typeof filePicker !== "undefined" && filePicker)
                filePicker.saveFile(suggestedUrl);
        }

        function onSaveSucceeded() {
            // Only a save the writer chose in the prompt carries out the
            // pending close or open, never an auto-save that lands meanwhile.
            const confirmed = win.awaitingPendingSave;
            win.awaitingPendingSave = false;
            if (confirmed && win.pendingAction !== "")
                win.completePendingAction();
        }

        // Inserting the file leaves the caret at its end; restore this
        // file's saved caret/scroll from when it was last open, else top.
        function onFileOpened() {
            backend.ai.dismiss();
            var key = backend.fileUrl.toString();
            var savedCaret = win.tabCaretMap[key];
            var savedScroll = win.tabScrollMap[key];
            editor.cursorPosition = savedCaret !== undefined ? savedCaret : 0;
            editorFlick.scrollTo(savedScroll !== undefined ? savedScroll : 0);
            if (win.searchOpen) {
                win.searchMatchIndex = -1;
                win.updateSearch(false);
            }
        }

        function onSaveFailed() {
            // A failed save leaves the document as it was, so the close or
            // open it was for is off; a later save must not carry it out.
            win.awaitingPendingSave = false;
            win.pendingAction = "";
            win.pendingDeletePath = "";
            win.pendingDeleteUrl = "";
        }

        function onExternalChangeDetected(deleted, locallyModified) {
            externalChangeDialog.deleted = deleted;
            externalChangeDialog.locallyModified = locallyModified;
            externalChangeDialog.open();
        }
    }

    Connections {
        target: typeof filePicker !== "undefined" ? filePicker : null

        function onOpenSelected(url) {
            win.requestOpen(url);
        }

        function onSaveSelected(url) {
            backend.saveAs(url);
        }

        function onCancelled(forSave) {
            if (forSave) {
                win.awaitingPendingSave = false;
                win.pendingAction = "";
                win.pendingDeletePath = "";
                win.pendingDeleteUrl = "";
            }
        }

        function onFailed(message, forSave) {
            if (forSave) {
                win.awaitingPendingSave = false;
                win.pendingAction = "";
                win.pendingDeletePath = "";
                win.pendingDeleteUrl = "";
            }
            backend.setStatus(message);
        }
    }

    UnsavedChangesDialog {
        id: unsavedChangesDialog
        objectName: "unsavedChangesDialog"
        fileName: backend.fileName
        darkMode: win.darkMode
        pageColor: win.pageColor
        textScale: win.textScale
        textColor: win.textColor
        strongTextColor: win.textColor
        activeButtonColor: backend.themeAccent
        activeButtonLabelColor: backend.themeAccentForeground
        containerWidth: win.width
        containerHeight: win.height

        // Discard must still mean discard, so nothing is auto-saved while
        // the writer decides.
        onAboutToShow: backend.holdAutoSave(true)
        onClosed: backend.holdAutoSave(false)

        onDiscardRequested: {
            backend.discardRecovery();
            win.completePendingAction();
        }

        onSaveRequested: {
            win.awaitingPendingSave = true;
            backend.save();
        }
        onCancelRequested: {
            win.pendingAction = "";
            win.pendingDeletePath = "";
            win.pendingDeleteUrl = "";
        }
    }

    ExternalChangeDialog {
        id: externalChangeDialog
        darkMode: win.darkMode
        pageColor: win.pageColor
        textScale: win.textScale
        textColor: win.textColor
        strongTextColor: win.textColor
        activeButtonColor: backend.themeAccent
        activeButtonLabelColor: backend.themeAccentForeground
        containerWidth: win.width
        containerHeight: win.height

        onKeepRequested: backend.keepExternalVersion()
        onReloadRequested: backend.reloadFromDisk()
        onMergeRequested: backend.applyExternalMerged()
        onCopyRequested: backend.saveExternalCopy()
    }

    ShortcutsDialog {
        id: shortcutsDialog
        darkMode: win.darkMode
        pageColor: win.pageColor
        textScale: win.textScale
        textColor: win.textColor
        activeButtonColor: backend.themeAccent
        activeButtonLabelColor: backend.themeAccentForeground
        containerWidth: win.width
        containerHeight: win.height
    }

    AiSettingsDialog {
        id: aiSettingsDialog
        ai: backend.ai
        darkMode: win.darkMode
        pageColor: win.pageColor
        panelColor: win.panelColor
        textScale: win.textScale
        textColor: win.textColor
        strongTextColor: win.textColor
        mutedColor: win.mutedColor
        activeButtonColor: backend.themeAccent
        activeButtonLabelColor: backend.themeAccentForeground
        containerWidth: win.width
        containerHeight: win.height
        onControlsRequested: {
            aiSettingsDialog.close();
            shortcutsDialog.open();
        }
        onClosed: {
            if (!shortcutsDialog.opened)
                editor.forceActiveFocus();
        }
    }

    SyncDialog {
        id: syncDialog
        vault: backend.vault
        darkMode: win.darkMode
        pageColor: win.pageColor
        panelColor: win.panelColor
        textScale: win.textScale
        textColor: win.textColor
        strongTextColor: win.textColor
        mutedColor: win.mutedColor
        activeButtonColor: backend.themeAccent
        activeButtonLabelColor: backend.themeAccentForeground
        containerWidth: win.width
        containerHeight: win.height
        onClosed: editor.forceActiveFocus()
    }

    GraphDialog {
        id: graphDialog
        vault: backend.vault
        activeFileUrl: backend.fileUrl.toString()
        darkMode: win.darkMode
        pageColor: win.pageColor
        panelColor: win.panelColor
        textColor: win.textColor
        strongTextColor: win.textColor
        mutedColor: win.mutedColor
        accentColor: backend.themeAccent
        textScale: backend.textScale
        containerWidth: win.width
        containerHeight: win.height
        // Canonical signal only: openPageRequested is the same click
        // emitted as an alias, so connecting both would open twice. The
        // dialog closes itself before emitting, so requestOpen may open
        // the unsaved-changes dialog without stacking modals.
        onPageSelected: function(url) {
            win.requestOpen(url);
        }
        onClosed: editor.forceActiveFocus()
    }

    // Right-to-left languages mirror the window; the Translator sets the
    // application's layout direction.
    Item {
        anchors.fill: parent
        LayoutMirroring.enabled: Qt.application.layoutDirection === Qt.RightToLeft
        LayoutMirroring.childrenInherit: true

        Item {
            id: backdropLayer
            objectName: "themeBackdrop"
            anchors.fill: parent
            clip: true
            visible: backend.themeWallpaper && backend.themeSwirlBuck
            z: 0

            Image {
                anchors.verticalCenter: parent.verticalCenter
                width: Math.max(parent.width * 1.38, parent.height * 2.357)
                height: Math.max(parent.height, width / 2.357)
                x: -Math.min(width - parent.width, width * 0.45)
                source: "assets/swirl-buck.jpg"
                fillMode: Image.PreserveAspectCrop
                smooth: true
                asynchronous: true
                opacity: 0.12
            }

            Rectangle {
                anchors.fill: parent
                gradient: Gradient {
                    orientation: Gradient.Horizontal
                    GradientStop { position: 0.0; color: Qt.rgba(win.pageColor.r, win.pageColor.g, win.pageColor.b, 0.75) }
                    GradientStop { position: 0.55; color: Qt.rgba(win.pageColor.r, win.pageColor.g, win.pageColor.b, 0.9) }
                    GradientStop { position: 1.0; color: Qt.rgba(win.pageColor.r, win.pageColor.g, win.pageColor.b, 0.97) }
                }
            }
        }

        VaultSidebar {
            id: vaultSidebar
            visible: win.sidebarOpen
            anchors.left: parent.left
            anchors.top: parent.top
            anchors.bottom: parent.bottom
            width: win.sidebarWidth
            z: 5
            vault: backend.vault
            activeFileUrl: backend.fileUrl.toString()
            darkMode: win.darkMode
            panelColor: win.panelColor
            textColor: win.textColor
            strongTextColor: win.textColor
            mutedColor: win.mutedColor
            accentColor: backend.themeAccent
            textScale: win.textScale
            onOpenPageRequested: function(pageUrl) {
                win.requestOpen(pageUrl);
            }
            onDeletePageRequested: function(path, pageUrl) {
                win.requestDeletePage(path, pageUrl);
            }
            activeDocumentText: win.sidebarOpen ? editor.text : ""
            onHeadingJumpRequested: function(position) {
                win.jumpToHeading(position);
            }
            onRestoreVersionRequested: function(versionId) {
                if (backend.modified) {
                    backend.setStatus(qsTr("Save or discard your changes before restoring a version."));
                    return;
                }
                var rel = vaultSidebar.relPathForUrl(backend.fileUrl.toString());
                if (rel && backend.vault.restoreVersion(rel, versionId))
                    backend.reloadFromDisk();
            }
            onSyncRequested: syncDialog.open()
        }

        Rectangle {
            id: tabStrip
            objectName: "tabStrip"
            anchors.left: parent.left
            anchors.leftMargin: win.sidebarWidth
            anchors.right: parent.right
            anchors.top: parent.top
            anchors.topMargin: win.footerHeight
            height: win.scaledSize(36)
            color: "transparent"

            RowLayout {
                anchors.fill: parent
                anchors.leftMargin: 12
                anchors.rightMargin: 12
                spacing: 8

                Label {
                    text: "\u2039"
                    color: backend.canGoBack ? win.textColor : win.mutedColor
                    opacity: backend.canGoBack ? 1 : 0.35
                    font.family: "IBM Plex Mono"
                    font.pixelSize: win.scaledSize(18)

                    MouseArea {
                        anchors.fill: parent
                        cursorShape: Qt.PointingHandCursor
                        onClicked: {
                            win.saveTabCaret();
                            backend.goBack();
                        }
                    }
                }

                Label {
                    text: "\u203a"
                    color: backend.canGoForward ? win.textColor : win.mutedColor
                    opacity: backend.canGoForward ? 1 : 0.35
                    font.family: "IBM Plex Mono"
                    font.pixelSize: win.scaledSize(18)

                    MouseArea {
                        anchors.fill: parent
                        cursorShape: Qt.PointingHandCursor
                        onClicked: {
                            win.saveTabCaret();
                            backend.goForward();
                        }
                    }
                }

                Flickable {
                    Layout.fillWidth: true
                    Layout.fillHeight: true
                    contentWidth: tabsRow.implicitWidth
                    contentHeight: height
                    clip: true
                    boundsBehavior: Flickable.StopAtBounds

                    Row {
                        id: tabsRow
                        spacing: 4
                        anchors.verticalCenter: parent.verticalCenter

                        Repeater {
                            model: backend.openTabs

                            Rectangle {
                                id: tabDelegate
                                required property var modelData
                                required property int index
                                readonly property bool isActive: index === backend.activeTabIndex
                                implicitWidth: tabTitle.implicitWidth + tabClose.implicitWidth + 20
                                implicitHeight: win.scaledSize(26)
                                radius: 4
                                color: isActive
                                    ? Qt.rgba(backend.themeAccent.r, backend.themeAccent.g, backend.themeAccent.b, 0.18)
                                    : (tabMouse.containsMouse
                                       ? Qt.rgba(win.textColor.r, win.textColor.g, win.textColor.b, 0.08)
                                       : "transparent")

                                RowLayout {
                                    anchors.fill: parent
                                    anchors.leftMargin: 10
                                    anchors.rightMargin: 6
                                    spacing: 8

                                    Label {
                                        id: tabTitle
                                        Layout.maximumWidth: win.scaledSize(180)
                                        text: (tabDelegate.isActive && backend.modified ? "● " : "")
                                              + tabDelegate.modelData.title
                                        elide: Text.ElideRight
                                        color: win.textColor
                                        font.family: "IBM Plex Mono"
                                        font.pixelSize: win.scaledSize(11)
                                        font.bold: tabDelegate.isActive
                                    }

                                    Label {
                                        id: tabClose
                                        text: "\u00d7"
                                        color: win.mutedColor
                                        font.pixelSize: win.scaledSize(13)

                                        MouseArea {
                                            anchors.fill: parent
                                            cursorShape: Qt.PointingHandCursor
                                            onClicked: win.closeTabAt(tabDelegate.index)
                                        }
                                    }
                                }

                                MouseArea {
                                    id: tabMouse
                                    anchors.fill: parent
                                    hoverEnabled: true
                                    cursorShape: Qt.PointingHandCursor
                                    onClicked: win.activateTabAt(tabDelegate.index)
                                }
                            }
                        }
                    }
                }

                Label {
                    visible: win.breadcrumbText.length > 0 && win.width >= 900
                    Layout.maximumWidth: win.scaledSize(320)
                    text: win.breadcrumbText
                    color: win.mutedColor
                    font.family: "IBM Plex Mono"
                    font.pixelSize: win.scaledSize(11)
                    elide: Text.ElideMiddle
                }
            }
        }

        Flickable {
            id: editorFlick
            objectName: "editorScroll"
            anchors.fill: parent
            anchors.leftMargin: win.sidebarWidth + 24
            anchors.rightMargin: 24
            // Inset the scrolling area by the footer strip at both ends, so
            // scrolled text never runs under the footer buttons, status, or
            // word count, and stops just as far short of the top edge.
            anchors.topMargin: win.footerHeight + win.scaledSize(40)
            anchors.bottomMargin: win.footerHeight
            clip: true
            contentWidth: width
            contentHeight: Math.max(height, editor.y
                + (win.previewOpen ? previewView.implicitHeight : editor.implicitHeight) + 220)
            boundsBehavior: Flickable.StopAtBounds
            ScrollBar.vertical: ScrollBar {
                policy: ScrollBar.AsNeeded
                // Wheel scrolling moves contentY directly rather than
                // flicking the Flickable, so the bar has to be told about
                // that activity; linger briefly after the last event.
                active: hovered || pressed || wheelScroll.running || scrollLinger.running
            }

            // Also lingers after paging through the document from the
            // keyboard, so the bar shows where the jump landed. Writing past
            // the bottom edge scrolls too, but leaves the bar hidden.
            Timer {
                id: scrollLinger
                objectName: "scrollLinger"
                interval: 600
            }

            // Flickable turns a wheel notch into a flick sized by the small
            // application font, which crawls next to a browser. Reproduce
            // Chromium's wheel physics instead (cc::ScrollOffsetAnimationCurve):
            // each notch moves 3 lines of 40px towards a running target, the
            // animation gets shorter as the outstanding distance grows, and a
            // notch landing mid-animation carries the current velocity into
            // the new curve, so sustained spinning keeps picking up speed.
            readonly property real wheelStep: win.scaledSize(120)

            FrameAnimation {
                id: wheelScroll
                running: false

                property real startY: 0
                property real targetY: 0
                property real duration: 0.2
                // Cubic bezier easing; ease-in-out (0.42, 0, 0.58, 1) for a
                // fresh scroll, with y1 tilted on retarget so the curve's
                // initial slope matches the velocity it inherits.
                property real cx1: 0.42
                property real cy1: 0
                readonly property real cx2: 0.58
                readonly property real cy2: 1

                onTriggered: {
                    var x = elapsedTime / duration;
                    if (x >= 1) {
                        editorFlick.contentY = editorFlick.snapToPixel(targetY);
                        stop();
                        return;
                    }
                    editorFlick.contentY = editorFlick.snapToPixel(
                        startY + (targetY - startY) * curveY(solveCurve(x)));
                }

                function begin(from, to, dur, slope) {
                    startY = from;
                    targetY = to;
                    duration = dur;
                    cx1 = 0.42;
                    cy1 = 0.42 * Math.max(-1000, Math.min(1000, slope));
                    restart();
                }

                function retarget(newTarget) {
                    var s = solveCurve(Math.min(1, elapsedTime / duration));
                    var pos = startY + (targetY - startY) * curveY(s);
                    var delta = newTarget - pos;
                    if (Math.abs(delta) < 0.5) {
                        editorFlick.contentY = newTarget;
                        stop();
                        return;
                    }

                    var velocity = curveDY(s) / Math.max(1e-6, curveDX(s))
                        * (targetY - startY) / duration;
                    var dur = editorFlick.wheelDuration(delta);
                    // When already moving faster than the eased curve would,
                    // bound the duration by the time to target at the current
                    // velocity; the 2.5x covers the ease-out tail.
                    if (velocity !== 0 && delta / velocity > 0)
                        dur = Math.min(dur, delta / velocity * 2.5);
                    begin(pos, newTarget, dur, velocity * dur / delta);
                }

                // Cubic bezier through (0,0), (cx1,cy1), (cx2,cy2), (1,1),
                // evaluated by Newton-solving the curve parameter from x.
                function curveX(s) { return 3 * s * (1 - s) * ((1 - s) * cx1 + s * cx2) + s * s * s; }
                function curveY(s) { return 3 * s * (1 - s) * ((1 - s) * cy1 + s * cy2) + s * s * s; }
                function curveDX(s) { return 3 * (1 - s) * (1 - s) * cx1 + 6 * (1 - s) * s * (cx2 - cx1) + 3 * s * s * (1 - cx2); }
                function curveDY(s) { return 3 * (1 - s) * (1 - s) * cy1 + 6 * (1 - s) * s * (cy2 - cy1) + 3 * s * s * (1 - cy2); }

                function solveCurve(x) {
                    var s = x;
                    for (var i = 0; i < 8; ++i) {
                        var error = curveX(s) - x;
                        if (Math.abs(error) < 0.001)
                            break;
                        var d = curveDX(s);
                        if (Math.abs(d) < 1e-6)
                            break;
                        s = Math.max(0, Math.min(1, s - error / d));
                    }
                    return s;
                }
            }

            WheelHandler {
                // Wayland compositors route every pointer's scroll through
                // one seat device that Qt classifies as a touchpad, so the
                // device type cannot tell a mouse wheel from two-finger
                // scrolling. Distinguish by event shape instead: discrete
                // wheel notches arrive with only angleDelta set, while
                // finger scrolling carries pixel-precise pixelDelta.
                acceptedDevices: PointerDevice.Mouse | PointerDevice.TouchPad
                onWheel: function(wheel) {
                    if (wheel.modifiers & Qt.ControlModifier) {
                        editorFlick.zoomByWheel(wheel);
                        wheel.accepted = true;
                        return;
                    }

                    scrollLinger.restart();
                    if (wheel.pixelDelta.y !== 0)
                        editorFlick.scrollTo(editorFlick.clampContentY(editorFlick.contentY - wheel.pixelDelta.y));
                    else
                        editorFlick.scrollByWheel(wheel);
                    wheel.accepted = true;
                }
            }

            onMovementStarted: wheelScroll.stop()
            onContentYChanged: editor.hoveredLinkUrl = ""

            // Ctrl+wheel changes the text size, as it does in a browser. A
            // wheel notch is a whole step, but a touchpad trickles in pixels,
            // so bank the fractions and step once a whole one is scrolled.
            property real zoomNotches: 0

            function zoomByWheel(wheel) {
                // Finger scrolling synthesizes an angleDelta too, so pixelDelta
                // is the one to test first, as in onWheel.
                var notches = wheel.pixelDelta.y !== 0
                    ? wheel.pixelDelta.y / 50
                    : wheel.angleDelta.y / 120;
                if (zoomNotches * notches < 0)
                    zoomNotches = 0;

                zoomNotches += notches;
                while (zoomNotches >= 1) {
                    backend.increaseTextSize();
                    zoomNotches -= 1;
                }
                while (zoomNotches <= -1) {
                    backend.decreaseTextSize();
                    zoomNotches += 1;
                }
            }

            function scrollByWheel(wheel) {
                // High-resolution wheels report fractional notches; feed
                // those through the same animated path, like Chromium does
                // for every wheel-source event.
                var notches = wheel.angleDelta.y / 120;
                if (notches === 0)
                    return;

                if (wheelScroll.running) {
                    wheelScroll.retarget(clampContentY(wheelScroll.targetY - notches * wheelStep));
                    return;
                }

                var target = clampContentY(contentY - notches * wheelStep);
                if (target !== contentY)
                    wheelScroll.begin(contentY, target, wheelDuration(target - contentY), 0);
            }

            // Chromium's inverse-delta duration: 200ms for a single notch,
            // ramping down to 100ms once 480px are outstanding.
            function wheelDuration(delta) {
                var pixels = Math.abs(delta) / win.textScale;
                return Math.max(6, Math.min(12, 14 - pixels / 60)) / 60;
            }

            function clampContentY(y) {
                return Math.max(0, Math.min(Math.max(0, contentHeight - height), y));
            }

            // Whole device pixels keep natively hinted glyphs from
            // re-rasterizing mid-animation, which reads as shimmer.
            function snapToPixel(y) {
                return Math.round(y * Screen.devicePixelRatio) / Screen.devicePixelRatio;
            }

            // Jump to a position, abandoning any wheel animation still running.
            function scrollTo(y) {
                wheelScroll.stop();
                contentY = snapToPixel(y);
            }

            // Keep the editing caret within the viewport so writing past the
            // bottom edge scrolls the page along with the text.
            function ensureCursorVisible() {
                var margin = win.editorFontPixelSize * 2;
                var cursorTop = editor.y + editor.cursorRectangle.y;
                var cursorBottom = cursorTop + editor.cursorRectangle.height;
                var maxContentY = Math.max(0, contentHeight - height);

                if (cursorBottom + margin > contentY + height)
                    scrollTo(Math.min(maxContentY, cursorBottom + margin - height));
                else if (cursorTop - margin < contentY)
                    scrollTo(Math.max(0, cursorTop - margin));
            }

            TextEdit {
                id: editor
                objectName: "sourceEditor"
                visible: !win.previewOpen
                x: Math.round((editorFlick.width - width) / 2)
                // The resting position counts from the window's top edge, so
                // take back the top inset the Flickable already adds.
                y: Math.max(0, Math.max(42, Math.round(win.height * 0.05)) - win.footerHeight)
                width: win.editorWidth
                height: Math.max(editorFlick.height - y - 96, implicitHeight + 20)
                text: ""
                textFormat: TextEdit.PlainText
                wrapMode: TextEdit.Wrap
                selectByMouse: true
                persistentSelection: true
                activeFocusOnPress: true
                color: win.textColor
                selectedTextColor: win.selectionTextColor
                selectionColor: win.selectionFill
                font.family: backend.editorFont
                font.pixelSize: win.editorFontPixelSize
                font.weight: Font.Normal
                // Native rendering hints glyphs to the pixel grid, which is
                // crispest at whole scale factors but misplaces and unevenly
                // rasterizes glyphs at fractional ones (and goes stale when
                // the compositor delivers the fractional scale after the
                // first frame). Fall back to Qt's scalable renderer there.
                renderType: Screen.devicePixelRatio % 1 === 0 ? TextEdit.NativeRendering : TextEdit.QtRendering
                cursorDelegate: Rectangle {
                    width: 1
                    color: win.textColor
                }
                onCursorRectangleChanged: editorFlick.ensureCursorVisible()
                onCursorPositionChanged: {
                    backend.setCaretPosition(cursorPosition);
                    if (backend.ai.hasSuggestion || backend.ai.loading)
                        backend.ai.onCursorMoved(rawText(), cursorPosition,
                                                 selectionStart !== selectionEnd);
                    updateWikiPopup();
                }
                onActiveFocusChanged: {
                    if (!activeFocus)
                        hideWikiPopup();
                }
                onSelectedTextChanged: {
                    if (selectedText.length > 0)
                        backend.ai.dismiss();
                }
                onFontChanged: backend.documentFontChanged()

                property int lastAiAcceptStart: -1
                property int lastAiAcceptEnd: -1
                property string lastAiAcceptText: ""
                property double lastAiAcceptMs: 0

                function canUndoLastAiAccept() {
                    if (lastAiAcceptStart < 0 || lastAiAcceptEnd <= lastAiAcceptStart)
                        return false;
                    if ((Date.now() - lastAiAcceptMs) > 8000)
                        return false;
                    if (cursorPosition !== lastAiAcceptEnd || selectionStart !== selectionEnd)
                        return false;
                    return rawText().slice(lastAiAcceptStart, lastAiAcceptEnd) === lastAiAcceptText;
                }

                function clearLastAiAccept() {
                    lastAiAcceptStart = -1;
                    lastAiAcceptEnd = -1;
                    lastAiAcceptText = "";
                    lastAiAcceptMs = 0;
                    lastAiAcceptWordStep = false;
                }

                function undoLastAiAccept() {
                    if (!canUndoLastAiAccept())
                        return false;
                    var s = lastAiAcceptStart;
                    var e = lastAiAcceptEnd;
                    clearLastAiAccept();
                    backend.ai.dismiss();
                    EditorMutations.replaceRange(editor, s, e, "");
                    return true;
                }

                property bool lastAiAcceptWordStep: false

                function recordAiAccept(startPos, chunk, wordStep) {
                    if (wordStep && lastAiAcceptWordStep && lastAiAcceptStart >= 0
                            && startPos === lastAiAcceptEnd
                            && (Date.now() - lastAiAcceptMs) <= 8000
                            && rawText().slice(lastAiAcceptStart, lastAiAcceptEnd) === lastAiAcceptText) {
                        lastAiAcceptEnd = startPos + chunk.length;
                        lastAiAcceptText += chunk;
                    } else {
                        lastAiAcceptStart = startPos;
                        lastAiAcceptEnd = startPos + chunk.length;
                        lastAiAcceptText = chunk;
                    }
                    lastAiAcceptWordStep = wordStep;
                    lastAiAcceptMs = Date.now();
                }

                function acceptAiFull() {
                    var chunk = backend.ai.takeFullSuggestion();
                    if (chunk.length === 0)
                        return false;
                    var startPos = cursorPosition;
                    EditorMutations.replaceRange(editor, startPos, startPos, chunk);
                    recordAiAccept(startPos, chunk, false);
                    backend.ai.finishAccept(rawText(), cursorPosition,
                                            selectionStart !== selectionEnd, activeFocus);
                    return true;
                }

                function acceptAiNextWord() {
                    var chunk = backend.ai.takeNextWord();
                    if (chunk.length === 0)
                        return false;
                    var startPos = cursorPosition;
                    EditorMutations.replaceRange(editor, startPos, startPos, chunk);
                    recordAiAccept(startPos, chunk, true);
                    backend.ai.finishAccept(rawText(), cursorPosition,
                                            selectionStart !== selectionEnd, activeFocus);
                    return true;
                }

                property real aiFlickStartX: -1
                property real aiFlickStartY: -1
                property real aiFlickLastX: -1
                property int aiFlickDir: 0
                property double aiFlickStartMs: 0
                property double aiFlickCooldownUntil: 0

                function resetAiMouseFlick() {
                    aiFlickStartX = -1;
                    aiFlickStartY = -1;
                    aiFlickLastX = -1;
                    aiFlickDir = 0;
                    aiFlickStartMs = 0;
                }

                function trackAiMouseFlick(x, y) {
                    // A provisional suggestion is still streaming: flicking
                    // it must neither accept a partial nor burn cooldown.
                    var canAccept = aiGhostLayer.activeGhost && !backend.ai.provisional;
                    var canUndo = canUndoLastAiAccept();
                    if (!backend.ai.mouseFlickAccept || (!canAccept && !canUndo)) {
                        resetAiMouseFlick();
                        return;
                    }
                    var now = Date.now();
                    if (now < aiFlickCooldownUntil) {
                        resetAiMouseFlick();
                        return;
                    }
                    if (aiFlickStartX < 0 || (now - aiFlickStartMs) > 450) {
                        aiFlickStartX = x;
                        aiFlickStartY = y;
                        aiFlickLastX = x;
                        aiFlickDir = 0;
                        aiFlickStartMs = now;
                        return;
                    }
                    var stepDx = x - aiFlickLastX;
                    if (aiFlickDir === 0) {
                        if (stepDx > 2) aiFlickDir = 1;
                        else if (stepDx < -2) aiFlickDir = -1;
                    } else if ((aiFlickDir === 1 && stepDx < -4) || (aiFlickDir === -1 && stepDx > 4)) {
                        aiFlickStartX = x;
                        aiFlickStartY = y;
                        aiFlickLastX = x;
                        aiFlickDir = stepDx > 0 ? 1 : -1;
                        aiFlickStartMs = now;
                        return;
                    }
                    aiFlickLastX = x;
                    var dx = x - aiFlickStartX;
                    var dy = Math.abs(y - aiFlickStartY);
                    if (dx >= 80 && dx > dy * 2.2 && canAccept) {
                        aiFlickCooldownUntil = now + 350;
                        resetAiMouseFlick();
                        acceptAiFull();
                    } else if (dx <= -80 && (-dx) > dy * 2.2) {
                        aiFlickCooldownUntil = now + 450;
                        resetAiMouseFlick();
                        if (canAccept) {
                            backend.ai.dismiss();
                        } else if (canUndo) {
                            undoLastAiAccept();
                        }
                    }
                }

                // The document's own characters, where `text` turns non-breaking
                // spaces into spaces; read this for text that is written back.
                function rawText() {
                    return backend.documentText();
                }

                // One edit command, so a single undo takes the change back.
                function replaceText(start, end, replacement) {
                    backend.replaceRange(start, end, replacement);
                }

                function replaceSelectionWith(replacement) {
                    EditorMutations.replaceRange(editor, selectionStart, selectionEnd, replacement);
                }

                function wrapSelection(marker) {
                    if (win.previewOpen)
                        return;
                    forceActiveFocus();
                    EditorMutations.toggleWrap(editor, marker,
                                               backend.emphasisSpanAt(cursorPosition, marker));
                }

                function insertLink() {
                    if (win.previewOpen)
                        return;
                    forceActiveFocus();
                    var start = selectionStart;
                    var end = selectionEnd;
                    var selected = rawText().slice(start, end);
                    var url = backend.clipboardUrl();
                    var label = selected.length > 0 ? selected : qsTr("link text");
                    var markdown = markdownLink(label, url.length > 0 ? url : "https://");
                    var labelLength = escapeMarkdownLinkText(label).length;
                    if (selected.length === 0) {
                        EditorMutations.replaceRange(editor, start, end, markdown,
                                                     1, 1 + labelLength);
                    } else if (url.length === 0) {
                        EditorMutations.replaceRange(editor, start, end, markdown,
                                                     labelLength + 3,
                                                     markdown.length - 1);
                    } else {
                        EditorMutations.replaceRange(editor, start, end, markdown);
                    }
                }

                function smartReturn(softBreak) {
                    if (softBreak) {
                        replaceSelectionWith("\n");
                        return;
                    }
                    var start = selectionStart;
                    var end = selectionEnd;
                    var docText = text;
                    var lineStart = start > 0 ? docText.lastIndexOf("\n", start - 1) + 1 : 0;
                    if (backend.insideFence(start)) {
                        replaceSelectionWith("\n");
                        return;
                    }
                    // Raw, as its indentation is copied onto the next line.
                    var line = rawText().slice(lineStart, start);
                    var match = line.match(/^(\s*)([-+*]|\d+[.)]|>+)\s+(.*)$/);
                    if (match) {
                        if (match[3].length === 0) {
                            EditorMutations.replaceRange(editor, lineStart, end, "\n");
                        } else {
                            var marker = match[2];
                            if (/^\d/.test(marker))
                                marker = (parseInt(marker) + 1) + marker.slice(-1);
                            replaceSelectionWith("\n" + match[1] + marker + " ");
                        }
                        return;
                    }
                    // A new paragraph stands apart from the one above it by a
                    // blank line, which is the second break here. A line that
                    // is already blank has nothing to stand apart from, so
                    // that break would only be a gap nobody asked for.
                    // The break lands on what the selection leaves behind, which
                    // is not the caret's line when it was dragged right to left.
                    var head = docText.slice(lineStart, start);
                    var lineEnd = docText.indexOf("\n", end);
                    var rest = lineEnd < 0 ? docText.slice(end)
                                           : docText.slice(end, lineEnd);
                    if (/^\s*$/.test(head) && /^\s*$/.test(rest)) {
                        replaceSelectionWith("\n");
                        return;
                    }
                    replaceSelectionWith("\n\n");
                }

                // Tab nests the list items the caret or selection touches four
                // spaces deeper, and Shift+Tab lifts them back out by the same
                // step. Lines that are neither items, their indented
                // continuations, nor blank, and code fences, leave Tab alone.
                function indentListItems(outdent) {
                    // "* * *" and "- - -" are rules, not items.
                    var listItem = function(line) {
                        return /^[ \t]*(?:[-+*]|\d+[.)])[ \t]/.test(line)
                            && !/^ {0,3}([-*])([ \t]*\1){2,}[ \t]*$/.test(line);
                    };
                    // A tab runs to the next four-column stop.
                    var columns = function(line) {
                        return line.match(/^[ \t]*/)[0].split("").reduce(function(column, c) {
                            return c === "\t" ? column + 4 - column % 4 : column + 1;
                        }, 0);
                    };

                    // A selection that ends at the start of a line leaves it be.
                    // lastIndexOf would read -1 as 0, a newline right there.
                    var docText = text;
                    var start = selectionStart > 0 ? docText.lastIndexOf("\n", selectionStart - 1) + 1 : 0;
                    var end = docText.indexOf("\n", Math.max(start, selectionEnd - 1));
                    if (end < 0)
                        end = docText.length;
                    // A line separator breaks a line on screen as a newline does,
                    // and each line keeps the one it had.
                    var parts = rawText().slice(start, end).split(/(\n|\u2028)/);
                    var lines = parts.filter(function(part, i) { return i % 2 === 0; });
                    // The selection starts at an item and holds only lines that
                    // belong to one: other items, blanks, and indented lines.
                    // A fence indented under an item moves along with it whole;
                    // a selection that starts or ends inside code would split it.
                    var filled = lines.filter(function(line) { return /\S/.test(line); });
                    if (!listItem(filled[0] || "")
                        || filled.some(function(line) { return /^\S/.test(line) && !listItem(line); })
                        || backend.insideFence(start)
                        || backend.insideFence(end))
                        return false;

                    // Every line moves by the same step, so the nesting within
                    // the selection is kept. Four spaces nest under any marker
                    // up to "99.", and Shift+Tab lifts no further than the
                    // shallowest line can go.
                    var step = outdent ? -Math.min.apply(null, [4].concat(filled.map(columns))) : 4;
                    if (step === 0)
                        return true;
                    var moved = lines.map(function(line) {
                        var lead = line.match(/^[ \t]*/)[0];
                        return /\S/.test(line)
                            ? " ".repeat(columns(line) + step) + line.slice(lead.length)
                            : line;
                    });
                    var nested = moved.map(function(line, i) {
                        return i > 0 ? parts[2 * i - 1] + line : line;
                    }).join("");
                    var from = Math.max(start, selectionStart + moved[0].length - lines[0].length);
                    // Neither end of the selection leaves its line, even when
                    // the indent it sat in is gone.
                    var lastStart = start + nested.length - moved[moved.length - 1].length;
                    var to = Math.max(from, lastStart, selectionEnd + nested.length - (end - start));
                    var forward = cursorPosition === selectionEnd;
                    replaceText(start, end, nested);
                    select(forward ? from : to, forward ? to : from);
                    return true;
                }

                function escapeMarkdownLinkText(linkText) {
                    return linkText.replace(/\\/g, "\\\\")
                                   .replace(/\[/g, "\\[")
                                   .replace(/\]/g, "\\]");
                }

                function escapeMarkdownLinkDestination(linkUrl) {
                    return linkUrl.replace(/\\/g, "\\\\")
                                  .replace(/\(/g, "\\(")
                                  .replace(/\)/g, "\\)");
                }

                function markdownLink(label, url) {
                    return "[" + escapeMarkdownLinkText(label) + "]("
                        + escapeMarkdownLinkDestination(url) + ")";
                }

                function pasteClipboardUrlAsMarkdownLink() {
                    var start = selectionStart;
                    var end = selectionEnd;
                    if (start === end)
                        return false;

                    var url = backend.clipboardUrl();
                    if (url === "")
                        return false;

                    var selected = rawText().slice(start, end);
                    var leading = selected.match(/^\s*/)[0];
                    var trailing = selected.match(/\s*$/)[0];
                    var linkText = selected.slice(leading.length,
                                                  selected.length - trailing.length);
                    if (linkText === "")
                        return false;

                    replaceSelectionWith(leading + markdownLink(linkText, url) + trailing);
                    return true;
                }

                function pasteClipboardAsPlainText() {
                    var pastedText = backend.clipboardText();
                    if (pastedText.length > 0)
                        replaceSelectionWith(pastedText);
                }

                function moveCursorVisibly(direction) {
                    if (selectionStart !== selectionEnd) {
                        cursorPosition = direction > 0 ? selectionEnd : selectionStart;
                        return;
                    }

                    var pos = backend.cursorPositionStep(cursorPosition, direction);
                    cursorPosition = Math.max(0, Math.min(length, pos));
                }

                function movePage(direction, extendSelection) {
                    var pageStep = Math.max(win.editorFontPixelSize,
                                            editorFlick.height - win.editorFontPixelSize * 2);
                    var rect = cursorRectangle;
                    var targetY = rect.y + rect.height / 2 + direction * pageStep;
                    var target = positionAt(rect.x, Math.max(0, targetY));
                    if (extendSelection)
                        moveCursorSelection(target, TextEdit.SelectCharacters);
                    else
                        cursorPosition = target;
                }

                function deleteParagraphBreakBehindCursor() {
                    if (selectionStart !== selectionEnd || cursorPosition < 2)
                        return false;

                    // getText reads just the two characters, where text would
                    // copy the whole document on every Backspace.
                    if (getText(cursorPosition - 2, cursorPosition) !== "\n\n")
                        return false;

                    var start = cursorPosition - 2;
                    var docText = text;
                    var lineEnd = docText.indexOf("\n", cursorPosition);
                    var line = lineEnd < 0 ? docText.slice(cursorPosition)
                                           : docText.slice(cursorPosition, lineEnd);
                    // Something on the caret's line and the pair above it is a
                    // paragraph break and nothing else, either the one Return
                    // wrote to end a paragraph or the one the writer is now
                    // closing to join what it separates. Both breaks go.
                    if (/^\s*$/.test(line)) {
                        // On a blank line Return writes a single break, so up
                        // here the pair may be that break and one that was
                        // already in the document. Above a blank line Return
                        // writes a single break too, and so wrote neither of
                        // these.
                        var aboveStart = start > 0 ? docText.lastIndexOf("\n", start - 1) + 1 : 0;
                        var above = docText.slice(aboveStart, start);
                        if (/^\s*$/.test(above))
                            return false;
                        // Past that the two Returns leave the same text and the
                        // same caret, and no reading of either says which was
                        // pressed. What decides instead is that the gap is left
                        // standing: both breaks go only while a blank line of
                        // it survives them. The end of the document below the
                        // caret leaves it none...
                        if (lineEnd < 0)
                            return false;
                        // ...and so does the next paragraph, which the pair
                        // would otherwise be pulled up against.
                        var belowEnd = docText.indexOf("\n", lineEnd + 1);
                        var below = belowEnd < 0 ? docText.slice(lineEnd + 1)
                                                 : docText.slice(lineEnd + 1, belowEnd);
                        if (!/^\s*$/.test(below))
                            return false;
                    }

                    remove(start, cursorPosition);
                    cursorPosition = start;
                    return true;
                }

                Keys.priority: Keys.BeforeItem
                Keys.onPressed: function(event) {
                    var pureCtrl = (event.modifiers & Qt.ControlModifier)
                        && !(event.modifiers & (Qt.AltModifier | Qt.MetaModifier | Qt.ShiftModifier));
                    var noMod = !(event.modifiers
                        & (Qt.ControlModifier | Qt.AltModifier | Qt.MetaModifier | Qt.ShiftModifier));

                    if (wikiPopup.popupVisible) {
                        if (event.key === Qt.Key_Down) {
                            wikiPopup.popupIndex = Math.min(wikiPopup.popupItems.length - 1,
                                                             wikiPopup.popupIndex + 1);
                            event.accepted = true;
                            return;
                        }
                        if (event.key === Qt.Key_Up) {
                            wikiPopup.popupIndex = Math.max(0, wikiPopup.popupIndex - 1);
                            event.accepted = true;
                            return;
                        }
                        if ((event.key === Qt.Key_Return || event.key === Qt.Key_Enter
                             || event.key === Qt.Key_Tab) && acceptWikiPopup(wikiPopup.popupIndex)) {
                            event.accepted = true;
                            return;
                        }
                        if (event.key === Qt.Key_Escape) {
                            hideWikiPopup();
                            event.accepted = true;
                            return;
                        }
                    }

                    if (noMod && event.key === Qt.Key_Escape && quickAskPalette.visible) {
                        quickAskPalette.dismissedKey = quickAskPalette.selectionKey;
                        event.accepted = true;
                        return;
                    }

                    var altMod = (event.modifiers & Qt.AltModifier)
                        && !(event.modifiers & (Qt.ControlModifier | Qt.MetaModifier | Qt.ShiftModifier));
                    if (altMod && quickAskPalette.visible && !backend.ai.transformBusy
                            && backend.ai.transformResult.length > 0
                            && event.key >= Qt.Key_1 && event.key <= Qt.Key_3) {
                        quickAskPalette.applyTransformResult(event.key - Qt.Key_1);
                        event.accepted = true;
                        return;
                    }

                    if (noMod && event.key === Qt.Key_Tab && backend.ai.hasSuggestion
                            && !wikiPopup.popupVisible) {
                        if (acceptAiFull()) {
                            event.accepted = true;
                            return;
                        }
                    } else if (noMod && event.key === Qt.Key_Right
                               && backend.ai.hasSuggestion && aiGhostLayer.atLineEnd
                               && !wikiPopup.popupVisible) {
                        if (acceptAiFull()) {
                            event.accepted = true;
                            return;
                        }
                    } else if (pureCtrl && event.key === Qt.Key_Right && backend.ai.hasSuggestion
                               && !wikiPopup.popupVisible) {
                        if (acceptAiNextWord()) {
                            event.accepted = true;
                            return;
                        }
                    } else if (noMod && event.key === Qt.Key_Escape && backend.ai.hasSuggestion) {
                        backend.ai.dismiss();
                        event.accepted = true;
                        return;
                    } else if (pureCtrl && event.key === Qt.Key_Space) {
                        backend.ai.triggerNow(rawText(), cursorPosition,
                                              selectionStart !== selectionEnd);
                        event.accepted = true;
                        return;
                    }

                    var pasteKey = (event.key === Qt.Key_V)
                        && (event.modifiers & Qt.ControlModifier)
                        && !(event.modifiers & (Qt.AltModifier | Qt.MetaModifier | Qt.ShiftModifier));
                    var shiftInsert = (event.key === Qt.Key_Insert)
                        && (event.modifiers & Qt.ShiftModifier)
                        && !(event.modifiers & (Qt.ControlModifier | Qt.AltModifier | Qt.MetaModifier));
                    if (pasteKey || shiftInsert) {
                        if (!pasteClipboardUrlAsMarkdownLink())
                            pasteClipboardAsPlainText();
                        event.accepted = true;
                        return;
                    }

                    var pageKey = event.key === Qt.Key_PageDown || event.key === Qt.Key_PageUp;
                    var documentEdgeKey = (event.key === Qt.Key_Home || event.key === Qt.Key_End)
                        && (event.modifiers & Qt.ControlModifier);
                    if (pageKey || documentEdgeKey)
                        scrollLinger.restart();

                    var returnKey = event.key === Qt.Key_Return || event.key === Qt.Key_Enter;
                    var commandModifier = event.modifiers & (Qt.ControlModifier | Qt.AltModifier | Qt.MetaModifier);
                    if (returnKey && !commandModifier) {
                        smartReturn(event.modifiers & Qt.ShiftModifier);
                        event.accepted = true;
                    } else if (!commandModifier && event.key === Qt.Key_Backspace
                               && deleteParagraphBreakBehindCursor()) {
                        event.accepted = true;
                    } else if (event.matches(StandardKey.MoveToNextChar)) {
                        moveCursorVisibly(1);
                        event.accepted = true;
                    } else if (event.matches(StandardKey.MoveToPreviousChar)) {
                        moveCursorVisibly(-1);
                        event.accepted = true;
                    } else if (!commandModifier
                               && (event.key === Qt.Key_Tab || event.key === Qt.Key_Backtab)
                               && indentListItems(event.key === Qt.Key_Backtab
                                                  || (event.modifiers & Qt.ShiftModifier))) {
                        event.accepted = true;
                    } else if (!commandModifier
                               && (event.key === Qt.Key_Tab || event.key === Qt.Key_Backtab)) {
                        // A raw tab belongs inside code fences only; in prose
                        // and on rules Tab does nothing instead of writing it.
                        event.accepted = !backend.insideFence(cursorPosition);
                    } else if (!commandModifier
                               && (event.key === Qt.Key_PageDown || event.key === Qt.Key_PageUp)) {
                        movePage(event.key === Qt.Key_PageDown ? 1 : -1,
                                 event.modifiers & Qt.ShiftModifier);
                        event.accepted = true;
                    }
                }

                onTextChanged: {
                    hoveredLinkUrl = "";
                    if (win.searchUpdating)
                        return;
                    var contentChanged = backend.editorTextChanged();
                    if (contentChanged && !win.searchReplacing && backend.ai.active) {
                        backend.ai.onDocumentEdited(rawText(), cursorPosition,
                                                    selectionStart !== selectionEnd,
                                                    activeFocus);
                    }
                    if (win.searchOpen && contentChanged && !win.searchReplacing)
                        searchFollowDelay.restart();
                    updateWikiPopup();
                }

                Item {
                    id: aiGhostLayer
                    objectName: "aiGhostLayer"
                    anchors.fill: parent
                    z: 2
                    readonly property bool activeGhost: backend.ai.hasSuggestion
                        && editor.activeFocus
                        && editor.selectionStart === editor.selectionEnd
                        && editor.cursorPosition === backend.ai.suggestionAnchor
                        && !wikiPopup.popupVisible
                    readonly property string currentDoc: activeGhost ? editor.text : ""
                    readonly property int lineEndIdx: activeGhost
                        ? currentDoc.indexOf("\n", editor.cursorPosition)
                        : -1
                    readonly property string trailingOnLine: activeGhost
                        ? (lineEndIdx < 0
                            ? currentDoc.slice(editor.cursorPosition)
                            : currentDoc.slice(editor.cursorPosition, lineEndIdx))
                        : ""
                    readonly property bool atLineEnd: trailingOnLine.trim().length === 0
                    readonly property bool hasEmptySpaceBelow: activeGhost
                        && (lineEndIdx < 0
                            || currentDoc.slice(lineEndIdx).indexOf("\n\n") === 0
                            || currentDoc.slice(lineEndIdx + 1).trim().length === 0)
                    readonly property var inlineSplit: activeGhost && atLineEnd
                        ? backend.ai.splitInlinePreview(
                            backend.ai.suggestion,
                            editor.font,
                            Math.max(0, editor.width - editor.cursorRectangle.x))
                        : ({ firstLine: "", rest: "" })
                    visible: activeGhost
                    onActiveGhostChanged: editor.resetAiMouseFlick()

                    Text {
                        id: aiGhostFirstLine
                        objectName: "aiGhostText"
                        visible: aiGhostLayer.activeGhost && aiGhostLayer.atLineEnd
                            && aiGhostLayer.inlineSplit.firstLine.length > 0
                        x: editor.cursorRectangle.x
                        y: editor.cursorRectangle.y
                        text: aiGhostLayer.inlineSplit.firstLine
                        textFormat: Text.PlainText
                        color: win.mutedColor
                        opacity: 0.62
                        font: editor.font
                        renderType: editor.renderType

                        MouseArea {
                            anchors.fill: parent
                            hoverEnabled: true
                            cursorShape: Qt.PointingHandCursor
                            onPositionChanged: (mouse) => {
                                var p = mapToItem(editor, mouse.x, mouse.y);
                                editor.trackAiMouseFlick(p.x, p.y);
                            }
                            onClicked: {
                                if (!backend.ai.provisional)
                                    editor.acceptAiFull();
                                editor.forceActiveFocus();
                            }
                        }
                    }

                    Text {
                        id: aiGhostRestLines
                        objectName: "aiGhostRest"
                        visible: aiGhostLayer.activeGhost && aiGhostLayer.atLineEnd
                            && aiGhostLayer.hasEmptySpaceBelow
                            && aiGhostLayer.inlineSplit.rest.length > 0
                        x: 0
                        y: editor.cursorRectangle.y + editor.cursorRectangle.height
                        width: editor.width
                        text: aiGhostLayer.inlineSplit.rest
                        textFormat: Text.PlainText
                        wrapMode: Text.Wrap
                        lineHeight: 1.4
                        lineHeightMode: Text.ProportionalHeight
                        color: win.mutedColor
                        opacity: 0.62
                        font: editor.font
                        renderType: editor.renderType

                        MouseArea {
                            anchors.fill: parent
                            hoverEnabled: true
                            cursorShape: Qt.PointingHandCursor
                            onPositionChanged: (mouse) => {
                                var p = mapToItem(editor, mouse.x, mouse.y);
                                editor.trackAiMouseFlick(p.x, p.y);
                            }
                            onClicked: {
                                if (!backend.ai.provisional)
                                    editor.acceptAiFull();
                                editor.forceActiveFocus();
                            }
                        }
                    }

                    Rectangle {
                        id: aiGhostPill
                        objectName: "aiGhostPill"
                        readonly property string pillText: !aiGhostLayer.atLineEnd
                            ? backend.ai.suggestion
                            : (!aiGhostLayer.hasEmptySpaceBelow
                                ? aiGhostLayer.inlineSplit.rest
                                : "")
                        visible: aiGhostLayer.activeGhost && pillText.length > 0
                        x: Math.max(0, Math.min(editor.cursorRectangle.x,
                                                editor.width - width))
                        y: editor.cursorRectangle.y + editor.cursorRectangle.height + 2
                        width: Math.min(editor.width, pillRow.implicitWidth + 16)
                        height: pillRow.implicitHeight + 8
                        color: win.panelColor
                        border.color: win.darkMode ? "#383838" : "#d0d0d0"
                        border.width: 1
                        radius: 4

                        RowLayout {
                            id: pillRow
                            anchors.centerIn: parent
                            width: Math.min(implicitWidth, editor.width - 16)
                            spacing: 8

                            Text {
                                Layout.fillWidth: true
                                text: aiGhostPill.pillText
                                textFormat: Text.PlainText
                                wrapMode: Text.Wrap
                                color: win.mutedColor
                                font.family: editor.font.family
                                font.pixelSize: Math.max(11, Math.round(editor.font.pixelSize * 0.82))
                                renderType: editor.renderType
                            }

                            Text {
                                text: backend.ai.provisional ? qsTr("Streaming…")
                                    : (aiGhostLayer.atLineEnd ? qsTr("Tab / →") : qsTr("Tab / Ctrl+→"))
                                color: backend.themeAccent
                                opacity: 0.85
                                font.family: "IBM Plex Mono"
                                font.pixelSize: win.scaledSize(10)
                            }
                        }

                        MouseArea {
                            anchors.fill: parent
                            hoverEnabled: true
                            cursorShape: Qt.PointingHandCursor
                            onPositionChanged: (mouse) => {
                                var p = mapToItem(editor, mouse.x, mouse.y);
                                editor.trackAiMouseFlick(p.x, p.y);
                            }
                            onClicked: {
                                if (!backend.ai.provisional)
                                    editor.acceptAiFull();
                                editor.forceActiveFocus();
                            }
                        }
                    }
                }

                Text {
                    anchors.left: parent.left
                    anchors.top: parent.top
                    text: "# " + qsTr("Start writing")
                    visible: editor.length === 0
                    color: win.mutedColor
                    font.family: editor.font.family
                    font.pixelSize: editor.font.pixelSize
                    font.weight: editor.font.weight
                }

                property string hoveredLinkUrl: ""
                property real linkHoverX: 0
                property real linkHoverY: 0

                // positionAt() snaps to the nearest caret, even past the end of a
                // line, so only count a character the pointer is inside: the one
                // on either side of that caret, whichever way the text runs.
                function linkUrlUnder(x, y) {
                    var caret = positionAt(x, y);
                    for (var position = Math.max(0, caret - 1);
                         position <= caret && position < length; ++position) {
                        var box = positionToRectangle(position);
                        var next = positionToRectangle(position + 1);
                        // A hidden marker has no width; only a line's last
                        // character needs an estimate.
                        var edge = next.y === box.y
                            ? next.x : box.x + writerFontMetrics.averageCharacterWidth;
                        if (y >= box.y && y < box.y + box.height
                                && x >= Math.min(box.x, edge) && x < Math.max(box.x, edge))
                            return backend.linkUrlAt(position);
                    }
                    return "";
                }

                function charIndexUnder(x, y) {
                    var caret = positionAt(x, y);
                    for (var position = Math.max(0, caret - 1);
                         position <= caret && position < length; ++position) {
                        var box = positionToRectangle(position);
                        var next = positionToRectangle(position + 1);
                        var edge = next.y === box.y
                            ? next.x : box.x + writerFontMetrics.averageCharacterWidth;
                        if (y >= box.y && y < box.y + box.height
                                && x >= Math.min(box.x, edge) && x < Math.max(box.x, edge))
                            return position;
                    }
                    return -1;
                }

                function markdownHitAt(x, y) {
                    var pos = charIndexUnder(x, y);
                    if (pos < 0)
                        return null;
                    var winStart = Math.max(0, pos - 300);
                    var winEnd = Math.min(length, pos + 300);
                    var before = getText(winStart, pos);
                    var after = getText(pos, winEnd);
                    var lineStartOff = before.lastIndexOf("\n") + 1;
                    var lineStart = winStart + lineStartOff;
                    var eol = after.indexOf("\n");
                    var lineEnd = eol < 0 ? winEnd : pos + eol;
                    var line = getText(lineStart, lineEnd);
                    var lineOff = pos - lineStart;
                    var tm = line.match(/^(\s*)([-*+]) \[([ xX])\](\s|$)/);
                    if (tm && lineOff >= tm[1].length && lineOff < tm[1].length + 4)
                        return {kind: "task", checkPos: lineStart + tm[1].length + 3,
                                checked: tm[3].toLowerCase() === "x", label: qsTr("Toggle task")};
                    var wre = /\[\[([^\]\n]+)\]\]/g;
                    var m;
                    while ((m = wre.exec(line)) !== null) {
                        if (lineOff >= m.index && lineOff <= m.index + m[0].length)
                            return {kind: "wiki", target: m[1].split("|")[0].trim(),
                                    label: m[1].split("|")[0].trim()};
                    }
                    var tre = /(^|\s)(#[A-Za-z_][\w/-]*)/g;
                    while ((m = tre.exec(line)) !== null) {
                        var s = m.index + m[1].length;
                        if (lineOff >= s && lineOff < s + m[2].length)
                            return {kind: "tag", target: m[2], label: m[2]};
                    }
                    return null;
                }

                function openWikilinkTarget(target) {
                    var clean = target.trim();
                    if (clean.length === 0)
                        return;
                    var rel = "";
                    if (backend.activeTabIndex >= 0 && backend.activeTabIndex < backend.openTabs.length)
                        rel = backend.openTabs[backend.activeTabIndex].path || "";
                    var resolved = backend.vault ? backend.vault.resolveWikilink(clean, rel) : "";
                    if (!resolved) {
                        backend.setStatus(qsTr("Page not found: %1").arg(clean));
                        return;
                    }
                    win.requestOpen("file://" + encodeURI(backend.vault.vaultDir + "/" + resolved));
                }

                function handleMarkdownClick(x, y) {
                    var hit = markdownHitAt(x, y);
                    if (!hit)
                        return false;
                    if (hit.kind === "task") {
                        var caret = cursorPosition;
                        var cur = getText(hit.checkPos, hit.checkPos + 1);
                        EditorMutations.replaceRange(editor, hit.checkPos, hit.checkPos + 1,
                                                     (cur === "x" || cur === "X") ? " " : "x",
                                                     caret - hit.checkPos, caret - hit.checkPos);
                        return true;
                    }
                    if (hit.kind === "wiki") {
                        openWikilinkTarget(hit.target);
                        return true;
                    }
                    if (hit.kind === "tag") {
                        win.sidebarOpen = true;
                        vaultSidebar.applyTagFilter(hit.target);
                        vaultSidebar.focusFilter();
                        return true;
                    }
                    return false;
                }

                function updateWikiPopup() {
                    if (!activeFocus || !backend.vault) {
                        hideWikiPopup();
                        return;
                    }
                    var pos = cursorPosition;
                    var winStart = Math.max(0, pos - 300);
                    var before = getText(winStart, pos);
                    var nl = before.lastIndexOf("\n");
                    var lineBefore = nl >= 0 ? before.substring(nl + 1) : before;
                    var open = lineBefore.lastIndexOf("[[");
                    if (open < 0) {
                        hideWikiPopup();
                        return;
                    }
                    var query = lineBefore.substring(open + 2);
                    if (query.indexOf("]]") >= 0 || query.indexOf("[") >= 0 || query.indexOf("]") >= 0) {
                        hideWikiPopup();
                        return;
                    }
                    var items = [];
                    var q = query.trim().toLocaleLowerCase();
                    var cols = backend.vault.collections || [];
                    for (var i = 0; i < cols.length && items.length < 8; ++i) {
                        var pages = cols[i].pages || [];
                        for (var j = 0; j < pages.length && items.length < 8; ++j) {
                            if (q.length === 0
                                    || (pages[j].title || "").toLocaleLowerCase().indexOf(q) >= 0)
                                items.push({title: pages[j].title, fileUrl: pages[j].fileUrl});
                        }
                    }
                    if (items.length === 0) {
                        hideWikiPopup();
                        return;
                    }
                    wikiPopup.popupStart = pos - query.length - 2;
                    wikiPopup.popupItems = items;
                    wikiPopup.popupIndex = 0;
                    wikiPopup.popupVisible = true;
                }

                function hideWikiPopup() {
                    wikiPopup.popupVisible = false;
                    wikiPopup.popupItems = [];
                    wikiPopup.popupIndex = 0;
                }

                function acceptWikiPopup(idx) {
                    if (!wikiPopup.popupVisible || idx < 0 || idx >= wikiPopup.popupItems.length)
                        return false;
                    var inserted = "[[" + wikiPopup.popupItems[idx].title + "]]";
                    EditorMutations.replaceRange(editor, wikiPopup.popupStart, cursorPosition, inserted);
                    hideWikiPopup();
                    return true;
                }

                MouseArea {
                    id: editorHoverMouse
                    anchors.fill: parent
                    // TextEdit exposes no click signal; observe presses here and
                    // let them through (propagateComposedEvents, never accepted)
                    // so caret placement and drag-selection stay native.
                    acceptedButtons: Qt.LeftButton
                    propagateComposedEvents: true
                    hoverEnabled: true
                    cursorShape: Qt.IBeamCursor
                    property real pressX: -1
                    property real pressY: -1
                    onPressed: (mouse) => {
                        pressX = mouse.x;
                        pressY = mouse.y;
                        mouse.accepted = false;
                    }
                    onReleased: (mouse) => {
                        mouse.accepted = false;
                        if (pressX >= 0 && Math.abs(mouse.x - pressX) < 6 && Math.abs(mouse.y - pressY) < 6)
                            editor.handleMarkdownClick(mouse.x, mouse.y);
                        pressX = -1;
                        pressY = -1;
                    }
                    onPositionChanged: (mouse) => {
                        editor.linkHoverX = mouse.x;
                        editor.linkHoverY = mouse.y;
                        var url = editor.linkUrlUnder(mouse.x, mouse.y);
                        var hit = url.length === 0 ? editor.markdownHitAt(mouse.x, mouse.y) : null;
                        editor.hoveredLinkUrl = url.length > 0 ? url : (hit ? hit.label : "");
                        mouse.cursorShape = (url.length > 0 || hit) ? Qt.PointingHandCursor : Qt.IBeamCursor;
                        editor.trackAiMouseFlick(mouse.x, mouse.y);
                    }
                    onExited: {
                        editor.hoveredLinkUrl = "";
                        editor.resetAiMouseFlick();
                    }
                }

                ToolTip {
                    visible: editor.hoveredLinkUrl.length > 0
                    x: editor.linkHoverX + 12
                    y: editor.linkHoverY + 20
                    contentItem: Label {
                        objectName: "linkTooltipText"
                        // A destination is document text; AutoText would render
                        // one that looks like HTML instead of showing it.
                        textFormat: Text.PlainText
                        text: editor.hoveredLinkUrl
                        font.family: backend.editorFont
                        font.pixelSize: win.scaledSize(12)
                        elide: Text.ElideMiddle
                    }
                    width: Math.min(implicitWidth, win.width - 32)
                }

                Rectangle {
                    id: quickAskPalette
                    objectName: "quickAskPalette"
                    property string capturedText: ""
                    property int capturedStart: -1
                    property int capturedEnd: -1
                    property string capturedKey: ""
                    property string dispatchedKey: ""
                    property string paletteError: ""
                    property string dismissedKey: ""
                    readonly property bool selectionActive: editor.selectionStart !== editor.selectionEnd
                    readonly property string selectionKey: selectionActive
                        ? (editor.selectedText + "@" + editor.selectionStart + ":" + editor.selectionEnd) : ""
                    readonly property var anchorRect: selectionActive
                        ? editor.positionToRectangle(editor.selectionStart) : editor.cursorRectangle
                    visible: selectionActive && selectionKey !== dismissedKey
                             && (editor.activeFocus || quickAskCustom.activeFocus
                                 || backend.ai.transformBusy || paletteError.length > 0)
                    x: Math.max(0, Math.min(anchorRect.x, editor.width - width - 8))
                    y: Math.max(0, anchorRect.y - height - 8)
                    z: 3
                    width: Math.min(editor.width - 16, quickAskColumn.implicitWidth + 24)
                    implicitHeight: quickAskColumn.implicitHeight + 16
                    color: win.panelColor
                    border.color: win.darkMode ? "#383838" : "#c8c8c8"
                    border.width: 1
                    radius: 6

                    onSelectionKeyChanged: {
                        if (backend.ai.transformBusy) {
                            // Selection moved mid-flight: cancel rather than
                            // let the result land on the new selection, and
                            // recapture so the next dispatch targets THIS
                            // selection, not the cancelled one.
                            backend.ai.cancelTransform();
                            paletteError = "";
                            if (selectionActive) {
                                capturedText = editor.selectedText;
                                capturedStart = editor.selectionStart;
                                capturedEnd = editor.selectionEnd;
                                capturedKey = selectionKey;
                                dispatchedKey = "";
                                backend.ai.transformResult = "";
                            }
                            return;
                        }
                        if (selectionActive) {
                            capturedText = editor.selectedText;
                            capturedStart = editor.selectionStart;
                            capturedEnd = editor.selectionEnd;
                            capturedKey = selectionKey;
                            dispatchedKey = "";
                            paletteError = "";
                            backend.ai.transformResult = "";
                        }
                    }

                    function applyTransformResult(actionIndex) {
                        var result = backend.ai.transformResult;
                        var p = quickAskPalette;
                        if (actionIndex === 2) {
                            backend.copyTextToClipboard(result);
                            return;
                        }
                        if (editor.getText(p.capturedStart, p.capturedEnd) !== p.capturedText) {
                            backend.setStatus(qsTr("Selection changed — result not applied."));
                            return;
                        }
                        if (actionIndex === 0)
                            EditorMutations.replaceRange(editor, p.capturedStart, p.capturedEnd, result);
                        else
                            EditorMutations.replaceRange(editor, p.capturedEnd, p.capturedEnd, result);
                        editor.forceActiveFocus();
                    }

                    Connections {
                        target: backend.ai
                        function onTransformFinished(ok) {
                            if (!ok)
                                quickAskPalette.paletteError = backend.ai.lastError;
                            // Disabling the custom input while busy drops
                            // its focus; hand focus back to the editor
                            // (keeps Alt+1..3 and Esc working) only when
                            // nothing else holds it, so finishing never
                            // steals focus from search or the quick switcher.
                            if (quickAskPalette.selectionActive
                                && quickAskPalette.selectionKey !== quickAskPalette.dismissedKey) {
                                var focusItem = win.activeFocusItem;
                                if (!focusItem || focusItem === editor
                                    || focusItem === quickAskCustom)
                                    editor.forceActiveFocus();
                            }
                        }
                    }

                    ColumnLayout {
                        id: quickAskColumn
                        anchors.fill: parent
                        anchors.margins: 8
                        spacing: 6

                        RowLayout {
                            Layout.fillWidth: true
                            spacing: 6

                            Repeater {
                                model: [qsTr("Rewrite"), qsTr("Shorten"), qsTr("Expand"), qsTr("Fix")]

                                delegate: Rectangle {
                                    required property var modelData
                                    required property int index
                                    implicitWidth: qaPresetLabel.implicitWidth + 16
                                    implicitHeight: win.scaledSize(22)
                                    radius: 4
                                    color: qaPresetMouse.containsMouse
                                        ? Qt.rgba(backend.themeAccent.r, backend.themeAccent.g, backend.themeAccent.b, 0.22)
                                        : "transparent"
                                    border.color: win.darkMode ? "#383838" : "#c8c8c8"
                                    border.width: 1

                                    Label {
                                        id: qaPresetLabel
                                        anchors.centerIn: parent
                                        text: modelData
                                        color: win.textColor
                                        font.family: "IBM Plex Mono"
                                        font.pixelSize: win.scaledSize(10)
                                    }

                                    MouseArea {
                                        id: qaPresetMouse
                                        anchors.fill: parent
                                        hoverEnabled: true
                                        enabled: !backend.ai.transformBusy
                                        cursorShape: Qt.PointingHandCursor
                                        onClicked: {
                                            if (quickAskPalette.selectionKey !== quickAskPalette.capturedKey) {
                                                backend.setStatus(qsTr("Selection changed — result not applied."));
                                                return;
                                            }
                                            var presets = ["rewrite", "shorten", "expand", "fix"];
                                            quickAskPalette.dispatchedKey = quickAskPalette.selectionKey;
                                            quickAskPalette.paletteError = "";
                                            backend.ai.transformSelection(quickAskPalette.capturedText,
                                                                          presets[index]);
                                        }
                                    }
                                }
                            }

                            Label {
                                text: qsTr("Ask:")
                                color: win.mutedColor
                                font.family: "IBM Plex Mono"
                                font.pixelSize: win.scaledSize(10)
                            }

                            TextInput {
                                id: quickAskCustom
                                objectName: "quickAskCustom"
                                Layout.fillWidth: true
                                Layout.minimumWidth: win.scaledSize(120)
                                color: win.textColor
                                font.family: "IBM Plex Mono"
                                font.pixelSize: win.scaledSize(11)
                                clip: true
                                enabled: !backend.ai.transformBusy
                                Keys.onPressed: function(event) {
                                    var altMod = (event.modifiers & Qt.AltModifier)
                                        && !(event.modifiers & (Qt.ControlModifier | Qt.MetaModifier | Qt.ShiftModifier));
                                    if (altMod && quickAskPalette.visible && !backend.ai.transformBusy
                                            && backend.ai.transformResult.length > 0
                                            && event.key >= Qt.Key_1 && event.key <= Qt.Key_3) {
                                        quickAskPalette.applyTransformResult(event.key - Qt.Key_1);
                                        event.accepted = true;
                                    }
                                }
                                Keys.onReturnPressed: {
                                    if (text.trim().length === 0)
                                        return;
                                    if (quickAskPalette.selectionKey !== quickAskPalette.capturedKey) {
                                        backend.setStatus(qsTr("Selection changed — result not applied."));
                                        return;
                                    }
                                    quickAskPalette.dispatchedKey = quickAskPalette.selectionKey;
                                    quickAskPalette.paletteError = "";
                                    backend.ai.transformSelection(quickAskPalette.capturedText,
                                                                  "custom:" + text.trim());
                                }
                                Keys.onEscapePressed: {
                                    if (backend.ai.transformBusy)
                                        backend.ai.cancelTransform();
                                    quickAskPalette.dismissedKey = quickAskPalette.selectionKey;
                                    editor.forceActiveFocus();
                                }
                            }

                            Label {
                                text: "\u00d7"
                                color: win.mutedColor
                                font.pixelSize: win.scaledSize(14)

                                MouseArea {
                                    anchors.fill: parent
                                    cursorShape: Qt.PointingHandCursor
                                    onClicked: {
                                        if (backend.ai.transformBusy)
                                            backend.ai.cancelTransform();
                                        quickAskPalette.dismissedKey = quickAskPalette.selectionKey;
                                        editor.forceActiveFocus();
                                    }
                                }
                            }
                        }

                        Label {
                            Layout.fillWidth: true
                            visible: backend.ai.transformBusy
                                     && backend.ai.transformResult.length === 0
                            text: qsTr("Thinking…")
                            color: win.mutedColor
                            font.family: "IBM Plex Mono"
                            font.pixelSize: win.scaledSize(10)
                        }

                        Label {
                            Layout.fillWidth: true
                            visible: backend.ai.transformResult.length > 0
                            text: backend.ai.transformResult
                            color: win.textColor
                            font.family: "IBM Plex Mono"
                            font.pixelSize: win.scaledSize(11)
                            wrapMode: Text.Wrap
                        }

                        Label {
                            Layout.fillWidth: true
                            visible: !backend.ai.transformBusy && backend.ai.transformResult.length === 0
                                     && quickAskPalette.paletteError.length > 0
                            text: quickAskPalette.paletteError
                            color: win.mutedColor
                            font.family: "IBM Plex Mono"
                            font.pixelSize: win.scaledSize(10)
                            wrapMode: Text.Wrap
                        }

                        RowLayout {
                            Layout.fillWidth: true
                            spacing: 8
                            visible: !backend.ai.transformBusy && backend.ai.transformResult.length > 0

                            Repeater {
                                model: [qsTr("Replace"), qsTr("Insert"), qsTr("Copy")]

                                delegate: Label {
                                    required property var modelData
                                    required property int index
                                    text: modelData
                                    color: backend.themeAccent
                                    font.family: "IBM Plex Mono"
                                    font.pixelSize: win.scaledSize(11)
                                    font.bold: true

                                    MouseArea {
                                        anchors.fill: parent
                                        cursorShape: Qt.PointingHandCursor
                                        onClicked: quickAskPalette.applyTransformResult(index)
                                    }
                                }
                            }
                        }
                    }
                }

                Rectangle {
                    id: wikiPopupFrame
                    visible: wikiPopup.popupVisible && wikiPopup.popupItems.length > 0 && editor.activeFocus
                    x: Math.max(0, Math.min(editor.cursorRectangle.x, editor.width - width))
                    y: editor.cursorRectangle.y + editor.cursorRectangle.height + 4
                    width: Math.min(editor.width - 16, win.scaledSize(280))
                    height: Math.min(wikiPopup.contentHeight, win.scaledSize(224))
                    z: 4
                    color: win.panelColor
                    border.color: win.darkMode ? "#383838" : "#c8c8c8"
                    border.width: 1
                    radius: 6
                    clip: true

                ListView {
                    id: wikiPopup
                    objectName: "wikiPopup"
                    property bool popupVisible: false
                    property var popupItems: []
                    property int popupIndex: 0
                    property int popupStart: -1
                    anchors.fill: parent
                    clip: true
                    model: popupItems
                    currentIndex: popupIndex
                    boundsBehavior: Flickable.StopAtBounds

                    delegate: Rectangle {
                        required property var modelData
                        required property int index
                        width: ListView.view.width
                        implicitHeight: win.scaledSize(28)
                        color: ListView.isCurrentItem
                            ? Qt.rgba(backend.themeAccent.r, backend.themeAccent.g, backend.themeAccent.b, 0.22)
                            : "transparent"

                        Label {
                            anchors.fill: parent
                            anchors.leftMargin: 10
                            anchors.rightMargin: 10
                            verticalAlignment: Text.AlignVCenter
                            text: modelData.title
                            elide: Text.ElideRight
                            color: win.textColor
                            font.family: "IBM Plex Mono"
                            font.pixelSize: win.scaledSize(11)
                        }

                        MouseArea {
                            anchors.fill: parent
                            cursorShape: Qt.PointingHandCursor
                            onClicked: editor.acceptWikiPopup(index)
                        }
                    }

                    }
                }

                Component.onCompleted: {
                    backend.attachDocument(textDocument);
                    forceActiveFocus();
                    if (!backend.modified && backend.fileUrl.toString().length === 0
                            && backend.activeTabIndex >= 0)
                        backend.activateTab(backend.activeTabIndex);
                }
            }

            // Rendered sibling of the source editor: same geometry inside
            // the same Flickable, fed live from the editor's text and
            // rendering Qt's markdown subset in place of the raw source.
            // Proportional system sans here only; the source editor above
            // keeps the mono editorFont.
            TextEdit {
                id: previewView
                objectName: "previewView"
                visible: win.previewOpen
                readOnly: true
                x: editor.x
                y: editor.y
                width: editor.width
                height: Math.max(editorFlick.height - y - 96, implicitHeight + 20)
                // Only parse markdown when the preview is actually shown;
                // otherwise every keystroke pays a full markdown parse in an
                // invisible sibling.
                text: win.previewOpen ? editor.text : ""
                textFormat: TextEdit.MarkdownText
                wrapMode: TextEdit.Wrap
                selectByMouse: true
                activeFocusOnPress: true
                color: win.textColor
                selectedTextColor: win.selectionTextColor
                selectionColor: win.selectionFill
                font.family: "Sans Serif"
                font.pixelSize: win.editorFontPixelSize
                font.weight: Font.Normal
                renderType: Screen.devicePixelRatio % 1 === 0 ? TextEdit.NativeRendering : TextEdit.QtRendering
                onLinkActivated: function(link) { win.openPreviewLink(link); }
            }

            MouseArea {
                id: previewHitMouse
                anchors.fill: previewView
                visible: win.previewOpen
                acceptedButtons: Qt.LeftButton
                propagateComposedEvents: true
                hoverEnabled: true
                cursorShape: Qt.IBeamCursor
                property var pressHit: null
                onPressed: (mouse) => {
                    pressHit = win.previewHitAt(mouse.x, mouse.y);
                    mouse.accepted = pressHit !== null;
                }
                onReleased: (mouse) => {
                    if (pressHit !== null) {
                        win.applyPreviewHit(pressHit);
                        pressHit = null;
                        mouse.accepted = true;
                    } else {
                        mouse.accepted = false;
                    }
                }
                onCanceled: pressHit = null
                onPositionChanged: (mouse) => {
                    cursorShape = win.previewHitAt(mouse.x, mouse.y)
                        ? Qt.PointingHandCursor : Qt.IBeamCursor;
                }
                onExited: cursorShape = Qt.IBeamCursor
            }
        }

        Rectangle {
            id: autoSaveBanner
            objectName: "autoSaveBanner"
            visible: backend.autoSaveSuspended === true
                     && backend.autoSavePausedReason === "external"
            anchors.left: parent.left
            anchors.right: parent.right
            anchors.bottom: parent.bottom
            anchors.leftMargin: win.sidebarWidth + 12
            anchors.rightMargin: 12
            anchors.bottomMargin: win.footerHeight + win.scaledSize(4)
            height: autoSaveBannerRow.implicitHeight + win.scaledSize(16)
            color: win.panelColor
            border.color: win.darkMode ? "#383838" : "#c8c8c8"
            border.width: 1
            radius: 4

            RowLayout {
                id: autoSaveBannerRow
                anchors.fill: parent
                anchors.margins: win.scaledSize(8)
                spacing: 8

                Label {
                    Layout.fillWidth: true
                    text: qsTr("Auto-save paused: file changed outside notesmex")
                    color: win.textColor
                    font.family: "IBM Plex Mono"
                    font.pixelSize: win.scaledSize(11)
                    wrapMode: Text.Wrap
                }

                Label {
                    objectName: "autoSaveReviewButton"
                    text: qsTr("Review")
                    color: backend.themeAccent
                    font.family: "IBM Plex Mono"
                    font.pixelSize: win.scaledSize(11)
                    font.bold: true

                    MouseArea {
                        anchors.fill: parent
                        cursorShape: Qt.PointingHandCursor
                        onClicked: externalChangeDialog.open()
                    }
                }
            }
        }

        Row {
            id: footerStatus
            anchors.left: parent.left
            anchors.bottom: parent.bottom
            anchors.leftMargin: win.sidebarWidth + 12
            anchors.bottomMargin: 10
            spacing: win.scaledSize(12)

            FooterIconButton {
                id: vaultButton
                objectName: "vaultButton"
                iconName: "vault"
                size: win.scaledSize(16)
                iconColor: win.sidebarOpen ? backend.themeAccent : win.mutedColor
                opacity: win.sidebarOpen ? 0.9 : 0.55
                tooltip: qsTr("Collections")
                tooltipColor: win.panelColor
                tooltipTextColor: win.textColor
                onClicked: {
                    win.sidebarOpen = !win.sidebarOpen;
                    if (win.sidebarOpen) {
                        backend.vault.refresh();
                        backend.vault.refreshSyncStatus();
                        vaultSidebar.focusFilter();
                    }
                }
            }

            // Brighter while there are unsaved changes, as in Plain.
            FooterIconButton {
                objectName: "saveButton"
                iconName: "save"
                size: win.scaledSize(16)
                iconColor: backend.modified ? win.textColor : win.mutedColor
                opacity: backend.modified ? 0.9 : 0.55
                tooltip: qsTr("Save")
                tooltipColor: win.panelColor
                tooltipTextColor: win.textColor
                onClicked: backend.save()
            }

            FooterIconButton {
                objectName: "openButton"
                iconName: "open"
                size: win.scaledSize(16)
                iconColor: win.mutedColor
                opacity: 0.55
                tooltip: qsTr("Open")
                tooltipColor: win.panelColor
                tooltipTextColor: win.textColor
                onClicked: backend.openDialog()
            }

            FooterIconButton {
                id: fontButton
                objectName: "fontButton"
                iconName: "font"
                size: win.scaledSize(16)
                iconColor: win.mutedColor
                opacity: 0.55
                // Its tooltip would sit on the list it just opened.
                tooltip: fontPicker.opened ? "" : qsTr("Font")
                tooltipColor: win.panelColor
                tooltipTextColor: win.textColor
                onClicked: fontPicker.opened ? fontPicker.close() : fontPicker.open()
            }

            FooterIconButton {
                id: themeButton
                objectName: "themeButton"
                iconName: "theme"
                size: win.scaledSize(16)
                iconColor: themePicker.opened ? backend.themeAccent : win.mutedColor
                opacity: themePicker.opened ? 0.9 : 0.55
                tooltip: themePicker.opened ? "" : qsTr("Themes (Ctrl+Shift+T)")
                tooltipColor: win.panelColor
                tooltipTextColor: win.textColor
                onClicked: themePicker.opened ? themePicker.close() : themePicker.open()
            }

            FooterIconButton {
                id: aiButton
                objectName: "aiButton"
                property real pulseOpacity: 0.85
                iconName: "ai"
                size: win.scaledSize(16)
                iconColor: backend.ai.lastError.length > 0
                    ? (win.darkMode ? "#e57373" : "#c62828")
                    : (backend.ai.active ? backend.themeAccent : win.mutedColor)
                opacity: backend.ai.loading ? pulseOpacity : (backend.ai.active ? 0.85 : 0.55)
                tooltip: {
                    if (aiSettingsDialog.opened)
                        return "";
                    if (backend.ai.lastError.length > 0)
                        return qsTr("AI error: %1").arg(backend.ai.lastError);
                    if (backend.ai.active)
                        return qsTr("AI: %1 (Ctrl+,)").arg(backend.ai.model);
                    return qsTr("AI Autocomplete (Ctrl+,)");
                }
                tooltipColor: win.panelColor
                tooltipTextColor: win.textColor
                onClicked: aiSettingsDialog.open()

                SequentialAnimation on pulseOpacity {
                    running: backend.ai.loading
                    loops: Animation.Infinite
                    NumberAnimation { from: 0.45; to: 1.0; duration: 450; easing.type: Easing.InOutSine }
                    NumberAnimation { from: 1.0; to: 0.45; duration: 450; easing.type: Easing.InOutSine }
                }
            }

            Rectangle {
                id: aiQuickToggle
                objectName: "aiQuickToggle"
                anchors.verticalCenter: parent.verticalCenter
                implicitWidth: aiQuickLabel.implicitWidth + 12
                implicitHeight: win.scaledSize(18)
                color: backend.ai.active
                    ? Qt.rgba(backend.themeAccent.r, backend.themeAccent.g, backend.themeAccent.b, 0.22)
                    : "transparent"
                border.color: backend.ai.active
                    ? backend.themeAccent
                    : (win.darkMode ? "#383838" : "#c8c8c8")
                border.width: 1
                radius: 3

                Label {
                    id: aiQuickLabel
                    anchors.centerIn: parent
                    text: backend.ai.enabled ? qsTr("AI On") : qsTr("AI Off")
                    color: backend.ai.active ? backend.themeAccent : win.mutedColor
                    font.family: "IBM Plex Mono"
                    font.pixelSize: win.scaledSize(9)
                    font.bold: backend.ai.active
                }

                MouseArea {
                    anchors.fill: parent
                    cursorShape: Qt.PointingHandCursor
                    onClicked: {
                        if (!backend.ai.configured) {
                            aiSettingsDialog.open();
                        } else {
                            backend.ai.enabled = !backend.ai.enabled;
                            editor.forceActiveFocus();
                        }
                    }
                }
            }

            Rectangle {
                id: previewToggle
                objectName: "previewToggle"
                anchors.verticalCenter: parent.verticalCenter
                implicitWidth: previewLabel.implicitWidth + 12
                implicitHeight: win.scaledSize(18)
                color: win.previewOpen
                    ? Qt.rgba(backend.themeAccent.r, backend.themeAccent.g, backend.themeAccent.b, 0.22)
                    : "transparent"
                border.color: win.previewOpen
                    ? backend.themeAccent
                    : (win.darkMode ? "#383838" : "#c8c8c8")
                border.width: 1
                radius: 3

                Label {
                    id: previewLabel
                    anchors.centerIn: parent
                    text: qsTr("Preview")
                    color: win.previewOpen ? backend.themeAccent : win.mutedColor
                    font.family: "IBM Plex Mono"
                    font.pixelSize: win.scaledSize(9)
                    font.bold: win.previewOpen
                }

                MouseArea {
                    anchors.fill: parent
                    cursorShape: Qt.PointingHandCursor
                    onClicked: win.togglePreview()
                }
            }

            Rectangle {
                id: graphToggle
                objectName: "graphToggle"
                anchors.verticalCenter: parent.verticalCenter
                implicitWidth: graphLabel.implicitWidth + 12
                implicitHeight: win.scaledSize(18)
                color: graphDialog.opened
                    ? Qt.rgba(backend.themeAccent.r, backend.themeAccent.g, backend.themeAccent.b, 0.22)
                    : "transparent"
                border.color: graphDialog.opened
                    ? backend.themeAccent
                    : (win.darkMode ? "#383838" : "#c8c8c8")
                border.width: 1
                radius: 3

                Label {
                    id: graphLabel
                    anchors.centerIn: parent
                    text: qsTr("Graph")
                    color: graphDialog.opened ? backend.themeAccent : win.mutedColor
                    font.family: "IBM Plex Mono"
                    font.pixelSize: win.scaledSize(9)
                    font.bold: graphDialog.opened
                }

                MouseArea {
                    anchors.fill: parent
                    cursorShape: Qt.PointingHandCursor
                    onClicked: win.toggleGraph()
                }
            }

            Label {
                visible: backend.ai.autoLatencyLimited
                text: qsTr("AI paused — slow model")
                color: backend.themeAccent
                font.family: "IBM Plex Mono"
                font.pixelSize: win.scaledSize(10)

                MouseArea {
                    anchors.fill: parent
                    cursorShape: Qt.PointingHandCursor
                    onClicked: {
                        backend.ai.triggerNow(editor.rawText(), editor.cursorPosition,
                                              editor.selectionStart !== editor.selectionEnd);
                        editor.forceActiveFocus();
                    }
                }
            }

            FooterIconButton {
                id: syncButton
                objectName: "syncButton"
                iconName: "sync"
                size: win.scaledSize(16)
                iconColor: backend.vault.syncOnline ? backend.themeAccent : win.mutedColor
                opacity: backend.vault.syncOnline ? 0.85 : 0.55
                tooltip: syncDialog.opened ? "" : qsTr("Phone Sync & QR (Ctrl+Shift+Y)")
                tooltipColor: win.panelColor
                tooltipTextColor: win.textColor
                onClicked: syncDialog.open()
            }

            FooterIconButton {
                id: helpButton
                objectName: "helpButton"
                iconName: "help"
                size: win.scaledSize(16)
                iconColor: win.mutedColor
                opacity: 0.55
                tooltip: shortcutsDialog.opened ? "" : qsTr("Controls & Shortcuts (F1)")
                tooltipColor: win.panelColor
                tooltipTextColor: win.textColor
                onClicked: shortcutsDialog.open()
            }
        }

        // The status slot: inline at the end of the footer row while
        // footerStatusInlineWidth is readable, otherwise a panel chip
        // above the footer row (the autoSaveBanner pattern above),
        // stacked over that banner when both show. One label, so the
        // move never duplicates or hides the message.
        Rectangle {
            id: footerStatusSlot
            objectName: "footerStatusSlot"
            visible: backend.status.length > 0
            z: 6
            anchors.left: win.footerStatusChipMode ? parent.left : footerStatus.right
            anchors.leftMargin: win.footerStatusChipMode
                                ? win.sidebarWidth + 12 : win.scaledSize(12)
            anchors.bottom: win.footerStatusChipMode ? parent.bottom : footerStatus.bottom
            anchors.bottomMargin: win.footerStatusChipMode
                ? win.footerHeight + win.scaledSize(4)
                  + (autoSaveBanner.visible ? autoSaveBanner.height + win.scaledSize(8) : 0)
                : (footerStatus.height - height) / 2
            width: win.footerStatusChipMode
                   ? Math.max(0, win.width - win.sidebarWidth - win.scaledSize(24))
                   : win.footerStatusInlineWidth
            height: statusLabel.implicitHeight
                    + (win.footerStatusChipMode ? win.scaledSize(16) : 0)
            color: win.footerStatusChipMode ? win.panelColor : "transparent"
            border.color: win.footerStatusChipMode
                          ? (win.darkMode ? "#383838" : "#c8c8c8") : "transparent"
            border.width: win.footerStatusChipMode ? 1 : 0
            radius: win.footerStatusChipMode ? 4 : 0

            Label {
                id: statusLabel
                objectName: "statusLabel"
                anchors.fill: parent
                anchors.leftMargin: win.footerStatusChipMode ? win.scaledSize(8) : 0
                anchors.rightMargin: win.footerStatusChipMode ? win.scaledSize(8) : 0
                anchors.topMargin: win.footerStatusChipMode ? win.scaledSize(8) : 0
                anchors.bottomMargin: win.footerStatusChipMode ? win.scaledSize(8) : 0
                verticalAlignment: Text.AlignVCenter
                text: backend.status
                // Status carries refusals and guard messages, not just
                // info, so it shows at any width while non-empty.
                color: win.footerStatusChipMode ? win.textColor : win.mutedColor
                opacity: win.footerStatusChipMode ? 0.9 : 0.55
                font.family: "IBM Plex Mono"
                font.pixelSize: win.scaledSize(11)
                visible: text !== ""
                elide: Text.ElideRight
            }
        }

        FontPicker {
            id: fontPicker
            objectName: "fontPicker"
            // Parented to its button, so a press on the button is not a press
            // outside that closes it only for the click to open it again.
            parent: fontButton
            // A popup is not mirrored with its parent, so it opens towards the
            // window's middle from the footer's end it sits at.
            x: Qt.application.layoutDirection === Qt.RightToLeft ? fontButton.width - width + 8 : -8
            y: -height - 10
            width: win.scaledSize(320)
            maximumHeight: Math.min(win.scaledSize(440), win.height - 80)
            fonts: backend.availableFonts
            currentFont: backend.editorFont
            defaultFont: "IBM Plex Mono"
            textScale: win.textScale
            panelColor: win.panelColor
            textColor: win.textColor
            mutedColor: win.mutedColor
            highlightColor: backend.themeAccent
            onFontChosen: function(family) { backend.editorFont = family; }
            onClosed: editor.forceActiveFocus()
        }

        ThemePicker {
            id: themePicker
            objectName: "themePicker"
            parent: themeButton
            x: Qt.application.layoutDirection === Qt.RightToLeft ? themeButton.width - width + 8 : -8
            y: -height - 10
            width: win.scaledSize(310)
            maximumHeight: Math.min(win.scaledSize(480), win.height - 80)
            themes: backend.availableThemes
            currentThemeId: backend.themeId
            wallpaperEnabled: backend.themeWallpaper
            textScale: win.textScale
            panelColor: win.panelColor
            textColor: win.textColor
            mutedColor: win.mutedColor
            highlightColor: backend.themeAccent
            onThemeChosen: function(themeId) { backend.themeId = themeId; }
            onWallpaperToggled: function(enabled) { backend.themeWallpaper = enabled; }
            onClosed: editor.forceActiveFocus()
        }

        Label {
            id: wordCountLabel
            anchors.right: parent.right
            anchors.bottom: parent.bottom
            anchors.rightMargin: 12
            anchors.bottomMargin: 10
            text: qsTr("%n Words", "", backend.wordCount)
            color: win.mutedColor
            opacity: 0.75
            font.family: "IBM Plex Mono"
            font.pixelSize: win.scaledSize(11)
        }


        Pane {
            anchors.top: parent.top
            anchors.left: parent.left
            anchors.right: parent.right
            anchors.topMargin: 12
            anchors.leftMargin: win.sidebarWidth + 12
            anchors.rightMargin: 12
            height: win.scaledSize(win.replaceOpen ? 104 : 56)
            visible: win.searchOpen
            z: 10
            leftPadding: 16
            rightPadding: 8
            topPadding: 0
            bottomPadding: 0
            Material.elevation: 8
            // Reaches here from either field or the buttons beside them.
            Keys.onEscapePressed: function(event) {
                win.closeSearch();
                event.accepted = true;
            }

            background: Rectangle {
                radius: 9
                color: win.panelColor
            }

            RowLayout {
                anchors.fill: parent
                spacing: 8

                Item {
                    Layout.fillWidth: true
                    Layout.fillHeight: true

                    TextInput {
                        id: searchField
                        objectName: "searchField"
                        anchors.left: parent.left
                        anchors.right: parent.right
                        anchors.top: parent.top
                        height: win.replaceOpen ? parent.height / 2 : parent.height
                        verticalAlignment: TextInput.AlignVCenter
                        selectByMouse: true
                        activeFocusOnTab: true
                        color: win.textColor
                        selectionColor: win.selectionFill
                        selectedTextColor: win.selectionTextColor
                        font.pixelSize: win.scaledSize(17)
                        clip: true
                        onTextChanged: searchDelay.restart()
                        Keys.onReturnPressed: function(event) {
                            win.moveSearch((event.modifiers & Qt.ShiftModifier) ? -1 : 1);
                            event.accepted = true;
                        }
                    }

                    TextInput {
                        id: replaceField
                        objectName: "replaceField"
                        anchors.left: parent.left
                        anchors.right: parent.right
                        anchors.bottom: parent.bottom
                        height: parent.height / 2
                        visible: win.replaceOpen
                        verticalAlignment: TextInput.AlignVCenter
                        selectByMouse: true
                        activeFocusOnTab: true
                        clip: true
                        color: win.textColor
                        selectionColor: win.selectionFill
                        selectedTextColor: win.selectionTextColor
                        font.pixelSize: win.scaledSize(17)
                        Keys.onReturnPressed: replaceCurrentButton.clicked()
                    }

                    Label {
                        anchors.verticalCenter: replaceField.verticalCenter
                        text: qsTr("Replace with")
                        visible: win.replaceOpen && replaceField.text.length === 0
                        color: win.mutedColor
                        font.pixelSize: win.scaledSize(17)
                    }

                    Label {
                        anchors.verticalCenter: searchField.verticalCenter
                        text: qsTr("Find")
                        visible: searchField.text.length === 0
                        color: win.mutedColor
                        font.pixelSize: win.scaledSize(17)
                    }
                }

                Label {
                    Layout.preferredWidth: win.scaledSize(58)
                    Layout.fillHeight: true
                    horizontalAlignment: Text.AlignHCenter
                    verticalAlignment: Text.AlignVCenter
                    text: win.searchMatches.length === 0
                        ? "0/0"
                        : (win.searchMatchIndex + 1) + "/" + win.searchMatches.length
                    color: win.darkMode ? win.textColor : "#62635f"
                    font.pixelSize: win.scaledSize(16)
                }

                Button {
                    id: replaceCurrentButton
                    objectName: "replaceButton"
                    visible: win.replaceOpen
                    text: qsTr("Replace")
                    onClicked: {
                        win.flushSearch();
                        if (win.searchMatchIndex < 0) return;
                        var start = win.searchMatches[win.searchMatchIndex];
                        var inserted;
                        win.searchReplacing = true;
                        try {
                            inserted = EditorMutations.replaceRange(editor, start,
                                                                    start + searchField.text.length,
                                                                    replaceField.text);
                        } finally {
                            win.searchReplacing = false;
                        }
                        // Carry on past what was just written, so a replacement
                        // the query also matches is not found again.
                        win.searchMatches = backend.searchMatches(searchField.text);
                        win.searchMatchIndex = win.matchAtOrAfter(start + inserted.length);
                        win.showSearchMatch(true);
                    }
                }

                Button {
                    objectName: "replaceAllButton"
                    visible: win.replaceOpen
                    text: qsTr("All")
                    onClicked: {
                        win.flushSearch();
                        var query = searchField.text;
                        if (query.length === 0 || win.searchMatches.length === 0) return;
                        backend.replaceAll(query, replaceField.text);
                    }
                }

                Rectangle {
                    Layout.preferredWidth: 1
                    Layout.preferredHeight: 34
                    color: win.darkMode ? "#6f6f62" : "#d5d56e"
                }

                SearchIconButton {
                    iconName: "up"
                    iconColor: win.darkMode ? win.textColor : "#62635f"
                    onClicked: win.moveSearch(-1)
                }

                SearchIconButton {
                    iconName: "down"
                    iconColor: win.darkMode ? win.textColor : "#62635f"
                    onClicked: win.moveSearch(1)
                }

                SearchIconButton {
                    iconName: "close"
                    iconColor: win.darkMode ? win.textColor : "#62635f"
                    onClicked: win.closeSearch()
                }
            }
        }

        Rectangle {
            id: quickSwitchBackdrop
            objectName: "quickSwitchBackdrop"
            anchors.fill: parent
            visible: quickSwitch.paletteOpen
            color: Qt.rgba(win.pageColor.r, win.pageColor.g, win.pageColor.b, 0.25)
            z: 19

            MouseArea {
                anchors.fill: parent
                onClicked: win.closeQuickSwitch()
            }
        }

        Rectangle {
            id: quickSwitch
            objectName: "quickSwitchPalette"
            property bool paletteOpen: false
            property var paletteItems: []
            property string paletteSelectedPath: ""
            property bool vaultRefreshPending: false
            readonly property int paletteMaxSearch: 20
            visible: paletteOpen
            anchors.horizontalCenter: parent.horizontalCenter
            anchors.top: parent.top
            anchors.topMargin: win.scaledSize(48)
            width: Math.max(0, Math.min(win.width - 32, win.scaledSize(600)))
            height: quickSwitchColumn.implicitHeight + win.scaledSize(16)
            z: 20
            color: win.panelColor
            border.color: win.darkMode ? "#383838" : "#c8c8c8"
            border.width: 1
            radius: 6
            clip: true

            function setPaletteSelection(idx) {
                if (!paletteItems || idx < 0 || idx >= paletteItems.length) {
                    quickSwitchList.currentIndex = -1;
                    paletteSelectedPath = "";
                    return;
                }
                quickSwitchList.currentIndex = idx;
                var item = paletteItems[idx];
                paletteSelectedPath =
                    item && item.fileUrl ? String(item.fileUrl) : "";
            }

            function refreshPaletteItems(resetSelection) {
                var prevIndex = quickSwitchList.currentIndex;
                var prevPath = paletteSelectedPath;
                if (!prevPath && prevIndex >= 0
                        && prevIndex < paletteItems.length) {
                    var prevItem = paletteItems[prevIndex];
                    if (prevItem && prevItem.fileUrl)
                        prevPath = String(prevItem.fileUrl);
                }
                var q = quickSwitchInput.text.trim();
                var items = [];
                if (backend.vault) {
                    var activeUrl = backend.fileUrl.toString();
                    var results = q.length === 0
                        ? backend.vault.recentPages(12)
                        : backend.vault.searchPages(q);
                    var all = results || [];
                    for (var i = 0; i < all.length; ++i) {
                        if (!all[i] || all[i].fileUrl === activeUrl)
                            continue;
                        if (q.length > 0 && items.length >= paletteMaxSearch)
                            break;
                        items.push(all[i]);
                    }
                }
                paletteItems = items;
                if (items.length === 0) {
                    quickSwitchList.currentIndex = -1;
                    paletteSelectedPath = "";
                } else if (resetSelection) {
                    setPaletteSelection(0);
                } else {
                    var nextIndex = -1;
                    if (prevPath) {
                        for (var j = 0; j < items.length; ++j) {
                            if (items[j] && items[j].fileUrl
                                    && String(items[j].fileUrl) === prevPath) {
                                nextIndex = j;
                                break;
                            }
                        }
                    }
                    if (nextIndex < 0)
                        nextIndex = Math.max(0, Math.min(prevIndex, items.length - 1));
                    setPaletteSelection(nextIndex);
                }
            }

            function movePalette(delta) {
                if (paletteItems.length === 0)
                    return;
                var n = paletteItems.length;
                var next = quickSwitchList.currentIndex + delta;
                if (next < 0)
                    next = n - 1;
                else if (next >= n)
                    next = 0;
                setPaletteSelection(next);
            }

            function activatePaletteItem(idx) {
                var targetPath = "";
                if (idx >= 0 && idx < paletteItems.length) {
                    var tapped = paletteItems[idx];
                    if (tapped && tapped.fileUrl)
                        targetPath = String(tapped.fileUrl);
                }
                if (!targetPath && paletteSelectedPath)
                    targetPath = paletteSelectedPath;
                if (quickSwitchDebounce.running) {
                    quickSwitchDebounce.stop();
                    quickSwitch.vaultRefreshPending = false;
                    quickSwitch.refreshPaletteItems(true);
                }
                if (!targetPath)
                    return;
                var foundIndex = -1;
                for (var i = 0; i < paletteItems.length; ++i) {
                    var candidate = paletteItems[i];
                    if (candidate && candidate.fileUrl
                            && String(candidate.fileUrl) === targetPath) {
                        foundIndex = i;
                        break;
                    }
                }
                if (foundIndex < 0)
                    return;
                var url = paletteItems[foundIndex].fileUrl;
                if (!url)
                    return;
                win.closeQuickSwitch();
                win.requestOpen(url);
            }

            ColumnLayout {
                id: quickSwitchColumn
                anchors.fill: parent
                anchors.margins: 8
                spacing: 6

                Item {
                    Layout.fillWidth: true
                    Layout.preferredHeight: win.scaledSize(28)

                    TextInput {
                        id: quickSwitchInput
                        objectName: "quickSwitchInput"
                        anchors.fill: parent
                        verticalAlignment: TextInput.AlignVCenter
                        activeFocusOnTab: false
                        selectByMouse: true
                        color: win.textColor
                        selectionColor: win.selectionFill
                        selectedTextColor: win.selectionTextColor
                        font.family: "IBM Plex Mono"
                        font.pixelSize: win.scaledSize(13)
                        clip: true
                        onTextChanged: {
                            if (text.trim().length === 0) {
                                quickSwitchDebounce.stop();
                                quickSwitch.vaultRefreshPending = false;
                                quickSwitch.refreshPaletteItems(true);
                            } else {
                                quickSwitch.vaultRefreshPending = false;
                                quickSwitchDebounce.restart();
                            }
                        }
                        Keys.onUpPressed: function(event) {
                            quickSwitch.movePalette(-1);
                            event.accepted = true;
                        }
                        Keys.onDownPressed: function(event) {
                            quickSwitch.movePalette(1);
                            event.accepted = true;
                        }
                        Keys.onReturnPressed: function(event) {
                            quickSwitch.activatePaletteItem(quickSwitchList.currentIndex);
                            event.accepted = true;
                        }
                        Keys.onEnterPressed: function(event) {
                            quickSwitch.activatePaletteItem(quickSwitchList.currentIndex);
                            event.accepted = true;
                        }
                        Keys.onEscapePressed: function(event) {
                            win.closeQuickSwitch();
                            event.accepted = true;
                        }
                        Keys.onTabPressed: function(event) {
                            quickSwitch.activatePaletteItem(quickSwitchList.currentIndex);
                            event.accepted = true;
                        }
                        Keys.onBacktabPressed: function(event) {
                            quickSwitch.movePalette(-1);
                            event.accepted = true;
                        }
                    }

                    Label {
                        anchors.left: parent.left
                        anchors.verticalCenter: parent.verticalCenter
                        text: qsTr("Filter pages...")
                        visible: quickSwitchInput.text.length === 0
                        color: win.mutedColor
                        font: quickSwitchInput.font
                    }
                }

                ListView {
                    id: quickSwitchList
                    objectName: "quickSwitchList"
                    Layout.fillWidth: true
                    Layout.preferredHeight: Math.min(contentHeight, win.scaledSize(288))
                    clip: true
                    model: quickSwitch.paletteItems
                    currentIndex: -1
                    boundsBehavior: Flickable.StopAtBounds
                    highlightMoveDuration: 0

                    delegate: Rectangle {
                        required property var modelData
                        required property int index
                        width: ListView.view.width
                        implicitHeight: qsRow.implicitHeight + 10
                        color: ListView.isCurrentItem
                            ? Qt.rgba(backend.themeAccent.r, backend.themeAccent.g, backend.themeAccent.b, 0.22)
                            : (qsMouse.containsMouse
                               ? (win.darkMode ? "#1e1e1e" : "#ececec")
                               : "transparent")

                        ColumnLayout {
                            id: qsRow
                            anchors.fill: parent
                            anchors.leftMargin: 12
                            anchors.rightMargin: 12
                            anchors.topMargin: 5
                            anchors.bottomMargin: 5
                            spacing: 2

                            RowLayout {
                                Layout.fillWidth: true
                                spacing: 8

                                Label {
                                    Layout.fillWidth: true
                                    text: modelData.title || modelData.path || ""
                                    elide: Text.ElideRight
                                    color: win.textColor
                                    font.family: "IBM Plex Mono"
                                    font.pixelSize: win.scaledSize(11)
                                    font.bold: true
                                }

                                Label {
                                    visible: (modelData.matchedIn || "").length > 0
                                    text: modelData.matchedIn || ""
                                    color: backend.themeAccent
                                    font.family: "IBM Plex Mono"
                                    font.pixelSize: win.scaledSize(9)
                                }
                            }

                            Label {
                                Layout.fillWidth: true
                                visible: (modelData.snippet || "").length > 0
                                         || (modelData.path || "").length > 0
                                text: (modelData.snippet || "").length > 0
                                      ? (modelData.snippet || "").replace(/\n/g, " ")
                                      : (modelData.path || "")
                                color: win.mutedColor
                                font.family: "IBM Plex Mono"
                                font.pixelSize: win.scaledSize(10)
                                maximumLineCount: 1
                                elide: Text.ElideRight
                            }
                        }

                        MouseArea {
                            id: qsMouse
                            anchors.fill: parent
                            hoverEnabled: true
                            cursorShape: Qt.PointingHandCursor
                            onEntered: quickSwitch.setPaletteSelection(index)
                            onClicked: quickSwitch.activatePaletteItem(index)
                        }
                    }
                }

                Label {
                    objectName: "quickSwitchEmpty"
                    visible: quickSwitch.paletteItems.length === 0
                    text: qsTr("No results")
                    color: win.mutedColor
                    font.family: "IBM Plex Mono"
                    font.pixelSize: win.scaledSize(11)
                }
            }

            Timer {
                id: quickSwitchDebounce
                interval: 300
                onTriggered: {
                    var reset = !quickSwitch.vaultRefreshPending;
                    quickSwitch.vaultRefreshPending = false;
                    quickSwitch.refreshPaletteItems(reset);
                }
            }

            Connections {
                target: backend.vault ? backend.vault : null
                function onVaultChanged() {
                    if (quickSwitch.paletteOpen) {
                        quickSwitch.vaultRefreshPending = true;
                        quickSwitchDebounce.restart();
                    }
                }
            }
        }
    }

    Component.onCompleted: {
        var geometry = backend.windowGeometry();
        if (geometry.x >= 0) x = geometry.x;
        if (geometry.y >= 0) y = geometry.y;
        width = geometry.width;
        height = geometry.height;
        if (geometry.maximized) showMaximized();
        sidebarOpen = appSettings.sidebarOpen;
        // First run in a brand-new vault: land on the seeded Welcome page
        // instead of a blank untitled buffer. Deferred until the editor has
        // attached and recovery has restored, so a crash-recovery draft is
        // never replaced or cleared by this auto-open.
        Qt.callLater(function() {
            if (backend.modified || backend.fileUrl.toString().length > 0
                    || backend.openTabs.length > 0 || !backend.vault)
                return;
            var cols = backend.vault.collections || [];
            for (var c = 0; c < cols.length; ++c) {
                var pages = cols[c].pages || [];
                for (var p = 0; p < pages.length; ++p) {
                    if (pages[p].path === "Inbox/Welcome.md") {
                        win.requestOpen("file://" + encodeURI(backend.vault.vaultDir + "/Inbox/Welcome.md"));
                        return;
                    }
                }
            }
        });
    }

    Component.onDestruction: {
        if (lastWindowVisibility !== Window.FullScreen)
            backend.saveWindowGeometry(x, y, width, height, lastWindowVisibility === Window.Maximized);
    }

}
