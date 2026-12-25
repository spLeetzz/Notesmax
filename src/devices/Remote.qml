import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

// Remote input: the phone acts as touchpad + keyboard for this PC. Remote
// input is armed only while this sheet is open (POST /local/remote/arm) and
// disarmed on close or with the Disarm button. Provider capability flags come
// from GET /local/remote/status?deviceId=.
Rectangle {
    id: feature
    property var link
    property var device
    property var dialog
    property bool sheetMode: false
    property string sheetTitle: qsTr("Remote")
    signal activated()
    signal sheetClosed()

    // Local arm state; the daemon is the authority and auto-disarms after
    // two minutes without input.
    property bool armed: false
    property bool armAttempted: false
    property bool disarmedByUser: false
    property string armError: ""
    property bool statusKnown: false
    property bool statusProbed: false
    property var capabilities: null

    readonly property bool dark: dialog ? dialog.darkMode : true
    readonly property color accent: dialog ? dialog.accentColor : "#428bca"
    readonly property color strongText: dialog ? dialog.strongTextColor : "#eeeeee"
    readonly property color mutedText: dialog ? dialog.mutedColor : "#909191"
    readonly property color borderColor: dark ? "#333333" : "#d8d8d8"
    readonly property color okColor: "#4caf50"
    readonly property color offColor: dark ? "#e57373" : "#c62828"
    readonly property var capabilityList: [
        { key: "pointer", label: qsTr("Pointer") },
        { key: "clicks", label: qsTr("Clicks") },
        { key: "scroll", label: qsTr("Scroll") },
        { key: "keys", label: qsTr("Keys") },
        { key: "text", label: qsTr("Text") }
    ]
    readonly property int enabledCapabilityCount: {
        if (!statusKnown || !capabilities)
            return 0;
        var count = 0;
        for (var i = 0; i < capabilityList.length; ++i) {
            if (capabilities[capabilityList[i].key] === true)
                ++count;
        }
        return count;
    }
    readonly property bool anyCapability: enabledCapabilityCount > 0
    readonly property bool allCapabilities: statusKnown && capabilities
        && enabledCapabilityCount === capabilityList.length
    readonly property string deviceName: (device && device.name) ? String(device.name) : qsTr("Phone")

    function scaled(px) { return dialog ? dialog.scaled(px) : px }

    function capabilityEnabled(key) {
        return !!(statusKnown && capabilities && capabilities[key] === true);
    }

    function arm() {
        if (!feature.device || !feature.link || feature.armed)
            return;
        feature.armed = true;
        feature.armAttempted = true;
        feature.disarmedByUser = false;
        feature.armError = "";
        feature.link.send("/local/remote/arm", {
            deviceId: feature.device.id,
            enabled: true
        });
        feature.probeStatus();
    }

    function disarm(byUser) {
        if (byUser)
            feature.disarmedByUser = true;
        feature.armed = false;
        if (feature.device && feature.link) {
            feature.link.send("/local/remote/arm", {
                deviceId: feature.device.id,
                enabled: false
            });
        }
    }

    function applyStatus(data) {
        if (!data || typeof data !== "object")
            return;
        feature.statusKnown = true;
        if (data.capabilities && typeof data.capabilities === "object")
            feature.capabilities = data.capabilities;
        if (data.armed === false && feature.armed && !feature.disarmedByUser) {
            // The daemon's two-minute idle timeout disarmed us.
            feature.armed = false;
        }
    }

    function probeStatus() {
        if (!feature.sheetMode || !feature.device || feature.statusProbed)
            return;
        feature.statusProbed = true;
        var port = (feature.link && feature.link.daemonPort) ? feature.link.daemonPort : 47821;
        var xhr = new XMLHttpRequest();
        xhr.open("GET", "http://127.0.0.1:" + port + "/local/remote/status?deviceId="
                 + encodeURIComponent(feature.device.id));
        var token = (feature.link && feature.link.adminToken) ? String(feature.link.adminToken) : "";
        if (token.length > 0)
            xhr.setRequestHeader("X-Notesmax-Admin-Token", token);
        xhr.onreadystatechange = function() {
            if (xhr.readyState !== XMLHttpRequest.DONE)
                return;
            if (xhr.status !== 200)
                return;
            try {
                feature.applyStatus(JSON.parse(xhr.responseText));
            } catch (e) {
                // Leave the flags unknown; the sheet still arms and disarms.
            }
        };
        xhr.send();
    }

    anchors.fill: parent
    color: "transparent"
    border.width: 0
    radius: 0

    Component.onCompleted: {
        if (feature.sheetMode)
            feature.arm();
    }

    Component.onDestruction: {
        if (feature.armAttempted && feature.device && feature.link) {
            feature.link.send("/local/remote/arm", {
                deviceId: feature.device.id,
                enabled: false
            });
        }
    }

    onSheetModeChanged: {
        if (feature.sheetMode) {
            feature.arm();
        } else if (feature.armed) {
            feature.disarm(false);
        }
    }

    Connections {
        target: feature.link
        ignoreUnknownSignals: true
        enabled: feature.link !== undefined && feature.link !== null
        function onSendFinished(path, ok, status, error) {
            if (path.indexOf("remote/arm") < 0)
                return;
            if (!ok) {
                feature.armError = error;
                if (feature.armed)
                    feature.armed = false;
                return;
            }
            feature.armError = "";
            feature.probeStatus();
        }
    }

    Timer {
        id: statusTimer
        interval: 5000
        repeat: true
        running: feature.sheetMode && feature.armed
        onTriggered: {
            if (!feature.statusKnown) {
                feature.statusProbed = false;
                feature.probeStatus();
                return;
            }
            var port = (feature.link && feature.link.daemonPort) ? feature.link.daemonPort : 47821;
            var xhr = new XMLHttpRequest();
            xhr.open("GET", "http://127.0.0.1:" + port + "/local/remote/status?deviceId="
                     + encodeURIComponent(feature.device ? feature.device.id : ""));
            var token = (feature.link && feature.link.adminToken) ? String(feature.link.adminToken) : "";
            if (token.length > 0)
                xhr.setRequestHeader("X-Notesmax-Admin-Token", token);
            xhr.onreadystatechange = function() {
                if (xhr.readyState !== XMLHttpRequest.DONE)
                    return;
                if (xhr.status !== 200)
                    return;
                try {
                    feature.applyStatus(JSON.parse(xhr.responseText));
                } catch (e) {
                }
            };
            xhr.send();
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
            text: "\u2b1a"
            color: feature.accent
            font.family: "IBM Plex Mono"
            font.pixelSize: feature.scaled(18)
        }

        ColumnLayout {
            Layout.fillWidth: true
            spacing: 0

            Label {
                Layout.fillWidth: true
                text: qsTr("Remote")
                color: feature.strongText
                elide: Text.ElideRight
                font.family: "IBM Plex Mono"
                font.pixelSize: feature.scaled(12)
                font.bold: true
            }

            Label {
                Layout.fillWidth: true
                text: qsTr("Touchpad & keys")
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

            Rectangle {
                implicitWidth: feature.scaled(8)
                implicitHeight: feature.scaled(8)
                color: feature.armed ? feature.okColor : feature.mutedText
                radius: 0
            }

            Label {
                objectName: "remoteStatusLabel"
                Layout.fillWidth: true
                text: feature.armed
                    ? qsTr("Remote input active")
                    : (feature.disarmedByUser ? qsTr("Remote input paused") : qsTr("Remote input off"))
                color: feature.armed ? feature.strongText : feature.mutedText
                elide: Text.ElideRight
                font.family: "IBM Plex Mono"
                font.pixelSize: feature.scaled(12)
                font.bold: true
            }

            Rectangle {
                objectName: "remoteArmButton"
                implicitWidth: armLabel.implicitWidth + 24
                implicitHeight: feature.scaled(30)
                color: !feature.armed
                    ? feature.accent
                    : (armMouse.containsMouse ? (feature.dark ? "#222222" : "#ededed") : "transparent")
                border.color: !feature.armed ? feature.accent : feature.borderColor
                border.width: 1
                radius: 0

                Label {
                    id: armLabel
                    anchors.centerIn: parent
                    text: feature.armed ? qsTr("\u2014 Disarm") : qsTr("Arm")
                    color: !feature.armed
                        ? (dialog ? dialog.accentLabelColor : "#ffffff")
                        : feature.strongText
                    font.family: "IBM Plex Mono"
                    font.pixelSize: feature.scaled(11)
                }

                MouseArea {
                    id: armMouse
                    anchors.fill: parent
                    hoverEnabled: true
                    cursorShape: Qt.PointingHandCursor
                    onClicked: {
                        if (feature.armed)
                            feature.disarm(true);
                        else
                            feature.arm();
                    }
                }
            }
        }

        Label {
            objectName: "remoteHintLabel"
            Layout.fillWidth: true
            text: feature.armed
                ? qsTr("Your phone is the touchpad and keyboard. Open the notesmex app on %1 and use its Remote controls.").arg(feature.deviceName)
                : qsTr("Arm remote input to use %1 as this PC's touchpad and keyboard.").arg(feature.deviceName)
            color: feature.mutedText
            wrapMode: Text.Wrap
            font.family: "IBM Plex Mono"
            font.pixelSize: feature.scaled(11)
        }

        Label {
            visible: feature.armError.length > 0
            Layout.fillWidth: true
            text: feature.armError
            color: feature.offColor
            wrapMode: Text.Wrap
            font.family: "IBM Plex Mono"
            font.pixelSize: feature.scaled(10)
        }

        Rectangle {
            Layout.fillWidth: true
            implicitHeight: 1
            color: feature.borderColor
        }

        Label {
            text: qsTr("PC INPUT PROVIDERS")
            color: feature.mutedText
            font.family: "IBM Plex Mono"
            font.pixelSize: feature.scaled(10)
            font.bold: true
        }

        RowLayout {
            objectName: "remoteCapabilityRow"
            visible: feature.statusKnown
            Layout.fillWidth: true
            spacing: feature.scaled(6)

            Repeater {
                model: feature.capabilityList

                Rectangle {
                    required property var modelData
                    readonly property bool on: feature.capabilityEnabled(modelData.key)
                    objectName: "remoteCap_" + modelData.key
                    implicitWidth: capLabel.implicitWidth + 12
                    implicitHeight: feature.scaled(22)
                    color: on ? (feature.dark ? "#1f3322" : "#e3f3e6") : "transparent"
                    border.color: on ? feature.okColor : feature.borderColor
                    border.width: 1
                    radius: 0

                    Label {
                        id: capLabel
                        anchors.centerIn: parent
                        text: modelData.label
                        color: on ? (feature.dark ? feature.okColor : "#2e7d32") : feature.mutedText
                        font.family: "IBM Plex Mono"
                        font.pixelSize: feature.scaled(10)
                    }
                }
            }

            Item { Layout.fillWidth: true }
        }

        Label {
            objectName: "remoteCapabilityMessage"
            visible: !feature.statusKnown || !feature.anyCapability || !feature.allCapabilities
            Layout.fillWidth: true
            text: {
                if (!feature.statusKnown)
                    return qsTr("PC input providers were not reported by the daemon.");
                if (!feature.anyCapability)
                    return qsTr("No PC input tools responded (hyprctl, ydotool, wtype). Remote input is armed, but the PC will not respond until one is installed.");
                return qsTr("Only the highlighted inputs work on this PC; the rest are unavailable.");
            }
            color: feature.mutedText
            wrapMode: Text.Wrap
            font.family: "IBM Plex Mono"
            font.pixelSize: feature.scaled(10)
        }

        Label {
            Layout.fillWidth: true
            text: qsTr("Remote input turns off when you close this sheet or after two minutes without input.")
            color: feature.mutedText
            wrapMode: Text.Wrap
            font.family: "IBM Plex Mono"
            font.pixelSize: feature.scaled(10)
        }
    }

    MouseArea {
        visible: !feature.sheetMode
        anchors.fill: parent
        cursorShape: Qt.PointingHandCursor
        onClicked: feature.activated()
    }
}
