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
    property var collapsedMap: ({})

    property string activeDocumentText: ""
    property var searchResultPaths: null
    property var recentList: []
    property var tagsList: []
    property var backlinksList: []
    property var outgoingList: []
    property var outlineList: []
    property var searchResultsList: []
    property var historyList: []
    property var collapsedSections: ({})
    property var touchedSections: ({})

    signal openPageRequested(url pageUrl)
    signal syncRequested()
    signal headingJumpRequested(int position)
    signal restoreVersionRequested(string versionId)

    onActiveFileUrlChanged: refreshContextSections()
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
        interval: 120
        onTriggered: root.refreshSearchResults()
    }

    function scaled(px) {
        return Math.max(1, Math.round(px * textScale));
    }

    function toggleCollapsed(colName) {
        var next = Object.assign({}, collapsedMap);
        next[colName] = !next[colName];
        collapsedMap = next;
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

    function matchesFilter(title) {
        var q = filterInput.text.trim().toLocaleLowerCase();
        if (q.length === 0)
            return true;
        return title.toLocaleLowerCase().indexOf(q) !== -1;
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
            return;
        }
        var set = {};
        var res = root.vault.searchPages(q);
        for (var i = 0; i < res.length; ++i)
            set[res[i].path] = true;
        root.searchResultPaths = set;
        root.searchResultsList = res;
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
        root.historyList = (rel ? root.vault.pageHistory(rel) : []).slice(0, 6);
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
        var lines = root.activeDocumentText.split("\n");
        for (var i = 0; i < lines.length; ++i) {
            var m = lines[i].match(/^(#{1,6})\s+(.*)$/);
            if (m)
                out.push({title: m[2].trim(), level: m[1].length, position: offset});
            offset += lines[i].length + 1;
        }
        root.outlineList = out.slice(0, 60);
    }

    Connections {
        target: root.vault
        function onVaultChanged() {
            // Debounced through the same timers as typing: a vault change
            // (e.g. our own autosave) must not synchronously re-run the
            // context queries on the UI thread.
            contextRefreshTimer.restart();
            searchDebounceTimer.restart();
        }
    }

    Component.onCompleted: refreshContextSections()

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
                anchors.fill: parent
                anchors.leftMargin: 8
                anchors.rightMargin: 8
                verticalAlignment: TextInput.AlignVCenter
                color: root.textColor
                font.family: "IBM Plex Mono"
                font.pixelSize: root.scaled(11)
                clip: true
                onTextChanged: searchDebounceTimer.restart()
                Keys.onReturnPressed: {
                    var u = root.firstFilteredPageUrl();
                    if (u)
                        root.openPageRequested(u);
                }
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

        // Collections + pages list
        Flickable {
            visible: filterInput.text.trim().length === 0
            Layout.fillWidth: true
            Layout.fillHeight: true
            Layout.minimumHeight: root.scaled(120)
            contentWidth: width
            contentHeight: treeColumn.implicitHeight + 16
            clip: true
            boundsBehavior: Flickable.StopAtBounds

            ColumnLayout {
                id: treeColumn
                width: parent.width
                spacing: 4

                Repeater {
                    model: root.vault ? root.vault.collections : []

                    ColumnLayout {
                        id: colBlock
                        required property var modelData
                        readonly property bool collapsed: !!root.collapsedMap[modelData.name]
                        Layout.fillWidth: true
                        spacing: 2

                        // Collection header row
                        Rectangle {
                            Layout.fillWidth: true
                            implicitHeight: root.scaled(28)
                            color: colHover.containsMouse
                                ? (root.darkMode ? "#1f1f1f" : "#eaeaea")
                                : "transparent"

                            MouseArea {
                                id: colHover
                                anchors.fill: parent
                                hoverEnabled: true
                                cursorShape: Qt.PointingHandCursor
                                onClicked: root.toggleCollapsed(colBlock.modelData.name)
                            }

                            RowLayout {
                                anchors.fill: parent
                                anchors.leftMargin: 12
                                anchors.rightMargin: 8
                                spacing: 6

                                Label {
                                    text: colBlock.collapsed ? "▸" : "▾"
                                    color: root.mutedColor
                                    font.family: "IBM Plex Mono"
                                    font.pixelSize: root.scaled(10)
                                }

                                Label {
                                    Layout.fillWidth: true
                                    text: colBlock.modelData.name
                                    elide: Text.ElideRight
                                    color: root.strongTextColor
                                    font.family: "IBM Plex Mono"
                                    font.pixelSize: root.scaled(12)
                                    font.bold: true
                                }

                                Label {
                                    text: String(colBlock.modelData.pages.length)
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
                                            if (colBlock.collapsed)
                                                root.toggleCollapsed(colBlock.modelData.name);
                                            root.creatingPageIn = colBlock.modelData.name;
                                            newPageInput.text = "";
                                            newPageInput.forceActiveFocus();
                                        }
                                    }
                                }
                            }
                        }

                        // Inline new page box for this collection
                        Rectangle {
                            Layout.fillWidth: true
                            Layout.leftMargin: 22
                            Layout.rightMargin: 10
                            implicitHeight: root.scaled(26)
                            visible: root.creatingPageIn === colBlock.modelData.name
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
                                Keys.onEscapePressed: root.creatingPageIn = ""
                                Keys.onReturnPressed: {
                                    if (root.vault && text.trim().length > 0) {
                                        var url = root.vault.createPage(
                                            colBlock.modelData.name, text.trim());
                                        if (url.toString().length > 0)
                                            root.openPageRequested(url);
                                    }
                                    root.creatingPageIn = "";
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

                        // Pages in this collection
                        Repeater {
                            model: colBlock.collapsed ? [] : colBlock.modelData.pages

                            Rectangle {
                                id: pageRow
                                required property var modelData
                                readonly property bool isActive: root.activeFileUrl === modelData.fileUrl
                                visible: root.pageMatches(modelData)
                                Layout.fillWidth: true
                                implicitHeight: visible ? root.scaled(26) : 0
                                color: isActive
                                    ? Qt.rgba(root.accentColor.r, root.accentColor.g, root.accentColor.b, 0.2)
                                    : (pageMouse.containsMouse
                                        ? (root.darkMode ? "#1e1e1e" : "#ececec")
                                        : "transparent")

                                Label {
                                    anchors.left: parent.left
                                    anchors.right: parent.right
                                    anchors.verticalCenter: parent.verticalCenter
                                    anchors.leftMargin: 24
                                    anchors.rightMargin: 10
                                    visible: root.renamingPath !== pageRow.modelData.path
                                    text: pageRow.modelData.title
                                    elide: Text.ElideRight
                                    color: pageRow.isActive ? root.strongTextColor : root.textColor
                                    font.family: "IBM Plex Mono"
                                    font.pixelSize: root.scaled(11)
                                    font.bold: pageRow.isActive
                                }

                                TextInput {
                                    anchors.left: parent.left
                                    anchors.right: parent.right
                                    anchors.verticalCenter: parent.verticalCenter
                                    anchors.leftMargin: 24
                                    anchors.rightMargin: 10
                                    visible: root.renamingPath === pageRow.modelData.path
                                    text: pageRow.modelData.title
                                    color: root.strongTextColor
                                    font.family: "IBM Plex Mono"
                                    font.pixelSize: root.scaled(11)
                                    clip: true
                                    onVisibleChanged: if (visible) forceActiveFocus()
                                    onAccepted: {
                                        root.vault.renamePage(pageRow.modelData.path, text.trim());
                                        root.renamingPath = "";
                                    }
                                    Keys.onEscapePressed: root.renamingPath = ""
                                }

                                MouseArea {
                                    id: pageMouse
                                    anchors.fill: parent
                                    hoverEnabled: true
                                    cursorShape: Qt.PointingHandCursor
                                    onClicked: root.openPageRequested(pageRow.modelData.fileUrl)
                                    onDoubleClicked: root.renamingPath = pageRow.modelData.path
                                }
                            }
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
                        required property var modelData
                        Layout.fillWidth: true
                        implicitHeight: searchRow.implicitHeight + 10
                        color: searchMouse.containsMouse
                            ? (root.darkMode ? "#1e1e1e" : "#ececec") : "transparent"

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
                                    text: parent.parent.modelData.title
                                    elide: Text.ElideRight
                                    color: root.strongTextColor
                                    font.family: "IBM Plex Mono"
                                    font.pixelSize: root.scaled(11)
                                    font.bold: true
                                }

                                Label {
                                    text: parent.parent.modelData.matchedIn
                                    color: root.accentColor
                                    font.family: "IBM Plex Mono"
                                    font.pixelSize: root.scaled(9)
                                }
                            }

                            Label {
                                Layout.fillWidth: true
                                visible: (parent.parent.modelData.snippet || "").length > 0
                                text: (parent.parent.modelData.snippet || "").replace(/\n/g, " ")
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
                            onClicked: root.openPageRequested(parent.modelData.fileUrl)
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
                    model: root.sectionCollapsed("history") ? [] : root.historyList

                    Rectangle {
                        id: historyDelegate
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
                                Layout.fillWidth: true
                                text: Qt.formatDateTime(new Date(parent.modelData.updatedAtMs), "yyyy-MM-dd HH:mm")
                                color: root.textColor
                                font.family: "IBM Plex Mono"
                                font.pixelSize: root.scaled(11)
                                elide: Text.ElideRight
                            }

                            Label {
                                text: Math.round(parent.modelData.sizeBytes / 1024) + " KB"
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
                            cursorShape: Qt.PointingHandCursor
                            onClicked: root.restoreVersionRequested(modelData.id)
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
                        required property var modelData
                        Layout.fillWidth: true
                        implicitHeight: root.scaled(24)
                        color: outlineMouse.containsMouse
                            ? (root.darkMode ? "#1e1e1e" : "#ececec") : "transparent"

                        Label {
                            anchors.left: parent.left
                            anchors.right: parent.right
                            anchors.verticalCenter: parent.verticalCenter
                            anchors.leftMargin: 24 + (parent.modelData.level - 1) * 12
                            anchors.rightMargin: 10
                            text: parent.modelData.title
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
                            onClicked: root.headingJumpRequested(parent.modelData.position)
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
