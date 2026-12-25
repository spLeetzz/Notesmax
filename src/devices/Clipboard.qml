import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

// Feature seam: Shared clipboard (wave B1 fills the sheet in).
Rectangle {
    id: feature
    property var link
    property var device
    property var dialog
    property bool sheetMode: false
    property string sheetTitle: qsTr("Clipboard")
    signal activated()
    signal sheetClosed()

    readonly property bool dark: dialog ? dialog.darkMode : true
    readonly property color accent: dialog ? dialog.accentColor : "#428bca"
    readonly property color strongText: dialog ? dialog.strongTextColor : "#eeeeee"
    readonly property color mutedText: dialog ? dialog.mutedColor : "#909191"
    function scaled(px) { return dialog ? dialog.scaled(px) : px }

    anchors.fill: parent
    color: "transparent"
    border.width: 0
    radius: 0

    RowLayout {
        visible: !feature.sheetMode
        anchors.fill: parent
        anchors.leftMargin: feature.scaled(10)
        anchors.rightMargin: feature.scaled(10)
        spacing: feature.scaled(10)

        Label {
            text: "\u{1f4cb}"
            color: feature.accent
            font.family: "IBM Plex Mono"
            font.pixelSize: feature.scaled(18)
        }

        ColumnLayout {
            Layout.fillWidth: true
            spacing: 0

            Label {
                Layout.fillWidth: true
                text: qsTr("Clipboard")
                color: feature.strongText
                elide: Text.ElideRight
                font.family: "IBM Plex Mono"
                font.pixelSize: feature.scaled(12)
                font.bold: true
            }

            Label {
                Layout.fillWidth: true
                text: qsTr("Shared text")
                color: feature.mutedText
                elide: Text.ElideRight
                font.family: "IBM Plex Mono"
                font.pixelSize: feature.scaled(10)
            }
        }
    }

    ColumnLayout {
        visible: feature.sheetMode
        anchors.fill: parent
        spacing: feature.scaled(10)

        Label {
            Layout.fillWidth: true
            text: qsTr("Send this PC's clipboard and view recent items.")
            color: feature.mutedText
            wrapMode: Text.Wrap
            font.family: "IBM Plex Mono"
            font.pixelSize: feature.scaled(11)
        }
    }

    MouseArea {
        visible: !feature.sheetMode
        anchors.fill: parent
        cursorShape: Qt.PointingHandCursor
        onClicked: feature.activated()
    }
}
