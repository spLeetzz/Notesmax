import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

// Ping / find-my-phone tile. The DevicesDialog shell fires POST /local/ping
// on tile click and holds pingActive for 2 s; this file renders the tile
// (and the 2 s "Ringing…" state) plus a small sheet body in case the tile
// is opened as a sheet.
Rectangle {
    id: feature
    property var link
    property var device
    property var dialog
    property bool sheetMode: false
    property string sheetTitle: qsTr("Ping")
    signal activated()
    signal sheetClosed()

    readonly property bool dark: dialog ? dialog.darkMode : true
    readonly property color accent: dialog ? dialog.accentColor : "#428bca"
    readonly property color accentLabel: dialog ? dialog.accentLabelColor : "#ffffff"
    readonly property color strongText: dialog ? dialog.strongTextColor : "#eeeeee"
    readonly property color mutedText: dialog ? dialog.mutedColor : "#909191"
    readonly property string deviceName: (device && device.name && device.name.length > 0)
        ? device.name : qsTr("phone")
    readonly property bool ringing: (dialog && dialog.pingActive) || feature.localRinging
    property bool localRinging: false
    function scaled(px) { return dialog ? dialog.scaled(px) : px }

    function triggerPing() {
        if (feature.link && feature.device && feature.device.id)
            feature.link.send("/local/ping", { deviceId: feature.device.id });
        feature.localRinging = true;
        ringTimer.restart();
        if (feature.dialog) {
            feature.dialog.pingActive = true;
            if (feature.dialog.toast)
                feature.dialog.toast(qsTr("Ping sent to %1").arg(feature.deviceName), "", "");
        }
    }

    anchors.fill: parent
    color: "transparent"
    border.width: 0
    radius: 0

    Timer {
        id: ringTimer
        interval: 2000
        onTriggered: feature.localRinging = false
    }

    RowLayout {
        visible: !feature.sheetMode
        anchors.fill: parent
        anchors.leftMargin: feature.scaled(10)
        anchors.rightMargin: feature.scaled(10)
        spacing: feature.scaled(10)

        Label {
            text: "\u26a1"
            color: feature.accent
            font.family: "IBM Plex Mono"
            font.pixelSize: feature.scaled(18)
        }

        ColumnLayout {
            Layout.fillWidth: true
            spacing: 0

            Label {
                objectName: "pingTileTitle"
                Layout.fillWidth: true
                text: feature.ringing ? qsTr("Ringing…") : qsTr("Ping")
                color: feature.ringing ? feature.accent : feature.strongText
                elide: Text.ElideRight
                font.family: "IBM Plex Mono"
                font.pixelSize: feature.scaled(12)
                font.bold: true
            }

            Label {
                Layout.fillWidth: true
                text: feature.ringing
                    ? qsTr("Ring + vibrate sent")
                    : qsTr("Ring phone")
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
            text: qsTr("Ping sends a ring and vibration to the phone.")
            color: feature.mutedText
            wrapMode: Text.Wrap
            font.family: "IBM Plex Mono"
            font.pixelSize: feature.scaled(11)
        }

        Button {
            id: ringButton
            objectName: "pingSheetButton"
            enabled: !feature.ringing
            text: feature.ringing ? qsTr("Ringing…") : qsTr("Ring phone")
            onClicked: feature.triggerPing()

            contentItem: Label {
                text: ringButton.text
                color: ringButton.enabled ? feature.accentLabel : feature.mutedText
                horizontalAlignment: Text.AlignHCenter
                verticalAlignment: Text.AlignVCenter
                font.family: "IBM Plex Mono"
                font.pixelSize: feature.scaled(12)
            }

            background: Rectangle {
                implicitWidth: feature.scaled(120)
                implicitHeight: feature.scaled(34)
                radius: 0
                color: ringButton.enabled
                    ? (ringButton.down ? Qt.darker(feature.accent, 1.15)
                                       : ringButton.hovered ? Qt.lighter(feature.accent, 1.1) : feature.accent)
                    : (feature.dark ? "#202020" : "#eeeeee")
                border.color: ringButton.enabled
                    ? Qt.darker(feature.accent, 1.1)
                    : (feature.dark ? "#424242" : "#c8c8c8")
                border.width: 1
            }
        }

        Item { Layout.fillHeight: true }
    }

    MouseArea {
        visible: !feature.sheetMode
        anchors.fill: parent
        cursorShape: Qt.PointingHandCursor
        onClicked: feature.activated()
    }
}
