import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

Rectangle {
    id: root
    objectName: "vaultSidebar"

    property var vault
    property string activeFileUrl: ""
    property bool darkMode: true
    property color panelColor: darkMode ? "#161616" : "#f2f2f2"
    property color textColor: darkMode ? "#d0d0d0" : "#3a3e44"
    property color strongTextColor: darkMode ? "#eeeeee" : "#1f2124"
    property color mutedColor: darkMode ? "#8a8b8c" : "#777a7f"
    property color accentColor: "#428bca"
    property real textScale: 1

    property bool creatingCollection: false
    property string creatingPageIn: ""
    property string renamingPath: ""
    property string renamingDraft: ""
    property string renamingDraftPath: ""
    property string newPageDraft: ""
    property string newPageDraftCollection: ""
    property bool newPageJustCreated: false
    property var collapsedMap: ({})

    property string activeDocumentText: ""
    property var searchResultPaths: null
    property var recentList: []
    property var tagsList: []
    property var backlinksList: []
    property var outgoingList: []
    property var outlineList: []
    property var searchResultsList: []
    property int searchCurrentIndex: 0
    property string lastSearchQuery: ""
    property var historyList: []
    property var collapsedSections: ({})
    property var touchedSections: ({})
    property string armedDeletePath: ""
    // Set imperatively by rebuildFlatRows(); counts every page in every
    // collection regardless of collapse (flatRows drops collapsed pages).
    property int totalPageCount: 0
    property var flatRows: []
    property var flatIndexByPath: ({})
    property var flatIndexByKey: ({})
    property int flatRebuildId: 0

    signal openPageRequested(url pageUrl)
    signal syncRequested()
    signal headingJumpRequested(int position)
    signal restoreVersionRequested(string versionId)
    signal deletePageRequested(string path, url pageUrl)

    onActiveFileUrlChanged: refreshContextSections()
    onVaultChanged: rebuildFlatRows()
    onCollapsedMapChanged: rebuildFlatRows()
    onCreatingPageInChanged: {
        // Fresh intent (programmatic sets included): reset draft and
        // arm one-shot focus before rebuild recreates the delegate.
        // The "+" click pre-seeds draft/collection, so it lands here
        // with a matching collection and is not reset again.
        if (creatingPageIn.length > 0 && newPageDraftCollection !== creatingPageIn) {
            newPageDraft = "";
            newPageDraftCollection = creatingPageIn;
            newPageJustCreated = true;
        }
        rebuildFlatRows();
    }
    onTextScaleChanged: if (treeList) treeList.forceLayout()
    onSearchResultsListChanged: clampSearchCurrentIndex()
    onActiveDocumentTextChanged: {
        contextRefreshTimer.restart();
    }

    Timer {
        id: contextRefreshTimer
        interval: 800
        onTriggered: {
            root.refreshContextSections();
            root.refreshOutline();
        }
    }

    Timer {
        id: searchDebounceTimer
        interval: 300
        onTriggered: root.refreshSearchResults()
    }

    Timer {
        id: deleteArmTimer
        interval: 4000
        onTriggered: root.armedDeletePath = ""
    }

    function scaled(px) {
        return Math.max(1, Math.round(px * textScale));
    }

    function disarmDelete() {
        armedDeletePath = "";
        deleteArmTimer.stop();
    }

    function toggleCollapsed(colName) {
        var next = Object.assign({}, collapsedMap);
        next[colName] = !next[colName];
        collapsedMap = next;
    }

    function flatRowKey(row) {
        if (!row)
            return "";
        if (row.kind === "page")
            return "page:" + (row.path || "");
        if (row.kind === "collection")
            return "collection:" + (row.name || "");
        if (row.kind === "folder")
            return "folder:" + (row.nodePath || "");
        if (row.kind === "newPage")
            return "newPage:" + (row.collection || "");
        return "";
    }

    function flatRowHeight(row) {
        // Header height folds the old between-block gap (uniform ListView
        // spacing is scaled(2); old layout had 4 between collections).
        return (row && (row.kind === "collection" || row.kind === "folder")) ? root.scaled(30) : root.scaled(26);
    }

    // Imperative flatten of vault.collections into treeList rows. Rebuilt
    // synchronously on vaultChanged/collapse/create changes; scroll and
    // currentIndex are restored by row key afterwards instead of resetting
    // to the top on every autosave-driven emit.
    function rebuildFlatRows() {
        var cols = root.vault ? (root.vault.collections || []) : [];
        var rows = [];
        var byPath = {};
        var byKey = {};
        var total = 0;
        for (var i = 0; i < cols.length; ++i) {
            var colName = cols[i].name || "";
            var pages = cols[i].pages || [];
            total += pages.length;
            var collapsed = !!root.collapsedMap[colName];
            var headerRow = {kind: "collection", name: colName, count: pages.length, collapsed: collapsed};
            byKey[root.flatRowKey(headerRow)] = rows.length;
            rows.push(headerRow);
            if (root.creatingPageIn === colName) {
                var newPageRow = {kind: "newPage", collection: colName};
                byKey[root.flatRowKey(newPageRow)] = rows.length;
                rows.push(newPageRow);
            }
            if (collapsed)
                continue;
            // Nested folders (packet N3): synthesize folder rows from
            // page paths (Col/Sub/a.md), deriving folder/depth from
            // path segments. Children keep first-encounter order, so
            // classic 2-segment vaults emit rows in scan order as
            // before. A folder collapsed in collapsedMap[nodePath]
            // hides its whole subtree.
            var treeRoot = {folders: {}, children: []};
            for (var j = 0; j < pages.length; ++j) {
                var page = pages[j];
                var segs = (page.path || "").split("/");
                var node = treeRoot;
                for (var k = 1; k < segs.length - 1; ++k) {
                    var nodePath = segs.slice(0, k + 1).join("/");
                    var folderNode = node.folders[nodePath];
                    if (!folderNode) {
                        folderNode = {nodePath: nodePath, name: segs[k], depth: k, count: 0, children: [], folders: {}};
                        node.folders[nodePath] = folderNode;
                        node.children.push({folder: folderNode});
                    }
                    folderNode.count += 1;
                    node = folderNode;
                }
                node.children.push({page: page, depth: Math.max(0, segs.length - 2)});
            }
            var emitChildren = function(parentNode) {
                for (var c = 0; c < parentNode.children.length; ++c) {
                    var child = parentNode.children[c];
                    if (child.page) {
                        var pg = child.page;
                        var pageRowData = {kind: "page", path: pg.path || "", title: pg.title || "", fileUrl: pg.fileUrl || "", collection: colName, depth: child.depth};
                        byPath[pageRowData.path] = rows.length;
                        byKey[root.flatRowKey(pageRowData)] = rows.length;
                        rows.push(pageRowData);
                    } else {
                        var f = child.folder;
                        var folderCollapsed = !!root.collapsedMap[f.nodePath];
                        var folderRow = {kind: "folder", nodePath: f.nodePath, name: f.name, count: f.count, collapsed: folderCollapsed, depth: f.depth};
                        byKey[root.flatRowKey(folderRow)] = rows.length;
                        rows.push(folderRow);
                        if (root.creatingPageIn === f.nodePath) {
                            var folderNewPageRow = {kind: "newPage", collection: f.nodePath};
                            byKey[root.flatRowKey(folderNewPageRow)] = rows.length;
                            rows.push(folderNewPageRow);
                        }
                        if (!folderCollapsed)
                            emitChildren(f);
                    }
                }
            };
            emitChildren(treeRoot);
        }

        var prevY = treeList ? treeList.contentY : 0;
        var prevCurrentKey = "";
        if (treeList && treeList.currentIndex >= 0 && treeList.currentIndex < flatRows.length)
            prevCurrentKey = root.flatRowKey(flatRows[treeList.currentIndex]);
        var anchorKey = "";
        var anchorOffset = 0;
        if (flatRows.length > 0) {
            var acc = 0;
            var spacingPx = root.scaled(2);
            for (var a = 0; a < flatRows.length; ++a) {
                var h = root.flatRowHeight(flatRows[a]);
                if (prevY < acc + h || a === flatRows.length - 1) {
                    anchorKey = root.flatRowKey(flatRows[a]);
                    anchorOffset = Math.max(0, prevY - acc);
                    break;
                }
                acc += h + spacingPx;
            }
        }

        flatIndexByPath = byPath;
        flatIndexByKey = byKey;
        totalPageCount = total;
        flatRows = rows;
        var gen = ++flatRebuildId;
        if (treeList && prevY > 0)
            treeList.contentY = prevY;
        Qt.callLater(function() {
            if (gen !== root.flatRebuildId || !treeList)
                return;
            if (prevCurrentKey && root.flatIndexByKey[prevCurrentKey] !== undefined)
                treeList.currentIndex = root.flatIndexByKey[prevCurrentKey];
            if (anchorKey && root.flatIndexByKey[anchorKey] !== undefined) {
                treeList.positionViewAtIndex(root.flatIndexByKey[anchorKey], ListView.Beginning);
                treeList.contentY = treeList.contentY + anchorOffset;
            } else if (prevY > 0) {
                treeList.contentY = Math.min(prevY, Math.max(0, treeList.contentHeight - treeList.height));
            }
        });
    }

    // Tree keyboard-current helper: walk page rows only, skipping
    // header/new-page rows. Wired to treeList Keys below; filterInput
    // owns Up/Down for search results while it has focus.
    function stepCurrent(delta) {
        if (!treeList || flatRows.length === 0 || delta === 0)
            return treeList ? treeList.currentIndex : -1;
        var idx = treeList.currentIndex;
        var step = delta < 0 ? -1 : 1;
        var remaining = Math.abs(delta);
        var next = idx;
        while (remaining > 0) {
            var probe = next + step;
            while (probe >= 0 && probe < flatRows.length && flatRows[probe].kind !== "page")
                probe += step;
            if (probe < 0 || probe >= flatRows.length)
                break;
            next = probe;
            remaining -= 1;
        }
        if (next < 0) {
            next = step > 0 ? 0 : flatRows.length - 1;
            while (next >= 0 && next < flatRows.length && flatRows[next].kind !== "page")
                next += step;
            if (next < 0 || next >= flatRows.length)
                return -1;
        }
        // Large deltas (Home/End) from a boundary header never move in
        // the walk above (next === idx on a non-page at the edge), so
        // wrap to the targeted edge and scan inward to its first/last
        // page. Single steps keep the no-move-at-edge behaviour below.
        if (next === idx && idx >= 0 && idx < flatRows.length
                && flatRows[idx].kind !== "page" && Math.abs(delta) > 1) {
            next = step > 0 ? flatRows.length - 1 : 0;
            var landStep = -step;
            while (next >= 0 && next < flatRows.length && flatRows[next].kind !== "page")
                next += landStep;
            if (next < 0 || next >= flatRows.length)
                return idx;
        }
        if (next === idx)
            return idx;
        treeList.currentIndex = next;
        treeList.positionViewAtIndex(next, ListView.EnsureVisible);
        return next;
    }

    // Tree keys act only while treeList itself holds activeFocus.
    // rename/new-page inputs are treeList descendants: their
    // unaccepted keys would bubble up to treeList, so editing state
    // gates them explicitly. filterInput is a sibling (its keys
    // never reach treeList) but is checked for completeness.
    function treeKeysBlocked() {
        return !treeList || !treeList.activeFocus || !treeList.visible
            || root.renamingPath.length > 0 || root.creatingPageIn.length > 0
            || root.creatingCollection || filterInput.activeFocus;
    }

    function sectionCollapsed(sectionKey) {
        return !!root.collapsedSections[sectionKey];
    }

    function toggleSection(sectionKey) {
        var nextTouched = Object.assign({}, root.touchedSections);
        nextTouched[sectionKey] = true;
        root.touchedSections = nextTouched;

        var nextCollapsed = Object.assign({}, root.collapsedSections);
        nextCollapsed[sectionKey] = !nextCollapsed[sectionKey];
        root.collapsedSections = nextCollapsed;
    }

    function applyTagFilter(tag) {
        filterInput.text = tag.replace(/^#/, "");
    }

    function focusFilter() {
        filterInput.forceActiveFocus();
    }

    function firstFilteredPageUrl() {
        if (root.searchResultsList.length > 0)
            return root.searchResultsList[0].fileUrl;
        if (!root.vault)
            return "";
        var cols = root.vault.collections || [];
        for (var i = 0; i < cols.length; ++i) {
            var pages = cols[i].pages || [];
            for (var j = 0; j < pages.length; ++j) {
                if (root.pageMatches(pages[j]))
                    return pages[j].fileUrl;
            }
        }
        return "";
    }

    function clampSearchCurrentIndex() {
        if (root.searchResultsList.length === 0)
            root.searchCurrentIndex = 0;
        else if (root.searchCurrentIndex < 0)
            root.searchCurrentIndex = 0;
        else if (root.searchCurrentIndex >= root.searchResultsList.length)
            root.searchCurrentIndex = root.searchResultsList.length - 1;
    }

    // Selected ranked result; fall back to firstFilteredPageUrl() only when
    // the ranked list is empty, so index 0 keeps its ranked-first priority.
    function selectedSearchPageUrl() {
        if (root.searchResultsList.length > 0) {
            var idx = Math.min(Math.max(root.searchCurrentIndex, 0),
                               root.searchResultsList.length - 1);
            return root.searchResultsList[idx].fileUrl;
        }
        return root.firstFilteredPageUrl();
    }

    function relPathForUrl(url) {
        if (!url || !root.vault)
            return "";
        var p = decodeURIComponent(url.toString().replace(/^file:\/\//, ""));
        var rootPath = root.vault.vaultDir || "";
        if (rootPath.length > 0 && p.indexOf(rootPath + "/") === 0)
            return p.slice(rootPath.length + 1);
        return "";
    }

    function pageMatches(page) {
        var q = filterInput.text.trim();
        if (q.length === 0)
            return true;
        if (root.searchResultPaths !== null)
            return !!root.searchResultPaths[page.path || ""];
        return (page.title || "").toLocaleLowerCase().indexOf(q.toLocaleLowerCase()) !== -1;
    }

    function refreshSearchResults() {
        var q = filterInput.text.trim();
        if (q.length === 0 || !root.vault) {
            root.searchResultPaths = null;
            root.searchResultsList = [];
            root.lastSearchQuery = q;
            root.searchCurrentIndex = 0;
            return;
        }
        var isNewQuery = q !== root.lastSearchQuery;
        var set = {};
        var res = root.vault.searchPages(q);
        for (var i = 0; i < res.length; ++i)
            set[res[i].path] = true;
        root.searchResultPaths = set;
        root.searchResultsList = res;
        root.lastSearchQuery = q;
        if (isNewQuery)
            root.searchCurrentIndex = 0;
        else
            root.clampSearchCurrentIndex();
    }

    function refreshContextSections() {
        if (!root.vault) {
            root.recentList = [];
            root.tagsList = [];
            root.backlinksList = [];
            root.outgoingList = [];
            return;
        }
        root.recentList = root.vault.recentPages(12).filter(function(p) {
            return p.fileUrl !== root.activeFileUrl;
        });
        var cols = root.vault.collections || [];
        if (cols.length === 1 && root.recentList.length > 0) {
            var firstPaths = {};
            var firstPages = cols[0].pages || [];
            for (var i = 0; i < firstPages.length; ++i)
                firstPaths[firstPages[i].path || ""] = true;
            var allContained = true;
            for (var j = 0; j < root.recentList.length; ++j) {
                if (!firstPaths[root.recentList[j].path || ""]) {
                    allContained = false;
                    break;
                }
            }
            if (allContained)
                root.recentList = [];
        }
        root.recentList = root.recentList.slice(0, 6);
        root.tagsList = (root.vault.tags || []).slice(0, 12);
        if (root.activeFileUrl && root.activeFileUrl.length > 0) {
            root.backlinksList = root.vault.backlinksFor(root.activeFileUrl).slice(0, 6);
            root.outgoingList = root.vault.outgoingLinksFor(root.activeFileUrl).slice(0, 6);
        } else {
            root.backlinksList = [];
            root.outgoingList = [];
        }
        var rel = root.relPathForUrl(root.activeFileUrl);
        root.historyList = (rel ? root.vault.pageHistory(rel) : []).slice(0, 20);
        if (!root.touchedSections["recent"]) {
            var shouldCollapseRecent = root.backlinksList.length > 0
                    || root.historyList.length > 0;
            if (!!root.collapsedSections["recent"] !== shouldCollapseRecent) {
                var nextCollapsed = Object.assign({}, root.collapsedSections);
                nextCollapsed["recent"] = shouldCollapseRecent;
                root.collapsedSections = nextCollapsed;
            }
        }
    }

    function refreshOutline() {
        var out = [];
        var offset = 0;
        var fenceChar = "";
        var fenceLength = 0;
        var lines = root.activeDocumentText.split("\n");
        for (var i = 0; i < lines.length; ++i) {
            var line = lines[i];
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
                var m = line.match(/^(#{1,6})\s+(.*)$/);
                if (m)
                    out.push({title: m[2].trim(), level: m[1].length, position: offset});
            }
            offset += line.length + 1;
        }
        root.outlineList = out.slice(0, 60);
    }

    function formatVersionSize(bytes) {
        var size = Number(bytes) || 0;
        if (size < 1024)
            return "< 1 KB";
        var kb = size / 1024;
        return (kb < 10 ? kb.toFixed(1) : String(Math.round(kb))) + " KB";
    }

    Connections {
        target: root.vault
        function onVaultChanged() {
            // Tree model rebuild is synchronous (create/rename/delete must
            // appear immediately); context/search queries stay debounced
            // (an autosave must not synchronously re-run them).
            root.rebuildFlatRows();
            contextRefreshTimer.restart();
            searchDebounceTimer.restart();
        }
    }

    Component.onCompleted: {
        rebuildFlatRows();
        refreshContextSections();
    }

    color: panelColor

    Rectangle {
        anchors.top: parent.top
        anchors.bottom: parent.bottom
        anchors.right: parent.right
        width: 1
        color: root.darkMode ? "#262626" : "#dfdfdf"
    }

    ColumnLayout {
        anchors.fill: parent
        anchors.rightMargin: 1
        spacing: 0

        // Top bar
        RowLayout {
            Layout.fillWidth: true
            Layout.margins: 12
            Layout.bottomMargin: 8
            spacing: 6

            Label {
                Layout.fillWidth: true
                text: qsTr("COLLECTIONS")
                color: root.mutedColor
                font.family: "IBM Plex Mono"
                font.pixelSize: root.scaled(10)
                font.bold: true
            }

            Rectangle {
                implicitWidth: newColLabel.implicitWidth + 12
                implicitHeight: root.scaled(22)
                color: newColMouse.containsMouse
                    ? (root.darkMode ? "#262626" : "#e6e6e6")
                    : "transparent"
                border.color: root.darkMode ? "#333333" : "#d0d0d0"
                border.width: 1

                Label {
                    id: newColLabel
                    anchors.centerIn: parent
                    text: "+ " + qsTr("New")
                    color: root.textColor
                    font.family: "IBM Plex Mono"
                    font.pixelSize: root.scaled(10)
                }

                MouseArea {
                    id: newColMouse
                    anchors.fill: parent
                    hoverEnabled: true
                    cursorShape: Qt.PointingHandCursor
                    onClicked: {
                        root.creatingCollection = !root.creatingCollection;
                        if (root.creatingCollection) {
                            newCollectionInput.text = "";
                            newCollectionInput.forceActiveFocus();
                        }
                    }
                }
            }
        }

        // Inline new collection input
        Rectangle {
            Layout.fillWidth: true
            Layout.leftMargin: 12
            Layout.rightMargin: 12
            Layout.bottomMargin: 8
            implicitHeight: root.scaled(28)
            visible: root.creatingCollection
            color: root.darkMode ? "#101010" : "#ffffff"
            border.color: root.accentColor
            border.width: 1

            TextInput {
                id: newCollectionInput
                objectName: "newCollectionInput"
                anchors.fill: parent
                anchors.leftMargin: 8
                anchors.rightMargin: 8
                verticalAlignment: TextInput.AlignVCenter
                color: root.strongTextColor
                font.family: "IBM Plex Mono"
                font.pixelSize: root.scaled(11)
                clip: true
                Keys.onEscapePressed: root.creatingCollection = false
                Keys.onReturnPressed: {
                    if (root.vault && text.trim().length > 0)
                        root.vault.createCollection(text.trim());
                    root.creatingCollection = false;
                }
                Keys.onEnterPressed: Keys.onReturnPressed(event)
            }

            Label {
                anchors.left: newCollectionInput.left
                anchors.verticalCenter: parent.verticalCenter
                text: qsTr("Collection name...")
                visible: newCollectionInput.text.length === 0
                color: root.mutedColor
                font: newCollectionInput.font
            }
        }

        // Filter pages
        Rectangle {
            Layout.fillWidth: true
            Layout.leftMargin: 12
            Layout.rightMargin: 12
            Layout.bottomMargin: 8
            implicitHeight: root.scaled(26)
            color: root.darkMode ? "#111111" : "#ffffff"
            border.color: filterInput.activeFocus
                ? root.accentColor
                : (root.darkMode ? "#2a2a2a" : "#d8d8d8")
            border.width: 1

            TextInput {
                id: filterInput
                objectName: "filterInput"
                anchors.fill: parent
                anchors.leftMargin: 8
                anchors.rightMargin: 8
                verticalAlignment: TextInput.AlignVCenter
                color: root.textColor
                font.family: "IBM Plex Mono"
                font.pixelSize: root.scaled(11)
                clip: true
                onTextChanged: searchDebounceTimer.restart()
                Keys.onUpPressed: {
                    if (root.searchResultsList.length > 0)
                        root.searchCurrentIndex = Math.max(0, root.searchCurrentIndex - 1);
                    event.accepted = true;
                }
                Keys.onDownPressed: {
                    if (root.searchResultsList.length > 0)
                        root.searchCurrentIndex = Math.min(root.searchResultsList.length - 1,
                                                           root.searchCurrentIndex + 1);
                    event.accepted = true;
                }
                Keys.onReturnPressed: {
                    // Sync-refresh first, preserving the selection Enter was
                    // pressed on (clamped to the refreshed list).
                    var selectedIndex = root.searchCurrentIndex;
                    root.refreshSearchResults();
                    root.searchCurrentIndex = root.searchResultsList.length > 0
                        ? Math.min(Math.max(selectedIndex, 0), root.searchResultsList.length - 1)
                        : 0;
                    var u = root.selectedSearchPageUrl();
                    if (u)
                        root.openPageRequested(u);
                }
                Keys.onEnterPressed: Keys.onReturnPressed(event)
            }

            Label {
                anchors.left: filterInput.left
                anchors.verticalCenter: parent.verticalCenter
                text: qsTr("Filter pages...")
                visible: filterInput.text.length === 0
                color: root.mutedColor
                opacity: 0.75
                font: filterInput.font
            }
        }

        Label {
            objectName: "emptyVaultLabel"
            visible: root.totalPageCount === 0
                     && filterInput.text.trim().length === 0
            Layout.leftMargin: 12
            Layout.topMargin: 8
            text: qsTr("No pages yet")
            color: root.mutedColor
            font.family: "IBM Plex Mono"
            font.pixelSize: root.scaled(11)
        }

        // Collections + pages list: virtualized ListView over the flattened
        // rows from rebuildFlatRows(). Only viewport (+cacheBuffer)
        // delegates are instantiated, independent of page count.
        ListView {
            id: treeList
            objectName: "treeList"
            visible: filterInput.text.trim().length === 0
            Layout.fillWidth: true
            Layout.fillHeight: true
            Layout.minimumHeight: root.scaled(120)
            clip: true
            boundsBehavior: Flickable.StopAtBounds
            spacing: root.scaled(2)
            reuseItems: false
            cacheBuffer: root.scaled(130)
            currentIndex: -1
            highlightMoveDuration: 0
            // focus:true makes treeList eligible for activeFocus (row
            // clicks force it); keyNavigationEnabled off so the Keys
            // handlers below own Up/Down (stepCurrent skips headers)
            // instead of ListView stepping onto every row.
            focus: true
            keyNavigationEnabled: false
            model: root.flatRows

            Keys.onUpPressed: {
                if (root.treeKeysBlocked()) {
                    event.accepted = true;
                    return;
                }
                root.stepCurrent(-1);
                event.accepted = true;
            }
            Keys.onDownPressed: {
                if (root.treeKeysBlocked()) {
                    event.accepted = true;
                    return;
                }
                root.stepCurrent(1);
                event.accepted = true;
            }
            // This Qt has no Keys.onHomePressed/onEndPressed signals
            // (load error: "Cannot assign to non-existent property
            // onEndPressed"), so Home/End are caught from the generic
            // Keys.onPressed. With no current row, stepCurrent(-1)
            // lands on the last page and stepCurrent(1) on the first,
            // so Home/End swap.
            Keys.onPressed: {
                if (event.key !== Qt.Key_Home && event.key !== Qt.Key_End)
                    return;
                if (root.treeKeysBlocked()) {
                    event.accepted = true;
                    return;
                }
                if (event.key === Qt.Key_Home)
                    root.stepCurrent(treeList.currentIndex < 0 ? 1 : -root.flatRows.length);
                else
                    root.stepCurrent(treeList.currentIndex < 0 ? -1 : root.flatRows.length);
                event.accepted = true;
            }
            Keys.onReturnPressed: {
                if (root.treeKeysBlocked()) {
                    event.accepted = true;
                    return;
                }
                if (treeList.currentIndex >= 0 && treeList.currentIndex < root.flatRows.length) {
                    var row = root.flatRows[treeList.currentIndex];
                    if (row && row.kind === "page")
                        root.openPageRequested(row.fileUrl || "");
                }
                event.accepted = true;
            }
            Keys.onEnterPressed: Keys.onReturnPressed(event)

            delegate: Rectangle {
                id: treeRow
                required property var modelData
                required property int index
                readonly property string rowKind: modelData ? (modelData.kind || "") : ""
                readonly property var safeModelData: modelData ? modelData : ({})
                readonly property bool isCollectionRow: rowKind === "collection"
                readonly property bool isFolderRow: rowKind === "folder"
                readonly property string nodePath: isCollectionRow ? (modelData.name || "")
                    : (isFolderRow ? (modelData.nodePath || "") : "")
                readonly property bool isNewPageRow: rowKind === "newPage"
                readonly property bool isPageRow: rowKind === "page"
                readonly property string pagePath: modelData ? (modelData.path || "") : ""
                readonly property bool isActive: isPageRow && root.activeFileUrl === (modelData.fileUrl || "")
                readonly property bool deleteArmed: isPageRow && root.armedDeletePath === pagePath
                readonly property bool isCurrent: ListView.isCurrentItem
                objectName: isPageRow ? "pageRow" : (isCollectionRow ? "collectionRow" : (isFolderRow ? "folderRow" : "newPageRow"))
                width: ListView.view ? ListView.view.width : 0
                height: root.flatRowHeight(modelData)
                // Colour priority: active > keyboard-current > hover.
                color: isCollectionRow || isFolderRow
                    ? (colHover.containsMouse ? (root.darkMode ? "#1f1f1f" : "#eaeaea") : "transparent")
                    : (isPageRow
                       ? (isActive
                          ? Qt.rgba(root.accentColor.r, root.accentColor.g, root.accentColor.b, 0.2)
                          : (isCurrent
                             ? Qt.rgba(root.accentColor.r, root.accentColor.g, root.accentColor.b, 0.12)
                             : (pageMouse.containsMouse ? (root.darkMode ? "#1e1e1e" : "#ececec") : "transparent")))
                       : "transparent")

                function seedRenameInput(input) {
                    var seed = (root.renamingDraftPath === pagePath && root.renamingDraft.length > 0)
                               ? root.renamingDraft : (modelData.title || "");
                    if (input.text !== seed)
                        input.text = seed;
                }

                function seedNewPageInput(input) {
                    var seed = (root.newPageDraftCollection === (modelData.collection || ""))
                               ? root.newPageDraft : "";
                    if (input.text !== seed)
                        input.text = seed;
                }

                // Collection/folder header row
                Item {
                    anchors.fill: parent
                    visible: treeRow.isCollectionRow || treeRow.isFolderRow

                    MouseArea {
                        id: colHover
                        anchors.fill: parent
                        hoverEnabled: true
                        cursorShape: Qt.PointingHandCursor
                        onClicked: {
                            treeList.currentIndex = treeRow.index;
                            root.toggleCollapsed(treeRow.nodePath);
                            if (root.renamingPath.length === 0 && root.creatingPageIn.length === 0)
                                treeList.forceActiveFocus();
                        }
                    }

                    RowLayout {
                        anchors.fill: parent
                        anchors.leftMargin: 12 + (treeRow.isFolderRow ? (treeRow.safeModelData.depth || 0) * 12 : 0)
                        anchors.rightMargin: 8
                        spacing: 6

                        Label {
                            text: treeRow.safeModelData.collapsed ? "▸" : "▾"
                            color: root.mutedColor
                            font.family: "IBM Plex Mono"
                            font.pixelSize: root.scaled(10)
                        }

                        Label {
                            Layout.fillWidth: true
                            text: String(treeRow.safeModelData.name || "")
                            elide: Text.ElideRight
                            color: root.strongTextColor
                            font.family: "IBM Plex Mono"
                            font.pixelSize: root.scaled(12)
                            font.bold: true
                        }

                        Label {
                            text: String(treeRow.safeModelData.count)
                            color: root.mutedColor
                            opacity: 0.7
                            font.family: "IBM Plex Mono"
                            font.pixelSize: root.scaled(10)
                        }

                        Rectangle {
                            implicitWidth: root.scaled(20)
                            implicitHeight: root.scaled(20)
                            color: addPageMouse.containsMouse
                                ? (root.darkMode ? "#2d2d2d" : "#dcdcdc")
                                : "transparent"

                            Label {
                                anchors.centerIn: parent
                                text: "+"
                                color: root.textColor
                                font.family: "IBM Plex Mono"
                                font.pixelSize: root.scaled(12)
                            }

                            MouseArea {
                                id: addPageMouse
                                anchors.fill: parent
                                hoverEnabled: true
                                cursorShape: Qt.PointingHandCursor
                                onClicked: {
                                    if (treeRow.safeModelData.collapsed)
                                        root.toggleCollapsed(treeRow.nodePath);
                                    if (root.creatingPageIn !== treeRow.nodePath) {
                                        root.newPageDraft = "";
                                        root.newPageDraftCollection = treeRow.nodePath;
                                        root.newPageJustCreated = true;
                                        root.creatingPageIn = treeRow.nodePath;
                                    }
                                }
                            }
                        }
                    }
                }

                // Inline new page box for this collection
                Item {
                    anchors.fill: parent
                    visible: treeRow.isNewPageRow

                    Rectangle {
                        anchors.fill: parent
                        anchors.leftMargin: 22
                        anchors.rightMargin: 10
                        color: root.darkMode ? "#101010" : "#ffffff"
                        border.color: root.accentColor
                        border.width: 1

                        TextInput {
                            id: newPageInput
                            anchors.fill: parent
                            anchors.leftMargin: 6
                            anchors.rightMargin: 6
                            verticalAlignment: TextInput.AlignVCenter
                            color: root.strongTextColor
                            font.family: "IBM Plex Mono"
                            font.pixelSize: root.scaled(11)
                            clip: true
                            onTextChanged: {
                                if (treeRow.isNewPageRow) {
                                    root.newPageDraft = text;
                                    root.newPageDraftCollection = treeRow.safeModelData.collection || "";
                                }
                            }
                            Component.onCompleted: {
                                if (treeRow.isNewPageRow) {
                                    treeRow.seedNewPageInput(newPageInput);
                                    if (root.newPageJustCreated) {
                                        root.newPageJustCreated = false;
                                        forceActiveFocus();
                                    }
                                }
                            }
                            Keys.onEscapePressed: {
                                root.creatingPageIn = "";
                                root.newPageDraft = "";
                                root.newPageDraftCollection = "";
                                root.newPageJustCreated = false;
                            }
                            Keys.onReturnPressed: {
                                if (root.vault && text.trim().length > 0) {
                                    var url = root.vault.createPage(
                                        treeRow.safeModelData.collection, text.trim());
                                    if (url.toString().length > 0)
                                        root.openPageRequested(url);
                                }
                                root.creatingPageIn = "";
                                root.newPageDraft = "";
                                root.newPageDraftCollection = "";
                                root.newPageJustCreated = false;
                            }
                            Keys.onEnterPressed: Keys.onReturnPressed(event)
                        }

                        Label {
                            anchors.left: newPageInput.left
                            anchors.verticalCenter: parent.verticalCenter
                            text: qsTr("Page title...")
                            visible: newPageInput.text.length === 0
                            color: root.mutedColor
                            font: newPageInput.font
                        }
                    }
                }

                // Page row
                Item {
                    anchors.fill: parent
                    visible: treeRow.isPageRow

                    Label {
                        anchors.left: parent.left
                        anchors.right: deleteLabel.left
                        anchors.verticalCenter: parent.verticalCenter
                        anchors.leftMargin: 24 + (treeRow.safeModelData.depth || 0) * 12
                        anchors.rightMargin: 6
                        visible: root.renamingPath !== treeRow.pagePath
                        text: String(treeRow.safeModelData.title || "")
                        elide: Text.ElideRight
                        color: treeRow.isActive ? root.strongTextColor : root.textColor
                        font.family: "IBM Plex Mono"
                        font.pixelSize: root.scaled(11)
                        font.bold: treeRow.isActive

                        // Nested rows carry folder context only via indent
                        // and the folder header above; hovering names the
                        // full vault-relative path (same string deletePage
                        // and the Main.qml status messages receive).
                        ToolTip {
                            visible: (treeRow.safeModelData.depth || 0) > 0
                                     && pageMouse.containsMouse
                                     && !deleteMouse.containsMouse
                                     && root.renamingPath !== treeRow.pagePath
                            delay: 400
                            text: treeRow.pagePath
                        }
                    }

                    TextInput {
                        id: renameInput
                        anchors.left: parent.left
                        anchors.right: parent.right
                        anchors.verticalCenter: parent.verticalCenter
                        anchors.leftMargin: 24 + (treeRow.safeModelData.depth || 0) * 12
                        anchors.rightMargin: 10
                        visible: root.renamingPath === treeRow.pagePath
                        color: root.strongTextColor
                        font.family: "IBM Plex Mono"
                        font.pixelSize: root.scaled(11)
                        clip: true
                        onTextChanged: {
                            if (visible) {
                                root.renamingDraft = text;
                                root.renamingDraftPath = treeRow.pagePath;
                            }
                        }
                        onVisibleChanged: {
                            if (visible) {
                                treeRow.seedRenameInput(renameInput);
                                forceActiveFocus();
                            }
                        }
                        Component.onCompleted: {
                            if (visible) {
                                treeRow.seedRenameInput(renameInput);
                                forceActiveFocus();
                            }
                        }
                        onAccepted: {
                            if (root.vault)
                                root.vault.renamePage(treeRow.pagePath, text.trim());
                            root.renamingPath = "";
                            root.renamingDraft = "";
                            root.renamingDraftPath = "";
                        }
                        Keys.onEscapePressed: {
                            root.renamingPath = "";
                            root.renamingDraft = "";
                            root.renamingDraftPath = "";
                        }
                    }

                    MouseArea {
                        id: pageMouse
                        anchors.fill: parent
                        hoverEnabled: true
                        cursorShape: Qt.PointingHandCursor
                        onClicked: {
                            treeList.currentIndex = treeRow.index;
                            root.openPageRequested(treeRow.safeModelData.fileUrl);
                            if (root.renamingPath.length === 0 && root.creatingPageIn.length === 0)
                                treeList.forceActiveFocus();
                        }
                        onDoubleClicked: {
                            root.renamingDraft = treeRow.safeModelData.title || "";
                            root.renamingDraftPath = treeRow.pagePath;
                            root.renamingPath = treeRow.pagePath;
                        }
                    }

                    Label {
                        id: deleteLabel
                        objectName: "deletePageLabel"
                        anchors.right: parent.right
                        anchors.verticalCenter: parent.verticalCenter
                        anchors.rightMargin: 10
                        visible: root.renamingPath !== treeRow.pagePath
                        text: treeRow.deleteArmed ? qsTr("Click again to delete") : qsTr("Delete")
                        color: treeRow.deleteArmed
                            ? (root.darkMode ? "#e57373" : "#c62828")
                            : root.mutedColor
                        font.family: "IBM Plex Mono"
                        font.pixelSize: root.scaled(10)
                        font.bold: treeRow.deleteArmed

                        MouseArea {
                            id: deleteMouse
                            anchors.fill: parent
                            hoverEnabled: true
                            cursorShape: Qt.PointingHandCursor
                            onClicked: {
                                if (!treeRow.deleteArmed) {
                                    root.armedDeletePath = treeRow.pagePath;
                                    deleteArmTimer.restart();
                                    return;
                                }
                                root.disarmDelete();
                                root.deletePageRequested(treeRow.pagePath, treeRow.safeModelData.fileUrl);
                            }
                        }

                        // Visible arm text is unchanged and identical for
                        // flat and nested rows; the hover text names the
                        // exact nested path about to be deleted.
                        ToolTip {
                            visible: deleteMouse.containsMouse
                            delay: 400
                            text: (treeRow.deleteArmed ? qsTr("Click again to delete") : qsTr("Delete"))
                                  + " " + treeRow.pagePath
                        }
                    }
                }
            }
        }

        // Ranked full-text results while the filter is non-empty
        Flickable {
            id: searchFlick
            Layout.fillWidth: true
            Layout.fillHeight: true
            visible: filterInput.text.trim().length > 0
            contentWidth: width
            contentHeight: searchColumn.implicitHeight + 12
            clip: true
            boundsBehavior: Flickable.StopAtBounds

            ColumnLayout {
                id: searchColumn
                width: parent.width
                spacing: 2

                Label {
                    visible: root.searchResultsList.length === 0
                    Layout.leftMargin: 12
                    Layout.topMargin: 8
                    text: qsTr("No results")
                    color: root.mutedColor
                    font.family: "IBM Plex Mono"
                    font.pixelSize: root.scaled(11)
                }

                Repeater {
                    model: root.searchResultsList

                    Rectangle {
                        id: searchResultRow
                        required property var modelData
                        required property int index
                        readonly property bool isCurrent: index === root.searchCurrentIndex
                        Layout.fillWidth: true
                        implicitHeight: searchRow.implicitHeight + 10
                        color: isCurrent
                            ? Qt.rgba(root.accentColor.r, root.accentColor.g, root.accentColor.b, 0.22)
                            : (searchMouse.containsMouse
                               ? (root.darkMode ? "#1e1e1e" : "#ececec") : "transparent")
                        border.color: isCurrent ? root.accentColor : "transparent"
                        border.width: isCurrent ? 1 : 0
                        onIsCurrentChanged: {
                            if (!isCurrent || height === 0 || searchFlick.height === 0)
                                return;
                            if (y < searchFlick.contentY)
                                searchFlick.contentY = y;
                            else if (y + height > searchFlick.contentY + searchFlick.height)
                                searchFlick.contentY = y + height - searchFlick.height;
                        }

                        ColumnLayout {
                            id: searchRow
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
                                    text: searchResultRow.modelData.title
                                    elide: Text.ElideRight
                                    color: root.strongTextColor
                                    font.family: "IBM Plex Mono"
                                    font.pixelSize: root.scaled(11)
                                    font.bold: true
                                }

                                Label {
                                    text: searchResultRow.modelData.matchedIn
                                    color: root.accentColor
                                    font.family: "IBM Plex Mono"
                                    font.pixelSize: root.scaled(9)
                                }
                            }

                            Label {
                                Layout.fillWidth: true
                                visible: (searchResultRow.modelData.snippet || "").length > 0
                                text: (searchResultRow.modelData.snippet || "").replace(/\n/g, " ")
                                color: root.mutedColor
                                font.family: "IBM Plex Mono"
                                font.pixelSize: root.scaled(10)
                                maximumLineCount: 2
                                elide: Text.ElideRight
                            }
                        }

                        MouseArea {
                            id: searchMouse
                            anchors.fill: parent
                            hoverEnabled: true
                            cursorShape: Qt.PointingHandCursor
                            onContainsMouseChanged: {
                                if (containsMouse)
                                    root.searchCurrentIndex = searchResultRow.index;
                            }
                            onClicked: {
                                root.searchCurrentIndex = searchResultRow.index;
                                root.openPageRequested(searchResultRow.modelData.fileUrl);
                            }
                        }
                    }
                }
            }
        }

        // Context sections: recent, tags, backlinks, outgoing links, outline
        Component {
            id: contextPageRow

            Rectangle {
                required property var modelData
                Layout.fillWidth: true
                implicitHeight: root.scaled(24)
                color: contextRowMouse.containsMouse
                    ? (root.darkMode ? "#1e1e1e" : "#ececec") : "transparent"

                Label {
                    anchors.left: parent.left
                    anchors.right: parent.right
                    anchors.verticalCenter: parent.verticalCenter
                    anchors.leftMargin: 24
                    anchors.rightMargin: 10
                    text: modelData.title || modelData.path || ""
                    elide: Text.ElideRight
                    color: root.textColor
                    font.family: "IBM Plex Mono"
                    font.pixelSize: root.scaled(11)
                }

                MouseArea {
                    id: contextRowMouse
                    anchors.fill: parent
                    hoverEnabled: true
                    cursorShape: Qt.PointingHandCursor
                    onClicked: root.openPageRequested(modelData.fileUrl)
                }
            }
        }

        Rectangle {
            Layout.fillWidth: true
            height: 1
            visible: contextFlick.visible
            color: root.darkMode ? "#262626" : "#dfdfdf"
        }

        Flickable {
            id: contextFlick
            Layout.fillWidth: true
            Layout.maximumHeight: root.scaled(250)
            implicitHeight: !visible ? 0
                : ((root.recentList.length === 0 || root.sectionCollapsed("recent"))
                   && (root.tagsList.length === 0 || root.sectionCollapsed("tags"))
                   && (root.backlinksList.length === 0 || root.sectionCollapsed("backlinks"))
                   && (root.outgoingList.length === 0 || root.sectionCollapsed("outgoing"))
                   && (root.historyList.length === 0 || root.sectionCollapsed("history"))
                   && (root.outlineList.length === 0 || root.sectionCollapsed("outline")))
                    ? 0 : root.scaled(250)
            visible: filterInput.text.trim().length === 0
                     && (root.recentList.length > 0 || root.tagsList.length > 0
                         || root.backlinksList.length > 0 || root.outgoingList.length > 0
                         || root.historyList.length > 0 || root.outlineList.length > 0)
            contentWidth: width
            contentHeight: contextColumn.implicitHeight + 12
            clip: true
            boundsBehavior: Flickable.StopAtBounds

            ColumnLayout {
                id: contextColumn
                width: parent.width
                spacing: 2

                Rectangle {
                    visible: root.recentList.length > 0
                    Layout.fillWidth: true
                    Layout.topMargin: 6
                    Layout.bottomMargin: 2
                    implicitHeight: root.scaled(24)
                    color: recentHeaderMouse.containsMouse
                        ? (root.darkMode ? "#1f1f1f" : "#eaeaea") : "transparent"

                    MouseArea {
                        id: recentHeaderMouse
                        anchors.fill: parent
                        hoverEnabled: true
                        cursorShape: Qt.PointingHandCursor
                        onClicked: root.toggleSection("recent")
                    }

                    RowLayout {
                        anchors.fill: parent
                        anchors.leftMargin: 12
                        anchors.rightMargin: 12
                        spacing: 6

                        Label {
                            text: root.sectionCollapsed("recent") ? "▸" : "▾"
                            color: root.mutedColor
                            font.family: "IBM Plex Mono"
                            font.pixelSize: root.scaled(10)
                        }

                        Label {
                            Layout.fillWidth: true
                            text: qsTr("RECENT") + " (" + root.recentList.length + ")"
                            elide: Text.ElideRight
                            color: root.mutedColor
                            font.family: "IBM Plex Mono"
                            font.pixelSize: root.scaled(10)
                            font.bold: true
                        }
                    }
                }
                Repeater {
                    model: root.sectionCollapsed("recent") ? [] : root.recentList
                    delegate: contextPageRow
                }

                Rectangle {
                    visible: root.tagsList.length > 0
                    Layout.fillWidth: true
                    Layout.topMargin: 6
                    Layout.bottomMargin: 2
                    implicitHeight: root.scaled(24)
                    color: tagsHeaderMouse.containsMouse
                        ? (root.darkMode ? "#1f1f1f" : "#eaeaea") : "transparent"

                    MouseArea {
                        id: tagsHeaderMouse
                        anchors.fill: parent
                        hoverEnabled: true
                        cursorShape: Qt.PointingHandCursor
                        onClicked: root.toggleSection("tags")
                    }

                    RowLayout {
                        anchors.fill: parent
                        anchors.leftMargin: 12
                        anchors.rightMargin: 12
                        spacing: 6

                        Label {
                            text: root.sectionCollapsed("tags") ? "▸" : "▾"
                            color: root.mutedColor
                            font.family: "IBM Plex Mono"
                            font.pixelSize: root.scaled(10)
                        }

                        Label {
                            Layout.fillWidth: true
                            text: qsTr("TAGS") + " (" + root.tagsList.length + ")"
                            elide: Text.ElideRight
                            color: root.mutedColor
                            font.family: "IBM Plex Mono"
                            font.pixelSize: root.scaled(10)
                            font.bold: true
                        }
                    }
                }
                Flow {
                    visible: root.tagsList.length > 0 && !root.sectionCollapsed("tags")
                    Layout.fillWidth: true
                    Layout.leftMargin: 12
                    Layout.rightMargin: 12
                    Layout.bottomMargin: 4
                    spacing: 6

                    Repeater {
                        model: root.tagsList

                        Rectangle {
                            required property var modelData
                            implicitWidth: tagLabel.implicitWidth + 14
                            implicitHeight: root.scaled(22)
                            radius: root.scaled(11)
                            color: "transparent"
                            border.color: root.accentColor
                            border.width: 1

                            Label {
                                id: tagLabel
                                anchors.centerIn: parent
                                text: "#" + parent.modelData.name + " · " + parent.modelData.count
                                color: root.accentColor
                                font.family: "IBM Plex Mono"
                                font.pixelSize: root.scaled(10)
                            }

                            MouseArea {
                                anchors.fill: parent
                                hoverEnabled: true
                                cursorShape: Qt.PointingHandCursor
                                onClicked: root.applyTagFilter(parent.modelData.name)
                            }
                        }
                    }
                }

                Rectangle {
                    visible: root.backlinksList.length > 0
                    Layout.fillWidth: true
                    Layout.topMargin: 6
                    Layout.bottomMargin: 2
                    implicitHeight: root.scaled(24)
                    color: backlinksHeaderMouse.containsMouse
                        ? (root.darkMode ? "#1f1f1f" : "#eaeaea") : "transparent"

                    MouseArea {
                        id: backlinksHeaderMouse
                        anchors.fill: parent
                        hoverEnabled: true
                        cursorShape: Qt.PointingHandCursor
                        onClicked: root.toggleSection("backlinks")
                    }

                    RowLayout {
                        anchors.fill: parent
                        anchors.leftMargin: 12
                        anchors.rightMargin: 12
                        spacing: 6

                        Label {
                            text: root.sectionCollapsed("backlinks") ? "▸" : "▾"
                            color: root.mutedColor
                            font.family: "IBM Plex Mono"
                            font.pixelSize: root.scaled(10)
                        }

                        Label {
                            Layout.fillWidth: true
                            text: qsTr("BACKLINKS") + " (" + root.backlinksList.length + ")"
                            elide: Text.ElideRight
                            color: root.mutedColor
                            font.family: "IBM Plex Mono"
                            font.pixelSize: root.scaled(10)
                            font.bold: true
                        }
                    }
                }
                Repeater {
                    model: root.sectionCollapsed("backlinks") ? [] : root.backlinksList
                    delegate: contextPageRow
                }

                Rectangle {
                    visible: root.outgoingList.length > 0
                    Layout.fillWidth: true
                    Layout.topMargin: 6
                    Layout.bottomMargin: 2
                    implicitHeight: root.scaled(24)
                    color: outgoingHeaderMouse.containsMouse
                        ? (root.darkMode ? "#1f1f1f" : "#eaeaea") : "transparent"

                    MouseArea {
                        id: outgoingHeaderMouse
                        anchors.fill: parent
                        hoverEnabled: true
                        cursorShape: Qt.PointingHandCursor
                        onClicked: root.toggleSection("outgoing")
                    }

                    RowLayout {
                        anchors.fill: parent
                        anchors.leftMargin: 12
                        anchors.rightMargin: 12
                        spacing: 6

                        Label {
                            text: root.sectionCollapsed("outgoing") ? "▸" : "▾"
                            color: root.mutedColor
                            font.family: "IBM Plex Mono"
                            font.pixelSize: root.scaled(10)
                        }

                        Label {
                            Layout.fillWidth: true
                            text: qsTr("OUTGOING LINKS") + " (" + root.outgoingList.length + ")"
                            elide: Text.ElideRight
                            color: root.mutedColor
                            font.family: "IBM Plex Mono"
                            font.pixelSize: root.scaled(10)
                            font.bold: true
                        }
                    }
                }
                Repeater {
                    model: root.sectionCollapsed("outgoing") ? [] : root.outgoingList
                    delegate: contextPageRow
                }

                Rectangle {
                    visible: root.historyList.length > 0
                    Layout.fillWidth: true
                    Layout.topMargin: 6
                    Layout.bottomMargin: 2
                    implicitHeight: root.scaled(24)
                    color: historyHeaderMouse.containsMouse
                        ? (root.darkMode ? "#1f1f1f" : "#eaeaea") : "transparent"

                    MouseArea {
                        id: historyHeaderMouse
                        anchors.fill: parent
                        hoverEnabled: true
                        cursorShape: Qt.PointingHandCursor
                        onClicked: root.toggleSection("history")
                    }

                    RowLayout {
                        anchors.fill: parent
                        anchors.leftMargin: 12
                        anchors.rightMargin: 12
                        spacing: 6

                        Label {
                            text: root.sectionCollapsed("history") ? "▸" : "▾"
                            color: root.mutedColor
                            font.family: "IBM Plex Mono"
                            font.pixelSize: root.scaled(10)
                        }

                        Label {
                            Layout.fillWidth: true
                            text: qsTr("HISTORY") + " (" + root.historyList.length + ")"
                            elide: Text.ElideRight
                            color: root.mutedColor
                            font.family: "IBM Plex Mono"
                            font.pixelSize: root.scaled(10)
                            font.bold: true
                        }
                    }
                }
                Repeater {
                    id: historyRepeater
                    objectName: "historyRepeater"
                    model: root.sectionCollapsed("history") ? [] : root.historyList

                    Rectangle {
                        id: historyDelegate
                        objectName: "historyRow"
                        required property var modelData
                        Layout.fillWidth: true
                        implicitHeight: root.scaled(24)
                        color: historyMouse.containsMouse
                            ? (root.darkMode ? "#1e1e1e" : "#ececec") : "transparent"

                        RowLayout {
                            anchors.fill: parent
                            anchors.leftMargin: 24
                            anchors.rightMargin: 10
                            spacing: 8

                            Label {
                                objectName: "historyRowDate"
                                Layout.fillWidth: true
                                text: Qt.formatDateTime(new Date(historyDelegate.modelData.updatedAtMs), "yyyy-MM-dd HH:mm")
                                color: root.textColor
                                font.family: "IBM Plex Mono"
                                font.pixelSize: root.scaled(11)
                                elide: Text.ElideRight
                            }

                            Label {
                                objectName: "historyRowSize"
                                text: root.formatVersionSize(historyDelegate.modelData.sizeBytes)
                                color: root.mutedColor
                                font.family: "IBM Plex Mono"
                                font.pixelSize: root.scaled(10)
                            }

                            Label {
                                text: qsTr("Restore")
                                color: root.accentColor
                                font.family: "IBM Plex Mono"
                                font.pixelSize: root.scaled(10)
                                font.bold: true

                                MouseArea {
                                    id: restoreMouse
                                    anchors.fill: parent
                                    hoverEnabled: true
                                    cursorShape: Qt.PointingHandCursor
                                    onClicked: root.restoreVersionRequested(historyDelegate.modelData.id)
                                }

                                ToolTip {
                                    visible: restoreMouse.containsMouse
                                    delay: 400
                                    text: root.vault.pageVersionPreview(root.relPathForUrl(root.activeFileUrl),
                                                                          historyDelegate.modelData.id)
                                }
                            }
                        }

                        MouseArea {
                            id: historyMouse
                            anchors.fill: parent
                            hoverEnabled: true
                            acceptedButtons: Qt.NoButton
                            cursorShape: Qt.ArrowCursor
                        }
                    }
                }

                Rectangle {
                    visible: root.outlineList.length > 0
                    Layout.fillWidth: true
                    Layout.topMargin: 6
                    Layout.bottomMargin: 2
                    implicitHeight: root.scaled(24)
                    color: outlineHeaderMouse.containsMouse
                        ? (root.darkMode ? "#1f1f1f" : "#eaeaea") : "transparent"

                    MouseArea {
                        id: outlineHeaderMouse
                        anchors.fill: parent
                        hoverEnabled: true
                        cursorShape: Qt.PointingHandCursor
                        onClicked: root.toggleSection("outline")
                    }

                    RowLayout {
                        anchors.fill: parent
                        anchors.leftMargin: 12
                        anchors.rightMargin: 12
                        spacing: 6

                        Label {
                            text: root.sectionCollapsed("outline") ? "▸" : "▾"
                            color: root.mutedColor
                            font.family: "IBM Plex Mono"
                            font.pixelSize: root.scaled(10)
                        }

                        Label {
                            Layout.fillWidth: true
                            text: qsTr("OUTLINE") + " (" + root.outlineList.length + ")"
                            elide: Text.ElideRight
                            color: root.mutedColor
                            font.family: "IBM Plex Mono"
                            font.pixelSize: root.scaled(10)
                            font.bold: true
                        }
                    }
                }
                Repeater {
                    model: root.sectionCollapsed("outline") ? [] : root.outlineList

                    Rectangle {
                        id: outlineDelegate
                        required property var modelData
                        Layout.fillWidth: true
                        implicitHeight: root.scaled(24)
                        color: outlineMouse.containsMouse
                            ? (root.darkMode ? "#1e1e1e" : "#ececec") : "transparent"

                        Label {
                            anchors.left: parent.left
                            anchors.right: parent.right
                            anchors.verticalCenter: parent.verticalCenter
                            anchors.leftMargin: 24 + (outlineDelegate.modelData.level - 1) * 12
                            anchors.rightMargin: 10
                            text: outlineDelegate.modelData.title
                            elide: Text.ElideRight
                            color: root.textColor
                            font.family: "IBM Plex Mono"
                            font.pixelSize: root.scaled(11)
                        }

                        MouseArea {
                            id: outlineMouse
                            anchors.fill: parent
                            hoverEnabled: true
                            cursorShape: Qt.PointingHandCursor
                            onClicked: root.headingJumpRequested(outlineDelegate.modelData.position)
                        }
                    }
                }
            }
        }

        // Bottom phone sync button
        Rectangle {
            Layout.fillWidth: true
            height: 1
            color: root.darkMode ? "#262626" : "#dfdfdf"
        }

        Rectangle {
            Layout.fillWidth: true
            implicitHeight: root.scaled(36)
            color: syncBarMouse.containsMouse
                ? (root.darkMode ? "#1f1f1f" : "#eaeaea")
                : "transparent"

            RowLayout {
                anchors.fill: parent
                anchors.leftMargin: 12
                anchors.rightMargin: 12
                spacing: 8

                Rectangle {
                    width: 7
                    height: 7
                    radius: 4
                    color: (root.vault && root.vault.syncOnline) ? "#4caf50" : root.mutedColor
                }

                Label {
                    Layout.fillWidth: true
                    text: qsTr("Phone Sync & QR")
                    color: root.textColor
                    font.family: "IBM Plex Mono"
                    font.pixelSize: root.scaled(11)
                }
            }

            MouseArea {
                id: syncBarMouse
                anchors.fill: parent
                hoverEnabled: true
                cursorShape: Qt.PointingHandCursor
                onClicked: root.syncRequested()
            }
        }
    }
}
