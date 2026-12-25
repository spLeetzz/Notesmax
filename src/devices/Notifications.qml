import QtQuick
import QtQuick.Controls
import QtQuick.Layouts
import notesmex.link 1.0

Rectangle {
    id: feature
    property var link
    property var device
    property var dialog
    property bool sheetMode: false
    property string sheetTitle: qsTr("Notifications")
    property string replyingKey: ""
    property string replyText: ""
    property string replyError: ""
    property real ageNow: Date.now()
    signal activated()
    signal sheetClosed()

    readonly property bool dark: dialog ? dialog.darkMode : true
    readonly property color accent: dialog ? dialog.accentColor : "#428bca"
    readonly property color strongText: dialog ? dialog.strongTextColor : "#eeeeee"
    readonly property color mutedText: dialog ? dialog.mutedColor : "#909191"
    readonly property int notificationCount: feature.device ? feature.device.notificationCount || 0 : 0
    readonly property string activeDeviceId: feature.device ? (feature.device.id || "") : ""
    readonly property int rowCount: feed.notifications ? feed.notifications.length : 0

    function scaled(px) { return dialog ? dialog.scaled(px) : px }

    function textOf(item, field) {
        if (!item)
            return "";
        var value = item[field];
        return value === undefined || value === null ? "" : String(value);
    }

    function keyOf(item) { return textOf(item, "key"); }

    function ageLabel(item) {
        var ms = item ? (item.receivedAtMs > 0 ? item.receivedAtMs : item.tsMs) : 0;
        if (!ms || ms <= 0)
            return qsTr("now");
        var seconds = Math.max(0, Math.round((feature.ageNow - ms) / 1000));
        if (seconds < 60)
            return qsTr("just now");
        if (seconds < 3600)
            return qsTr("%1m ago").arg(Math.floor(seconds / 60));
        if (seconds < 86400)
            return qsTr("%1h ago").arg(Math.floor(seconds / 3600));
        return qsTr("%1d ago").arg(Math.floor(seconds / 86400));
    }

    function beginReply(item) {
        var key = keyOf(item);
        if (!key)
            return;
        feature.replyError = "";
        if (feature.replyingKey === key) {
            feature.cancelReply();
            return;
        }
        feature.replyingKey = key;
        feature.replyText = "";
    }

    function cancelReply() {
        feature.replyingKey = "";
        feature.replyText = "";
    }

    function sendReply(item) {
        var key = keyOf(item);
        var text = feature.replyText.trim();
        if (!key || text.length === 0 || !feature.link)
            return;
        feature.replyError = "";
        feature.link.send("/local/notifications/reply",
                          { deviceId: feature.activeDeviceId, key: key, text: text });
        feature.cancelReply();
    }

    function dismiss(item) {
        var key = keyOf(item);
        if (!key || !feature.link)
            return;
        if (feature.replyingKey === key)
            feature.cancelReply();
        feed.removeLocally(key);
        feature.link.send("/local/notifications/dismiss",
                          { deviceId: feature.activeDeviceId, key: key });
    }

    function refreshAsync() {
        if (!feature.sheetMode)
            return;
        if (!feature.link || !feature.link.connected)
            return;
        feed.refresh();
    }

    component TileButton: Button {
        id: btn
        property bool dark: true
        property color accent: "#428bca"
        property color strongText: "#eeeeee"
        property bool primary: false
        property real fontScale: 1
        leftPadding: Math.round(9 * fontScale)
        rightPadding: Math.round(9 * fontScale)
        topPadding: Math.round(3 * fontScale)
        bottomPadding: Math.round(3 * fontScale)
        Keys.onReturnPressed: clicked()
        contentItem: Label {
            text: btn.text
            opacity: btn.enabled ? 1.0 : 0.45
            color: btn.primary ? "#ffffff" : btn.strongText
            horizontalAlignment: Text.AlignHCenter
            verticalAlignment: Text.AlignVCenter
            font.family: "IBM Plex Mono"
            font.pixelSize: Math.max(1, Math.round(10 * btn.fontScale))
        }
        background: Rectangle {
            implicitWidth: Math.round(40 * btn.fontScale)
            implicitHeight: Math.round(22 * btn.fontScale)
            radius: 0
            color: btn.primary
                ? (btn.down ? Qt.darker(btn.accent, 1.15)
                            : btn.hovered ? Qt.lighter(btn.accent, 1.1) : btn.accent)
                : btn.down
                    ? (btn.dark ? "#2a2a2a" : "#dedede")
                    : btn.hovered
                        ? (btn.dark ? "#242424" : "#eeeeee")
                        : (btn.dark ? "#202020" : "#f6f6f6")
            border.color: btn.primary ? Qt.darker(btn.accent, 1.1)
                                      : (btn.dark ? "#424242" : "#c8c8c8")
            border.width: 1
        }
    }

    NotificationFeed {
        id: feed
        objectName: "notificationsFeed"
        deviceId: feature.activeDeviceId
        daemonPort: feature.link ? feature.link.daemonPort : 47821
        vaultDir: feature.link ? feature.link.vaultDir : ""
    }

    Timer {
        id: refreshDebounce
        interval: 120
        onTriggered: feature.refreshAsync()
    }

    Timer {
        interval: 30000
        repeat: true
        running: feature.sheetMode
        onTriggered: feature.ageNow = Date.now()
    }

    Connections {
        target: feature.link
        ignoreUnknownSignals: true
        enabled: feature.sheetMode
        function onNotificationPosted(from, data) {
            if (!feature.device || from === feature.activeDeviceId)
                refreshDebounce.restart();
        }
        function onNotificationRemoved(from, data) {
            if (!feature.device || from === feature.activeDeviceId)
                refreshDebounce.restart();
        }
        function onConnectedChanged() {
            if (feature.link && feature.link.connected)
                refreshDebounce.restart();
        }
        function onSendFinished(path, ok, status, error) {
            if (path.indexOf("/local/notifications/") !== 0)
                return;
            if (!ok) {
                feature.replyError = error;
                refreshDebounce.restart();
            }
        }
    }

    onSheetModeChanged: {
        if (sheetMode)
            feed.refresh();
    }

    onActiveDeviceIdChanged: {
        if (sheetMode && activeDeviceId.length > 0)
            refreshDebounce.restart();
    }

    Component.onCompleted: {
        if (feature.sheetMode)
            feed.refresh();
    }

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
            text: "\u{1f514}"
            color: feature.accent
            font.family: "IBM Plex Mono"
            font.pixelSize: feature.scaled(18)
        }

        ColumnLayout {
            Layout.fillWidth: true
            spacing: 0

            Label {
                Layout.fillWidth: true
                text: feature.notificationCount > 0
                    ? qsTr("Notifications (%1)").arg(feature.notificationCount)
                    : qsTr("Notifications")
                color: feature.strongText
                elide: Text.ElideRight
                font.family: "IBM Plex Mono"
                font.pixelSize: feature.scaled(12)
                font.bold: true
            }

            Label {
                Layout.fillWidth: true
                text: qsTr("Mirror & reply")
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
            objectName: "notificationsError"
            Layout.fillWidth: true
            visible: text.length > 0
            text: feature.replyError.length > 0 ? feature.replyError : feed.error
            color: feature.dark ? "#e57373" : "#c62828"
            wrapMode: Text.Wrap
            font.family: "IBM Plex Mono"
            font.pixelSize: feature.scaled(10)
        }

        Label {
            objectName: "notificationsEmpty"
            Layout.fillWidth: true
            visible: feature.rowCount === 0
            text: qsTr("No notifications yet")
            color: feature.mutedText
            wrapMode: Text.Wrap
            font.family: "IBM Plex Mono"
            font.pixelSize: feature.scaled(11)
        }

        Flickable {
            id: listFlick
            visible: feature.rowCount > 0
            Layout.fillWidth: true
            Layout.fillHeight: true
            clip: true
            contentWidth: width
            contentHeight: rowsCol.implicitHeight
            boundsBehavior: Flickable.StopAtBounds

            ColumnLayout {
                id: rowsCol
                width: listFlick.width
                spacing: feature.scaled(6)

                Repeater {
                    model: feed.notifications

                    delegate: Rectangle {
                        id: row
                        required property var modelData
                        readonly property string nkey: feature.keyOf(modelData)
                        readonly property bool replying: feature.replyingKey === nkey
                        readonly property string appLabel: feature.textOf(modelData, "appName")
                        readonly property string titleLabel: feature.textOf(modelData, "title")
                        readonly property string bodyLabel: feature.textOf(modelData, "text")
                        objectName: "notificationsRow_" + nkey
                        Layout.fillWidth: true
                        implicitHeight: rowCol.implicitHeight + feature.scaled(16)
                        color: feature.dark ? "#121212" : "#ffffff"
                        border.color: feature.dark ? "#2d2d2d" : "#dcdcdc"
                        border.width: 1
                        radius: 0

                        ColumnLayout {
                            id: rowCol
                            anchors.left: parent.left
                            anchors.right: parent.right
                            anchors.top: parent.top
                            anchors.leftMargin: feature.scaled(10)
                            anchors.rightMargin: feature.scaled(10)
                            anchors.topMargin: feature.scaled(8)
                            spacing: feature.scaled(3)

                            RowLayout {
                                Layout.fillWidth: true
                                spacing: feature.scaled(6)

                                Label {
                                    Layout.fillWidth: true
                                    text: row.appLabel.length > 0
                                        ? row.appLabel + " \u00b7 " + feature.ageLabel(row.modelData)
                                        : feature.ageLabel(row.modelData)
                                    color: feature.mutedText
                                    elide: Text.ElideRight
                                    font.family: "IBM Plex Mono"
                                    font.pixelSize: feature.scaled(9)
                                }

                                TileButton {
                                    objectName: "notificationsReply_" + row.nkey
                                    visible: row.modelData && row.modelData.hasReply === true
                                    text: row.replying ? qsTr("Cancel") : qsTr("Reply")
                                    dark: feature.dark
                                    accent: feature.accent
                                    strongText: feature.strongText
                                    fontScale: feature.dialog ? feature.dialog.textScale : 1
                                    onClicked: feature.beginReply(row.modelData)
                                }

                                TileButton {
                                    objectName: "notificationsDismiss_" + row.nkey
                                    text: "\u00d7"
                                    dark: feature.dark
                                    accent: feature.accent
                                    strongText: feature.strongText
                                    fontScale: feature.dialog ? feature.dialog.textScale : 1
                                    onClicked: feature.dismiss(row.modelData)
                                }
                            }

                            Label {
                                objectName: "notificationsTitle_" + row.nkey
                                Layout.fillWidth: true
                                visible: row.titleLabel.length > 0
                                text: row.titleLabel
                                color: feature.strongText
                                elide: Text.ElideRight
                                font.family: "IBM Plex Mono"
                                font.pixelSize: feature.scaled(11)
                                font.bold: true
                            }

                            Label {
                                objectName: "notificationsText_" + row.nkey
                                Layout.fillWidth: true
                                visible: row.bodyLabel.length > 0
                                text: row.bodyLabel
                                color: feature.dark ? "#c8c8c8" : "#4a4d52"
                                wrapMode: Text.Wrap
                                maximumLineCount: 3
                                elide: Text.ElideRight
                                font.family: "IBM Plex Mono"
                                font.pixelSize: feature.scaled(10)
                            }

                            RowLayout {
                                visible: row.replying
                                Layout.fillWidth: true
                                spacing: feature.scaled(6)

                                TextField {
                                    id: replyField
                                    objectName: "notificationsReplyField_" + row.nkey
                                    Layout.fillWidth: true
                                    Layout.preferredHeight: feature.scaled(26)
                                    text: feature.replyText
                                    placeholderText: qsTr("Reply\u2026")
                                    color: feature.strongText
                                    placeholderTextColor: feature.mutedText
                                    selectByMouse: true
                                    font.family: "IBM Plex Mono"
                                    font.pixelSize: feature.scaled(11)
                                    leftPadding: feature.scaled(8)
                                    rightPadding: feature.scaled(8)
                                    topPadding: feature.scaled(4)
                                    bottomPadding: feature.scaled(4)
                                    background: Rectangle {
                                        color: feature.dark ? "#1d1d1d" : "#f4f4f4"
                                        border.color: feature.dark ? "#424242" : "#c8c8c8"
                                        border.width: 1
                                        radius: 0
                                    }
                                    onTextEdited: feature.replyText = text
                                    onAccepted: feature.sendReply(row.modelData)
                                    onVisibleChanged: {
                                        if (visible)
                                            Qt.callLater(function() { replyField.forceActiveFocus(); });
                                    }
                                }

                                TileButton {
                                    objectName: "notificationsReplySend_" + row.nkey
                                    text: qsTr("Send")
                                    primary: true
                                    enabled: feature.replyText.trim().length > 0
                                    dark: feature.dark
                                    accent: feature.accent
                                    strongText: feature.strongText
                                    fontScale: feature.dialog ? feature.dialog.textScale : 1
                                    onClicked: feature.sendReply(row.modelData)
                                }
                            }
                        }
                    }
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
