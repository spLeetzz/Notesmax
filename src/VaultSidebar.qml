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

    signal openPageRequested(url pageUrl)
    signal syncRequested()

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
            Layout.fillWidth: true
            Layout.fillHeight: true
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
                                visible: root.matchesFilter(modelData.title)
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
