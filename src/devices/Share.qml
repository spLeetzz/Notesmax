import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

// Share text / URL to the phone. One field + Send; the kind is detected
// from the text (http/https URL vs plain text) and posted to
// POST /local/share { deviceId, kind, text }.
Rectangle {
    id: feature
    property var link
    property var device
    property var dialog
    property bool sheetMode: false
    property string sheetTitle: qsTr("Share text")
    signal activated()
    signal sheetClosed()

    readonly property bool dark: dialog ? dialog.darkMode : true
    readonly property color accent: dialog ? dialog.accentColor : "#428bca"
    readonly property color accentLabel: dialog ? dialog.accentLabelColor : "#ffffff"
    readonly property color strongText: dialog ? dialog.strongTextColor : "#eeeeee"
    readonly property color mutedText: dialog ? dialog.mutedColor : "#909191"
    readonly property color bodyText: dialog ? dialog.textColor : "#d0d0d0"
    readonly property color errorColor: dark ? "#e57373" : "#c62828"
    readonly property string deviceName: (device && device.name && device.name.length > 0)
        ? device.name : qsTr("phone")

    property alias draft: shareInput.text
    property bool sending: false
    property string pendingText: ""
    property string feedback: ""
    property bool feedbackIsError: false

    readonly property string detectedKind: feature.detectKind(feature.draft)
    readonly property bool canSend: feature.draft.trim().length > 0 && !feature.sending
        && !!feature.link && !!(feature.device && feature.device.id)
    function scaled(px) { return dialog ? dialog.scaled(px) : px }

    function detectKind(value) {
        var text = String(value || "").trim();
        if (text.length === 0)
            return "";
        if (/\s/.test(text))
            return "text";
        return /^https?:\/\/[^\s]+$/i.test(text) ? "url" : "text";
    }

    function sendNow() {
        if (!feature.canSend)
            return;
        var text = feature.draft.trim();
        feature.pendingText = text;
        feature.sending = true;
        feature.feedback = "";
        feature.feedbackIsError = false;
        feature.link.send("/local/share", {
            deviceId: feature.device.id,
            kind: feature.detectKind(text),
            text: text
        });
    }

    function handleSendFinished(path, ok, status, error) {
        if (path !== "/local/share")
            return;
        feature.sending = false;
        if (ok) {
            if (feature.draft.trim() === feature.pendingText)
                feature.draft = "";
            feature.pendingText = "";
            feature.feedback = qsTr("Sent to %1").arg(feature.deviceName);
            feature.feedbackIsError = false;
            if (feature.dialog && feature.dialog.toast)
                feature.dialog.toast(feature.feedback, "", "");
            return;
        }
        feature.feedback = (error && error.length > 0) ? error : qsTr("Could not send.");
        feature.feedbackIsError = true;
    }

    Component.onCompleted: {
        if (feature.sheetMode)
            shareInput.forceActiveFocus();
    }

    anchors.fill: parent
    color: "transparent"
    border.width: 0
    radius: 0

    Connections {
        target: feature.link
        ignoreUnknownSignals: true
        function onSendFinished(path, ok, status, error) {
            feature.handleSendFinished(path, ok, status, error);
        }
    }

    RowLayout {
        visible: !feature.sheetMode
        anchors.fill: parent
        anchors.leftMargin: feature.scaled(10)
        anchors.rightMargin: feature.scaled(10)
        spacing: feature.scaled(10)

        Label {
            text: "\u2197"
            color: feature.accent
            font.family: "IBM Plex Mono"
            font.pixelSize: feature.scaled(18)
        }

        ColumnLayout {
            Layout.fillWidth: true
            spacing: 0

            Label {
                Layout.fillWidth: true
                text: qsTr("Share text")
                color: feature.strongText
                elide: Text.ElideRight
                font.family: "IBM Plex Mono"
                font.pixelSize: feature.scaled(12)
                font.bold: true
            }

            Label {
                Layout.fillWidth: true
                text: qsTr("Text or URL")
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
        spacing: feature.scaled(8)

        Label {
            objectName: "shareHeading"
            Layout.fillWidth: true
            text: qsTr("Send to %1").arg(feature.deviceName)
            color: feature.strongText
            elide: Text.ElideRight
            font.family: "IBM Plex Mono"
            font.pixelSize: feature.scaled(12)
            font.bold: true
        }

        Rectangle {
            Layout.fillWidth: true
            Layout.preferredHeight: feature.scaled(96)
            color: feature.dark ? "#121212" : "#ffffff"
            border.color: shareInput.activeFocus
                ? feature.accent
                : (feature.dark ? "#363636" : "#cccccc")
            border.width: 1
            radius: 0

            TextArea {
                id: shareInput
                objectName: "shareInput"
                anchors.fill: parent
                anchors.margins: feature.scaled(8)
                placeholderText: qsTr("Paste a link or type a message")
                placeholderTextColor: feature.mutedText
                color: feature.strongText
                selectionColor: feature.accent
                selectedTextColor: feature.accentLabel
                wrapMode: TextArea.Wrap
                background: null
                font.family: "IBM Plex Mono"
                font.pixelSize: feature.scaled(11)
                selectByMouse: true
                Keys.onPressed: function(event) {
                    if ((event.key === Qt.Key_Return || event.key === Qt.Key_Enter)
                            && !(event.modifiers & Qt.ShiftModifier)) {
                        feature.sendNow();
                        event.accepted = true;
                    }
                }
            }
        }

        RowLayout {
            Layout.fillWidth: true
            spacing: feature.scaled(8)

            Rectangle {
                objectName: "shareKindPill"
                visible: feature.detectedKind.length > 0
                implicitWidth: kindLabel.implicitWidth + 14
                implicitHeight: feature.scaled(22)
                color: "transparent"
                border.color: feature.accent
                border.width: 1
                radius: 0

                Label {
                    id: kindLabel
                    anchors.centerIn: parent
                    text: feature.detectedKind === "url" ? qsTr("Link") : qsTr("Text")
                    color: feature.accent
                    font.family: "IBM Plex Mono"
                    font.pixelSize: feature.scaled(10)
                }
            }

            Label {
                objectName: "shareFeedback"
                visible: feature.feedback.length > 0
                Layout.fillWidth: true
                text: feature.feedback
                color: feature.feedbackIsError ? feature.errorColor : feature.mutedText
                elide: Text.ElideMiddle
                font.family: "IBM Plex Mono"
                font.pixelSize: feature.scaled(10)
            }

            Item { Layout.fillWidth: true }

            Button {
                id: sendButton
                objectName: "shareSendButton"
                enabled: feature.canSend
                text: feature.sending ? qsTr("Sending…") : qsTr("Send")
                onClicked: feature.sendNow()

                contentItem: Label {
                    text: sendButton.text
                    color: sendButton.enabled ? feature.accentLabel : feature.mutedText
                    horizontalAlignment: Text.AlignHCenter
                    verticalAlignment: Text.AlignVCenter
                    font.family: "IBM Plex Mono"
                    font.pixelSize: feature.scaled(12)
                }

                background: Rectangle {
                    implicitWidth: feature.scaled(96)
                    implicitHeight: feature.scaled(34)
                    radius: 0
                    color: sendButton.enabled
                        ? (sendButton.down ? Qt.darker(feature.accent, 1.15)
                                           : sendButton.hovered ? Qt.lighter(feature.accent, 1.1) : feature.accent)
                        : (feature.dark ? "#202020" : "#eeeeee")
                    border.color: sendButton.enabled
                        ? Qt.darker(feature.accent, 1.1)
                        : (feature.dark ? "#424242" : "#c8c8c8")
                    border.width: 1
                }
            }
        }

        Label {
            Layout.fillWidth: true
            text: qsTr("Enter sends · Shift+Enter adds a line")
            color: feature.mutedText
            elide: Text.ElideRight
            font.family: "IBM Plex Mono"
            font.pixelSize: feature.scaled(10)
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
