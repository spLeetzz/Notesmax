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

    signal openPageRequested(url pageUrl)
    signal syncRequested()
    signal headingJumpRequested(int position)
    signal restoreVersionRequested(string versionId)

    onActiveFileUrlChanged: refreshContextSections()
    onActiveDocumentTextChanged: {
        refreshOutline();
        contextRefreshTimer.restart();
    }

    Timer {
        id: contextRefreshTimer
        interval: 800
        onTriggered: root.refreshContextSections()
    }

    function scaled(px) {
        return Math.max(1, Math.round(px * textScale));
    }

    function toggleCollapsed(colName) {
        var next = Object.assign({}, collapsedMap);
        next[colName] = !next[colName];
        collapsedMap = next;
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

    // Resolve a [[wikilink]] target (title or filename, .md optional) to a
    // vault page URL, or "" when no such page exists in any collection.
    function pageUrlForTitle(title) {
        if (!vault || !vault.collections)
            return "";
        var clean = title.trim().toLocaleLowerCase();
        if (clean.endsWith(".md"))
            clean = clean.slice(0, -3);
        if (clean.length === 0)
            return "";
        for (var i = 0; i < vault.collections.length; ++i) {
            var pages = vault.collections[i].pages || [];
            for (var j = 0; j < pages.length; ++j) {
                var t = (pages[j].title || "").toLocaleLowerCase();
                var f = (pages[j].fileUrl || "").toString().split("/").pop().toLocaleLowerCase();
                if (f.endsWith(".md"))
                    f = f.slice(0, -3);
                if (t === clean || f === clean)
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
        root.recentList = root.vault.recentPages(12);
        root.tagsList = root.vault.tags;
        if (root.activeFileUrl && root.activeFileUrl.length > 0) {
            root.backlinksList = root.vault.backlinksFor(root.activeFileUrl);
            root.outgoingList = root.vault.outgoingLinksFor(root.activeFileUrl);
        } else {
            root.backlinksList = [];
            root.outgoingList = [];
        }
        var rel = root.relPathForUrl(root.activeFileUrl);
        root.historyList = rel ? root.vault.pageHistory(rel) : [];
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
            root.refreshContextSections();
            root.refreshSearchResults();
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
                onTextChanged: root.refreshSearchResults()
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
                                    text: pageRow.modelData.title
                                    elide: Text.ElideRight
                                    color: pageRow.isActive ? root.strongTextColor : root.textColor
                                    font.family: "IBM Plex Mono"
                                    font.pixelSize: root.scaled(11)
                                    font.bold: pageRow.isActive
                                }

                                MouseArea {
                                    id: pageMouse
                                    anchors.fill: parent
                                    hoverEnabled: true
                                    cursorShape: Qt.PointingHandCursor
                                    onClicked: root.openPageRequested(pageRow.modelData.fileUrl)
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
            implicitHeight: visible ? root.scaled(250) : 0
            visible: root.recentList.length > 0 || root.tagsList.length > 0
                     || root.backlinksList.length > 0 || root.outgoingList.length > 0
                     || root.historyList.length > 0 || root.outlineList.length > 0
            contentWidth: width
            contentHeight: contextColumn.implicitHeight + 12
            clip: true
            boundsBehavior: Flickable.StopAtBounds

            ColumnLayout {
                id: contextColumn
                width: parent.width
                spacing: 2

                Label {
                    visible: root.recentList.length > 0
                    Layout.leftMargin: 12
                    Layout.topMargin: 10
                    Layout.bottomMargin: 2
                    text: qsTr("RECENT")
                    color: root.mutedColor
                    font.family: "IBM Plex Mono"
                    font.pixelSize: root.scaled(10)
                    font.bold: true
                }
                Repeater {
                    model: root.recentList
                    delegate: contextPageRow
                }

                Label {
                    visible: root.tagsList.length > 0
                    Layout.leftMargin: 12
                    Layout.topMargin: 10
                    Layout.bottomMargin: 2
                    text: qsTr("TAGS")
                    color: root.mutedColor
                    font.family: "IBM Plex Mono"
                    font.pixelSize: root.scaled(10)
                    font.bold: true
                }
                Flow {
                    visible: root.tagsList.length > 0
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

                Label {
                    visible: root.backlinksList.length > 0
                    Layout.leftMargin: 12
                    Layout.topMargin: 10
                    Layout.bottomMargin: 2
                    text: qsTr("BACKLINKS")
                    color: root.mutedColor
                    font.family: "IBM Plex Mono"
                    font.pixelSize: root.scaled(10)
                    font.bold: true
                }
                Repeater {
                    model: root.backlinksList
                    delegate: contextPageRow
                }

                Label {
                    visible: root.outgoingList.length > 0
                    Layout.leftMargin: 12
                    Layout.topMargin: 10
                    Layout.bottomMargin: 2
                    text: qsTr("OUTGOING LINKS")
                    color: root.mutedColor
                    font.family: "IBM Plex Mono"
                    font.pixelSize: root.scaled(10)
                    font.bold: true
                }
                Repeater {
                    model: root.outgoingList
                    delegate: contextPageRow
                }

                Label {
                    visible: root.historyList.length > 0
                    Layout.leftMargin: 12
                    Layout.topMargin: 10
                    Layout.bottomMargin: 2
                    text: qsTr("HISTORY")
                    color: root.mutedColor
                    font.family: "IBM Plex Mono"
                    font.pixelSize: root.scaled(10)
                    font.bold: true
                }
                Repeater {
                    model: root.historyList

                    Rectangle {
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
                                    anchors.fill: parent
                                    cursorShape: Qt.PointingHandCursor
                                    onClicked: root.restoreVersionRequested(parent.modelData.id)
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

                Label {
                    visible: root.outlineList.length > 0
                    Layout.leftMargin: 12
                    Layout.topMargin: 10
                    Layout.bottomMargin: 2
                    text: qsTr("OUTLINE")
                    color: root.mutedColor
                    font.family: "IBM Plex Mono"
                    font.pixelSize: root.scaled(10)
                    font.bold: true
                }
                Repeater {
                    model: root.outlineList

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
