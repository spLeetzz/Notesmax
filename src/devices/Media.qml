import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

// Media: controls the phone's active player from the phone's media.state and
// shows a second "This PC" line while the PC player (desktop.media) reports a
// track. Commands go through POST /local/media {deviceId, action}.
Rectangle {
    id: feature
    property var link
    property var device
    property var dialog
    property bool sheetMode: false
    property string sheetTitle: qsTr("Media")
    signal activated()
    signal sheetClosed()

    readonly property bool dark: dialog ? dialog.darkMode : true
    readonly property color accent: dialog ? dialog.accentColor : "#428bca"
    readonly property color strongText: dialog ? dialog.strongTextColor : "#eeeeee"
    readonly property color mutedText: dialog ? dialog.mutedColor : "#909191"
    readonly property color borderColor: dark ? "#333333" : "#d8d8d8"
    readonly property color rowColor: dark ? "#121212" : "#ffffff"

    readonly property var phoneMedia: (device && device.media) ? device.media : null
    readonly property var pcMedia: (link && link.desktop && link.desktop.media) ? link.desktop.media : null
    readonly property bool hasPhoneMedia: !!phoneMedia
    readonly property bool hasPcMedia: !!pcMedia
    readonly property bool phonePlaying: hasPhoneMedia && phoneMedia.playing === true
    readonly property bool pcPlaying: hasPcMedia && pcMedia.playing === true

    readonly property string phoneTitle: hasPhoneMedia && phoneMedia.title ? String(phoneMedia.title) : ""
    readonly property string phoneArtist: hasPhoneMedia && phoneMedia.artist ? String(phoneMedia.artist) : ""
    readonly property string pcTitle: hasPcMedia && pcMedia.title ? String(pcMedia.title) : ""
    readonly property string pcArtist: hasPcMedia && pcMedia.artist ? String(pcMedia.artist) : ""
    readonly property string deviceName: (device && device.name) ? String(device.name) : qsTr("Phone")
    readonly property string tileSubtitle: {
        if (phoneTitle.length > 0)
            return phoneArtist.length > 0 ? phoneArtist + " \u2014 " + phoneTitle : phoneTitle;
        if (phoneArtist.length > 0)
            return phoneArtist;
        if (hasPcMedia)
            return qsTr("This PC: %1").arg(pcTitle.length > 0 ? pcTitle : qsTr("Playing"));
        return qsTr("No media playing");
    }

    function scaled(px) { return dialog ? dialog.scaled(px) : px }

    function sendAction(action) {
        if (!feature.link || !feature.device)
            return;
        feature.link.send("/local/media", {
            deviceId: feature.device.id,
            action: action
        });
    }

    function glyph(action, playing) {
        if (action === "prev")
            return "\u23ee";
        if (action === "next")
            return "\u23ed";
        if (action === "stop")
            return "\u23f9";
        return playing ? "\u23f8" : "\u25b6";
    }

    function tip(action) {
        if (action === "prev")
            return qsTr("Previous");
        if (action === "next")
            return qsTr("Next");
        if (action === "stop")
            return qsTr("Stop");
        return qsTr("Play / pause");
    }

    anchors.fill: parent
    color: "transparent"
    border.width: 0
    radius: 0

    Timer {
        id: pcRefreshTimer
        interval: 3000
        repeat: true
        running: feature.sheetMode
        onTriggered: {
            if (feature.link)
                feature.link.refreshDevices();
        }
    }

    // ---- Tile ----
    RowLayout {
        visible: !feature.sheetMode
        anchors.fill: parent
        anchors.leftMargin: feature.scaled(10)
        anchors.rightMargin: feature.scaled(10)
        spacing: feature.scaled(10)

        Label {
            text: feature.phonePlaying ? "\u23f8" : "\u25b6"
            color: feature.accent
            font.family: "IBM Plex Mono"
            font.pixelSize: feature.scaled(18)
        }

        ColumnLayout {
            Layout.fillWidth: true
            spacing: 0

            Label {
                Layout.fillWidth: true
                text: qsTr("Media")
                color: feature.strongText
                elide: Text.ElideRight
                font.family: "IBM Plex Mono"
                font.pixelSize: feature.scaled(12)
                font.bold: true
            }

            Label {
                objectName: "mediaTileSubtitle"
                Layout.fillWidth: true
                text: feature.tileSubtitle
                color: feature.mutedText
                elide: Text.ElideRight
                font.family: "IBM Plex Mono"
                font.pixelSize: feature.scaled(10)
            }
        }
    }

    // ---- Sheet ----
    ColumnLayout {
        visible: feature.sheetMode
        anchors.fill: parent
        spacing: feature.scaled(8)

        RowLayout {
            Layout.fillWidth: true
            spacing: feature.scaled(8)

            Label {
                text: qsTr("PHONE")
                color: feature.mutedText
                font.family: "IBM Plex Mono"
                font.pixelSize: feature.scaled(10)
                font.bold: true
            }

            Label {
                Layout.fillWidth: true
                text: feature.deviceName
                color: feature.mutedText
                elide: Text.ElideRight
                horizontalAlignment: Text.AlignRight
                font.family: "IBM Plex Mono"
                font.pixelSize: feature.scaled(10)
            }
        }

        Rectangle {
            objectName: "mediaPhoneTrack"
            Layout.fillWidth: true
            implicitHeight: phoneTrackCol.implicitHeight + 12
            color: feature.rowColor
            border.color: feature.borderColor
            border.width: 1
            radius: 0

            ColumnLayout {
                id: phoneTrackCol
                anchors.left: parent.left
                anchors.right: parent.right
                anchors.verticalCenter: parent.verticalCenter
                anchors.leftMargin: 10
                anchors.rightMargin: 10
                spacing: 2

                Label {
                    objectName: "mediaPhoneTitle"
                    Layout.fillWidth: true
                    text: feature.hasPhoneMedia
                        ? (feature.phoneTitle.length > 0 ? feature.phoneTitle : qsTr("Unknown track"))
                        : qsTr("No media playing")
                    color: feature.hasPhoneMedia ? feature.strongText : feature.mutedText
                    elide: Text.ElideRight
                    font.family: "IBM Plex Mono"
                    font.pixelSize: feature.scaled(12)
                    font.bold: true
                }

                Label {
                    objectName: "mediaPhoneArtist"
                    Layout.fillWidth: true
                    visible: feature.phoneArtist.length > 0
                    text: feature.phoneArtist
                    color: feature.mutedText
                    elide: Text.ElideRight
                    font.family: "IBM Plex Mono"
                    font.pixelSize: feature.scaled(10)
                }
            }
        }

        RowLayout {
            Layout.fillWidth: true
            spacing: feature.scaled(8)

            Repeater {
                model: ["prev", "playPause", "next", "stop"]

                Rectangle {
                    required property string modelData
                    objectName: "mediaPhone_" + modelData
                    implicitWidth: feature.scaled(44)
                    implicitHeight: feature.scaled(30)
                    color: mouse.containsMouse ? (feature.dark ? "#222222" : "#ededed") : "transparent"
                    border.color: mouse.containsMouse ? feature.accent : feature.borderColor
                    border.width: 1
                    radius: 0

                    Label {
                        anchors.centerIn: parent
                        text: feature.glyph(modelData, feature.phonePlaying)
                        color: feature.strongText
                        font.family: "IBM Plex Mono"
                        font.pixelSize: feature.scaled(13)
                    }

                    MouseArea {
                        id: mouse
                        anchors.fill: parent
                        hoverEnabled: true
                        cursorShape: Qt.PointingHandCursor
                        onClicked: feature.sendAction(modelData)
                    }
                }
            }

            Item { Layout.fillWidth: true }
        }

        Rectangle {
            Layout.fillWidth: true
            implicitHeight: 1
            color: feature.borderColor
        }

        // Second line: the PC's own player, only while it reports media.
        RowLayout {
            visible: feature.hasPcMedia
            Layout.fillWidth: true
            spacing: feature.scaled(8)

            Label {
                text: qsTr("THIS PC")
                color: feature.mutedText
                font.family: "IBM Plex Mono"
                font.pixelSize: feature.scaled(10)
                font.bold: true
            }

            Label {
                objectName: "mediaPcTitle"
                Layout.fillWidth: true
                text: {
                    if (feature.pcTitle.length > 0 && feature.pcArtist.length > 0)
                        return feature.pcTitle + " \u2014 " + feature.pcArtist;
                    if (feature.pcTitle.length > 0)
                        return feature.pcTitle;
                    if (feature.pcArtist.length > 0)
                        return feature.pcArtist;
                    return feature.pcPlaying ? qsTr("Playing") : qsTr("Paused");
                }
                color: feature.strongText
                elide: Text.ElideRight
                font.family: "IBM Plex Mono"
                font.pixelSize: feature.scaled(11)
            }
        }

        RowLayout {
            visible: feature.hasPcMedia
            Layout.fillWidth: true
            spacing: feature.scaled(8)

            Repeater {
                model: ["prev", "playPause", "next", "stop"]

                Rectangle {
                    required property string modelData
                    objectName: "mediaPc_" + modelData
                    implicitWidth: feature.scaled(44)
                    implicitHeight: feature.scaled(30)
                    color: pcMouse.containsMouse ? (feature.dark ? "#222222" : "#ededed") : "transparent"
                    border.color: pcMouse.containsMouse ? feature.accent : feature.borderColor
                    border.width: 1
                    radius: 0

                    Label {
                        anchors.centerIn: parent
                        text: feature.glyph(modelData, feature.pcPlaying)
                        color: feature.strongText
                        font.family: "IBM Plex Mono"
                        font.pixelSize: feature.scaled(13)
                    }

                    MouseArea {
                        id: pcMouse
                        anchors.fill: parent
                        hoverEnabled: true
                        cursorShape: Qt.PointingHandCursor
                        onClicked: feature.sendAction(modelData)
                    }
                }
            }

            Item { Layout.fillWidth: true }
        }
    }

    MouseArea {
        visible: !feature.sheetMode
        anchors.fill: parent
        cursorShape: Qt.PointingHandCursor
        onClicked: feature.activated()
    }
}
