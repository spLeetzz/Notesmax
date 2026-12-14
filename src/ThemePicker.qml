import QtQuick
import QtQuick.Controls
import QtQuick.Controls.Material
import QtQuick.Dialogs

Popup {
    id: picker

    property var themes: []
    property string currentThemeId: "swirl-buck"
    property bool wallpaperEnabled: true
    property real textScale: 1
    property color panelColor: "#1f1b22"
    property color textColor: "#e6e2e4"
    property color mutedColor: "#909191"
    property color highlightColor: "#5d85ba"
    property real maximumHeight: 480

    signal themeChosen(string themeId)
    signal wallpaperToggled(bool enabled)

    property string modeFilter: "all"

    readonly property var filteredThemes: {
        return themes.filter(function(item) {
            if (modeFilter === "dark")
                return item.category === "dark";
            if (modeFilter === "light")
                return item.category === "light";
            return true;
        });
    }

    function scaledSize(pixels) {
        return Math.max(1, Math.round(pixels * textScale));
    }

    readonly property real headerHeight: scaledSize(70) + 18
    height: Math.min(maximumHeight, topPadding + bottomPadding + headerHeight
                     + Math.max(scaledSize(44), themeList.contentHeight))

    modal: false
    focus: true
    padding: 10
    closePolicy: Popup.CloseOnEscape | Popup.CloseOnPressOutsideParent
    Material.elevation: 8

    background: Rectangle {
        radius: 9
        color: picker.panelColor
        border.color: Qt.rgba(picker.mutedColor.r, picker.mutedColor.g, picker.mutedColor.b, 0.25)
        border.width: 1
    }

    contentItem: Column {
        spacing: 8

        Row {
            width: parent.width
            spacing: 6

            Label {
                text: qsTr("Themes")
                color: picker.textColor
                font.family: "IBM Plex Mono"
                font.pixelSize: picker.scaledSize(13)
                font.bold: true
                anchors.verticalCenter: parent.verticalCenter
                width: parent.width - backdropChip.width - importChip.width - 12
            }

            Rectangle {
                id: importChip
                objectName: "importThemeButton"
                width: importLabel.implicitWidth + 14
                height: picker.scaledSize(24)
                radius: 4
                color: importMouse.containsMouse
                    ? Qt.rgba(picker.highlightColor.r, picker.highlightColor.g, picker.highlightColor.b, 0.22)
                    : "transparent"
                border.color: importMouse.containsMouse
                    ? picker.highlightColor
                    : Qt.rgba(picker.mutedColor.r, picker.mutedColor.g, picker.mutedColor.b, 0.45)
                border.width: 1

                Label {
                    id: importLabel
                    anchors.centerIn: parent
                    text: qsTr("Import theme…")
                    color: importMouse.containsMouse ? picker.highlightColor : picker.mutedColor
                    font.family: "IBM Plex Mono"
                    font.pixelSize: picker.scaledSize(10)
                }

                MouseArea {
                    id: importMouse
                    anchors.fill: parent
                    hoverEnabled: true
                    cursorShape: Qt.PointingHandCursor
                    onClicked: importDialog.open()
                }
            }

            Rectangle {
                id: backdropChip
                objectName: "themeBackdropToggle"
                width: backdropLabel.implicitWidth + 14
                height: picker.scaledSize(24)
                radius: 4
                color: picker.wallpaperEnabled
                    ? Qt.rgba(picker.highlightColor.r, picker.highlightColor.g, picker.highlightColor.b, 0.24)
                    : "transparent"
                border.color: picker.wallpaperEnabled
                    ? picker.highlightColor
                    : Qt.rgba(picker.mutedColor.r, picker.mutedColor.g, picker.mutedColor.b, 0.45)
                border.width: 1

                Label {
                    id: backdropLabel
                    anchors.centerIn: parent
                    text: picker.wallpaperEnabled ? qsTr("Deer: On") : qsTr("Deer: Off")
                    color: picker.wallpaperEnabled ? picker.highlightColor : picker.mutedColor
                    font.family: "IBM Plex Mono"
                    font.pixelSize: picker.scaledSize(10)
                    font.bold: picker.wallpaperEnabled
                }

                MouseArea {
                    anchors.fill: parent
                    cursorShape: Qt.PointingHandCursor
                    onClicked: picker.wallpaperToggled(!picker.wallpaperEnabled)
                }
            }
        }

        Row {
            width: parent.width
            spacing: 6

            Repeater {
                model: [
                    { key: "all", label: qsTr("All") },
                    { key: "dark", label: qsTr("Dark") },
                    { key: "light", label: qsTr("Light") }
                ]

                delegate: Rectangle {
                    required property var modelData
                    width: filterText.implicitWidth + 16
                    height: picker.scaledSize(22)
                    radius: 4
                    color: picker.modeFilter === modelData.key
                        ? Qt.rgba(picker.highlightColor.r, picker.highlightColor.g, picker.highlightColor.b, 0.22)
                        : "transparent"
                    border.color: picker.modeFilter === modelData.key
                        ? picker.highlightColor
                        : Qt.rgba(picker.mutedColor.r, picker.mutedColor.g, picker.mutedColor.b, 0.35)
                    border.width: 1

                    Label {
                        id: filterText
                        anchors.centerIn: parent
                        text: modelData.label
                        color: picker.modeFilter === modelData.key ? picker.highlightColor : picker.mutedColor
                        font.family: "IBM Plex Mono"
                        font.pixelSize: picker.scaledSize(10)
                    }

                    MouseArea {
                        anchors.fill: parent
                        cursorShape: Qt.PointingHandCursor
                        onClicked: picker.modeFilter = modelData.key
                    }
                }
            }
        }

        Rectangle {
            width: parent.width
            height: 1
            color: picker.mutedColor
            opacity: 0.25
        }

        ListView {
            id: themeList
            objectName: "themeList"
            width: parent.width
            height: picker.availableHeight - picker.headerHeight
            clip: true
            model: picker.filteredThemes
            boundsBehavior: Flickable.StopAtBounds
            ScrollBar.vertical: ScrollBar { policy: ScrollBar.AsNeeded }

            delegate: ItemDelegate {
                id: row
                required property var modelData
                required property int index

                readonly property bool selected: modelData.id === picker.currentThemeId
                width: themeList.width
                height: picker.scaledSize(58)
                leftPadding: 8
                rightPadding: 8
                onClicked: picker.themeChosen(modelData.id)

                background: Rectangle {
                    radius: 5
                    color: picker.highlightColor
                    opacity: row.selected ? 0.22 : (row.hovered ? 0.12 : 0)
                }

                contentItem: Column {
                    width: row.width - row.leftPadding - row.rightPadding
                    anchors.verticalCenter: parent.verticalCenter
                    spacing: picker.scaledSize(4)

                    Row {
                        width: parent.width
                        spacing: 10

                        Rectangle {
                            width: picker.scaledSize(24)
                            height: picker.scaledSize(18)
                            radius: 4
                            color: row.modelData.background || picker.panelColor
                            border.color: Qt.rgba(picker.mutedColor.r, picker.mutedColor.g, picker.mutedColor.b, 0.45)
                            border.width: 1
                            anchors.verticalCenter: parent.verticalCenter

                            Rectangle {
                                width: Math.max(4, Math.round(parent.width * 0.38))
                                height: parent.height - 4
                                radius: 2
                                anchors.right: parent.right
                                anchors.rightMargin: 2
                                anchors.verticalCenter: parent.verticalCenter
                                color: row.modelData.accent || picker.highlightColor
                            }
                        }

                        Label {
                            text: row.modelData.name
                            color: picker.textColor
                            font.family: "IBM Plex Mono"
                            font.pixelSize: picker.scaledSize(12)
                            font.bold: row.selected
                            elide: Text.ElideRight
                            width: row.width - picker.scaledSize(24) - badgeLabel.implicitWidth - 42
                            anchors.verticalCenter: parent.verticalCenter
                        }

                        Label {
                            id: badgeLabel
                            text: (row.selected ? "✓ " : "") + (row.modelData.category === "light"
                                  ? qsTr("Light")
                                  : (row.modelData.category === "auto" ? qsTr("Auto") : qsTr("Dark")))
                                  + (row.modelData.user ? " · " + qsTr("User") : "")
                            color: row.selected ? picker.highlightColor : picker.mutedColor
                            font.family: "IBM Plex Mono"
                            font.pixelSize: picker.scaledSize(10)
                            anchors.verticalCenter: parent.verticalCenter
                        }
                    }

                    // One line rendered in the theme's own colours, so a
                    // picker row shows how headings, tags and links will look.
                    Item {
                        width: parent.width
                        height: picker.scaledSize(22)

                        Rectangle {
                            anchors.left: parent.left
                            anchors.leftMargin: picker.scaledSize(24) + 10
                            anchors.right: parent.right
                            anchors.top: parent.top
                            anchors.bottom: parent.bottom
                            radius: 4
                            color: row.modelData.background || picker.panelColor
                            border.color: Qt.rgba(picker.mutedColor.r, picker.mutedColor.g, picker.mutedColor.b, 0.45)
                            border.width: 1

                            Row {
                                x: picker.scaledSize(6)
                                anchors.verticalCenter: parent.verticalCenter
                                spacing: picker.scaledSize(8)

                                Label {
                                    text: qsTr("Heading")
                                    color: row.modelData.foreground || picker.textColor
                                    font.family: "IBM Plex Mono"
                                    font.pixelSize: picker.scaledSize(10)
                                    font.bold: true
                                    anchors.verticalCenter: parent.verticalCenter
                                }

                                Rectangle {
                                    width: tagLabel.implicitWidth + picker.scaledSize(10)
                                    height: picker.scaledSize(16)
                                    radius: height / 2
                                    anchors.verticalCenter: parent.verticalCenter
                                    color: row.modelData.accent || picker.highlightColor

                                    Label {
                                        id: tagLabel
                                        anchors.centerIn: parent
                                        text: qsTr("#tag")
                                        color: row.modelData.background || picker.panelColor
                                        font.family: "IBM Plex Mono"
                                        font.pixelSize: picker.scaledSize(9)
                                        font.bold: true
                                    }
                                }

                                Label {
                                    text: qsTr("link")
                                    color: row.modelData.accent || picker.highlightColor
                                    font.family: "IBM Plex Mono"
                                    font.pixelSize: picker.scaledSize(10)
                                    font.underline: true
                                    anchors.verticalCenter: parent.verticalCenter
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    FileDialog {
        id: importDialog
        objectName: "importThemeDialog"
        title: qsTr("Import theme")
        fileMode: FileDialog.OpenFile
        nameFilters: [qsTr("Theme files (*.json)")]
        onAccepted: {
            if (typeof backend !== "undefined" && backend && backend.importTheme)
                backend.importTheme(selectedFile);
        }
    }
}
