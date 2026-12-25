import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

// Shared clipboard sheet: the latest PC clip preview, a "Send PC clipboard"
// action (POST /local/clipboard) and the last five cliphist entries from
// GET /local/clipboard/history. History degrades to a short note when the
// daemon route or cliphist is unavailable.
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
    readonly property color accentLabel: dialog ? dialog.accentLabelColor : "#ffffff"
    readonly property color strongText: dialog ? dialog.strongTextColor : "#eeeeee"
    readonly property color mutedText: dialog ? dialog.mutedColor : "#909191"
    readonly property color errorColor: dark ? "#e57373" : "#c62828"
    readonly property string deviceName: (device && device.name && device.name.length > 0)
        ? device.name : qsTr("phone")

    property var historyItems: []
    property bool historyLoaded: false
    property bool historyAvailable: false
    property string historyError: ""
    property bool sending: false
    property string pendingText: ""
    property string feedback: ""
    property bool feedbackIsError: false

    readonly property var latestItem: feature.historyItems.length > 0 ? feature.historyItems[0] : null
    readonly property var olderItems: feature.historyItems.slice(1)
    readonly property bool canSendClipboard: !feature.sending && !!feature.link
        && !!(feature.device && feature.device.id)
    function scaled(px) { return dialog ? dialog.scaled(px) : px }

    function requestHistory() {
        if (!feature.link || typeof feature.link.getJson !== "function") {
            feature.historyLoaded = true;
            feature.historyAvailable = false;
            feature.historyError = qsTr("Clipboard history unavailable — update the sync daemon.");
            return;
        }
        feature.historyError = "";
        feature.link.getJson("/local/clipboard/history?limit=5");
    }

    function applyHistory(body) {
        var parsed = null;
        try {
            parsed = JSON.parse(String(body || ""));
        } catch (e) {
            parsed = null;
        }
        if (!parsed || typeof parsed !== "object") {
            feature.historyLoaded = true;
            feature.historyAvailable = false;
            feature.historyError = qsTr("Could not read clipboard history.");
            return;
        }
        var items = [];
        var raw = (parsed.items && parsed.items.length) ? parsed.items : [];
        for (var i = 0; i < raw.length && items.length < 5; ++i) {
            if (raw[i] && typeof raw[i] === "object")
                items.push(raw[i]);
        }
        feature.historyItems = items;
        feature.historyAvailable = !!parsed.available;
        feature.historyLoaded = true;
        feature.historyError = parsed.available
            ? ""
            : qsTr("Clipboard history unavailable — install cliphist.");
    }

    function excerpt(value, maxLen) {
        var clean = String(value || "").replace(/\s+/g, " ").trim();
        if (clean.length <= maxLen)
            return clean;
        return clean.slice(0, Math.max(1, maxLen - 1)) + "…";
    }

    function itemText(item) {
        if (!item)
            return "";
        if (item.kind === "image")
            return "";
        if (item.text !== undefined && item.text !== null && String(item.text).length > 0)
            return String(item.text);
        return String(item.preview || "");
    }

    function itemLabel(item) {
        if (!item)
            return "";
        if (item.kind === "image")
            return qsTr("Image clip");
        var text = feature.excerpt(feature.itemText(item), 180);
        return text.length > 0 ? text : qsTr("Empty clip");
    }

    function rowLabel(item) {
        if (!item)
            return "";
        if (item.kind === "image")
            return qsTr("Image clip");
        var text = feature.excerpt(feature.itemText(item), 72);
        return text.length > 0 ? text : qsTr("Empty clip");
    }

    function sendText(text) {
        if (feature.sending || !feature.link || !feature.device || !feature.device.id)
            return;
        if (!text || text.length === 0)
            return;
        feature.pendingText = text;
        feature.sending = true;
        feature.feedback = "";
        feature.feedbackIsError = false;
        feature.link.send("/local/clipboard", { kind: "text", text: text });
    }

    function sendPcClipboard() {
        if (!feature.canSendClipboard)
            return;
        var content = clipboardReader.readClipboard();
        if (content.length === 0) {
            feature.feedback = qsTr("The PC clipboard has no text to send.");
            feature.feedbackIsError = true;
            return;
        }
        feature.sendText(content);
    }

    function sendHistoryItem(item) {
        if (!item || item.kind === "image")
            return;
        var text = feature.itemText(item);
        if (text.length === 0)
            return;
        feature.sendText(text);
    }

    function handleSendFinished(path, ok, status, error) {
        if (path !== "/local/clipboard")
            return;
        feature.sending = false;
        if (ok) {
            feature.pendingText = "";
            feature.feedback = qsTr("Sent to %1").arg(feature.deviceName);
            feature.feedbackIsError = false;
            if (feature.dialog && feature.dialog.toast)
                feature.dialog.toast(feature.feedback, "", "");
            refreshTimer.restart();
            return;
        }
        feature.feedback = (error && error.length > 0) ? error : qsTr("Could not send.");
        feature.feedbackIsError = true;
    }

    function handleGetFinished(path, ok, status, body, error) {
        if (String(path).indexOf("/local/clipboard/history") !== 0)
            return;
        if (ok) {
            feature.applyHistory(body);
            return;
        }
        feature.historyLoaded = true;
        feature.historyAvailable = false;
        feature.historyItems = [];
        feature.historyError = status === 404
            ? qsTr("Clipboard history unavailable — update the sync daemon.")
            : ((error && error.length > 0) ? error : qsTr("Could not read clipboard history."));
    }

    Component.onCompleted: {
        if (feature.sheetMode)
            feature.requestHistory();
    }

    anchors.fill: parent
    color: "transparent"
    border.width: 0
    radius: 0

    Timer {
        id: refreshTimer
        interval: 700
        onTriggered: {
            if (feature.sheetMode)
                feature.requestHistory();
        }
    }

    // The daemon's admin token never reaches QML, and QML cannot read the
    // PC clipboard directly: a hidden TextEdit pastes the clipboard text
    // (Qt paste() reads the system clipboard) so "Send PC clipboard" has
    // something to post to /local/clipboard.
    TextEdit {
        id: clipboardReader
        objectName: "clipboardReader"
        visible: false
        width: 0
        height: 0
        readOnly: false
        function readClipboard() {
            text = "";
            paste();
            var value = text;
            text = "";
            return value;
        }
    }

    Connections {
        target: feature.link
        ignoreUnknownSignals: true
        function onSendFinished(path, ok, status, error) {
            feature.handleSendFinished(path, ok, status, error);
        }
        function onGetFinished(path, ok, status, body, error) {
            feature.handleGetFinished(path, ok, status, body, error);
        }
        function onClipboardChangedReceived(from, data) {
            if (feature.sheetMode)
                refreshTimer.restart();
        }
    }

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
        spacing: feature.scaled(8)

        RowLayout {
            Layout.fillWidth: true
            spacing: feature.scaled(8)

            Button {
                id: sendClipboardButton
                objectName: "clipboardSendButton"
                enabled: feature.canSendClipboard
                text: feature.sending ? qsTr("Sending…") : qsTr("Send PC clipboard")
                onClicked: feature.sendPcClipboard()

                contentItem: Label {
                    text: sendClipboardButton.text
                    color: sendClipboardButton.enabled ? feature.accentLabel : feature.mutedText
                    horizontalAlignment: Text.AlignHCenter
                    verticalAlignment: Text.AlignVCenter
                    font.family: "IBM Plex Mono"
                    font.pixelSize: feature.scaled(12)
                }

                background: Rectangle {
                    implicitWidth: feature.scaled(168)
                    implicitHeight: feature.scaled(34)
                    radius: 0
                    color: sendClipboardButton.enabled
                        ? (sendClipboardButton.down ? Qt.darker(feature.accent, 1.15)
                                                    : sendClipboardButton.hovered ? Qt.lighter(feature.accent, 1.1) : feature.accent)
                        : (feature.dark ? "#202020" : "#eeeeee")
                    border.color: sendClipboardButton.enabled
                        ? Qt.darker(feature.accent, 1.1)
                        : (feature.dark ? "#424242" : "#c8c8c8")
                    border.width: 1
                }
            }

            Label {
                objectName: "clipboardFeedback"
                visible: feature.feedback.length > 0
                Layout.fillWidth: true
                text: feature.feedback
                color: feature.feedbackIsError ? feature.errorColor : feature.mutedText
                elide: Text.ElideMiddle
                font.family: "IBM Plex Mono"
                font.pixelSize: feature.scaled(10)
            }

            Item { Layout.fillWidth: true }
        }

        Label {
            Layout.fillWidth: true
            visible: feature.latestItem !== null
            text: qsTr("LATEST CLIP")
            color: feature.mutedText
            font.family: "IBM Plex Mono"
            font.pixelSize: feature.scaled(10)
            font.bold: true
        }

        Rectangle {
            objectName: "clipboardLatestCard"
            visible: feature.latestItem !== null
            Layout.fillWidth: true
            implicitHeight: latestCol.implicitHeight + 16
            color: feature.dark ? "#121212" : "#ffffff"
            border.color: feature.dark ? "#2d2d2d" : "#dcdcdc"
            border.width: 1
            radius: 0

            ColumnLayout {
                id: latestCol
                anchors.left: parent.left
                anchors.right: parent.right
                anchors.top: parent.top
                anchors.margins: 8
                spacing: 3

                RowLayout {
                    spacing: feature.scaled(6)

                    Label {
                        text: feature.latestItem && feature.latestItem.kind === "image" ? "\u{1f5bc}" : "T"
                        color: feature.accent
                        font.family: "IBM Plex Mono"
                        font.pixelSize: feature.scaled(11)
                        font.bold: true
                    }

                    Label {
                        text: feature.latestItem && feature.latestItem.kind === "image"
                            ? qsTr("Image") : qsTr("Text")
                        color: feature.mutedText
                        font.family: "IBM Plex Mono"
                        font.pixelSize: feature.scaled(10)
                    }
                }

                Label {
                    objectName: "clipboardLatestText"
                    Layout.fillWidth: true
                    text: feature.itemLabel(feature.latestItem)
                    color: feature.strongText
                    wrapMode: Text.Wrap
                    maximumLineCount: 2
                    elide: Text.ElideRight
                    font.family: "IBM Plex Mono"
                    font.pixelSize: feature.scaled(11)
                }
            }
        }

        Label {
            objectName: "clipboardHistoryStatus"
            Layout.fillWidth: true
            visible: feature.latestItem === null
            text: !feature.historyLoaded
                ? qsTr("Loading clipboard history…")
                : (feature.historyError.length > 0
                    ? feature.historyError
                    : qsTr("No clips yet."))
            color: feature.historyError.length > 0 ? feature.errorColor : feature.mutedText
            wrapMode: Text.Wrap
            font.family: "IBM Plex Mono"
            font.pixelSize: feature.scaled(11)
        }

        Label {
            Layout.fillWidth: true
            visible: feature.olderItems.length > 0
            text: qsTr("EARLIER CLIPS · click to send")
            color: feature.mutedText
            font.family: "IBM Plex Mono"
            font.pixelSize: feature.scaled(10)
            font.bold: true
        }

        Repeater {
            model: feature.olderItems

            Rectangle {
                objectName: "clipboardHistoryRow"
                required property var modelData
                Layout.fillWidth: true
                implicitHeight: feature.scaled(22)
                color: rowMouse.containsMouse && modelData.kind !== "image"
                    ? (feature.dark ? "#222222" : "#ededed")
                    : "transparent"
                border.color: feature.dark ? "#2a2a2a" : "#e0e0e0"
                border.width: 1
                radius: 0

                RowLayout {
                    anchors.fill: parent
                    anchors.leftMargin: feature.scaled(8)
                    anchors.rightMargin: feature.scaled(8)
                    spacing: feature.scaled(6)

                    Label {
                        text: modelData.kind === "image" ? "\u{1f5bc}" : "T"
                        color: feature.accent
                        font.family: "IBM Plex Mono"
                        font.pixelSize: feature.scaled(10)
                        font.bold: true
                    }

                    Label {
                        Layout.fillWidth: true
                        text: feature.rowLabel(modelData)
                        color: feature.strongText
                        elide: Text.ElideRight
                        font.family: "IBM Plex Mono"
                        font.pixelSize: feature.scaled(10)
                    }

                    Label {
                        visible: modelData.kind !== "image"
                        text: qsTr("Send")
                        color: feature.accent
                        font.family: "IBM Plex Mono"
                        font.pixelSize: feature.scaled(10)
                    }
                }

                MouseArea {
                    id: rowMouse
                    anchors.fill: parent
                    hoverEnabled: true
                    enabled: modelData.kind !== "image"
                    cursorShape: modelData.kind !== "image" ? Qt.PointingHandCursor : Qt.ArrowCursor
                    onClicked: feature.sendHistoryItem(modelData)
                }
            }
        }
    }

    MouseArea {
        visible: !feature.sheetMode
        anchors.fill: parent
        cursorShape: Qt.PointingHandCursor
        onClicked: feature.activated()
    }
}
