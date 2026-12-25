import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

Dialog {
    id: root
    objectName: "devicesDialog"

    property var link
    property var vault
    property bool darkMode: true
    property color pageColor: darkMode ? "#101010" : "#f4f4f4"
    property color panelColor: darkMode ? "#1d1d1d" : "#f0f0f0"
    property color textColor: darkMode ? "#d0d0d0" : "#42464c"
    property color strongTextColor: darkMode ? "#eeeeee" : "#222324"
    property color mutedColor: darkMode ? "#909191" : "#777a7f"
    property color accentColor: "#428bca"
    property color accentLabelColor: "#ffffff"
    property real textScale: 1
    property int containerWidth: 1280
    property int containerHeight: 820

    // "" | "files" | "clipboard" | "notifications" | "remote" | "media" | "share" | "more"
    property string sheet: ""
    property bool pairingView: false
    property bool pingActive: false
    property string armedRevokeId: ""

    readonly property var currentDevice:
        (link && link.devices && link.devices.length > 0) ? link.devices[0] : null
    readonly property bool deviceOnline: !!(currentDevice && currentDevice.online)
    readonly property bool daemonConnected: !!(link && link.connected)
    readonly property bool batteryKnown: {
        var battery = currentDevice ? currentDevice.battery : null;
        return !!battery && battery.level !== undefined && battery.level !== null && battery.level >= 0;
    }
    readonly property color onlineColor: "#4caf50"

    readonly property var allTiles: [
        { id: "ping", source: "devices/Ping.qml", capability: "ping" },
        { id: "files", source: "devices/Files.qml", capability: "files" },
        { id: "clipboard", source: "devices/Clipboard.qml", capability: "clipboard" },
        { id: "notifications", source: "devices/Notifications.qml", capability: "notifications" },
        { id: "remote", source: "devices/Remote.qml", capability: "remote" },
        { id: "media", source: "devices/Media.qml", capability: "media" },
        { id: "share", source: "devices/Share.qml", capability: "share" },
        { id: "more", source: "", capability: "" }
    ]
    readonly property var visibleTiles: {
        var caps = (link && link.capabilities) ? link.capabilities : [];
        var out = [];
        for (var i = 0; i < allTiles.length; ++i) {
            var tile = allTiles[i];
            if (caps.length === 0 || tile.capability.length === 0 || caps.indexOf(tile.capability) >= 0)
                out.push(tile);
        }
        return out;
    }
    readonly property var infoRows: currentDevice ? [
        { label: qsTr("Name"), value: currentDevice.name || qsTr("Unknown") },
        { label: qsTr("Device ID"), value: currentDevice.id || "" },
        { label: qsTr("Last seen"), value: formatTime(currentDevice.lastSeenMs) },
        { label: qsTr("Paired on PC"), value: (link && link.desktop && link.desktop.name)
            ? link.desktop.name : qsTr("Unknown") }
    ] : []
    readonly property string headerTitle: {
        if (sheet.length > 0) {
            if (sheet === "more")
                return qsTr("More");
            var loaded = sheetLoader.item;
            if (loaded && loaded.sheetTitle)
                return loaded.sheetTitle;
            return "";
        }
        if (pairingView || !currentDevice)
            return qsTr("Pair a phone");
        return qsTr("Devices");
    }
    readonly property string statusText: {
        if (!daemonConnected)
            return qsTr("Daemon offline");
        if (deviceOnline)
            return qsTr("%1 connected").arg(currentDevice.name || "");
        return qsTr("No device online");
    }

    function scaled(px) {
        return Math.max(1, Math.round(px * textScale));
    }

    function sheetSourceFor(id) {
        for (var i = 0; i < allTiles.length; ++i) {
            if (allTiles[i].id === id)
                return allTiles[i].source;
        }
        return "";
    }

    function openSheet(id) {
        if (id === "" || id === "more" || sheetSourceFor(id).length > 0) {
            sheet = id;
            pairingView = false;
        }
    }

    function closeSheet() {
        sheet = "";
        disarmRevoke();
    }

    function disarmRevoke() {
        armedRevokeId = "";
        revokeArmTimer.stop();
    }

    function handleBack() {
        if (sheet.length > 0) {
            closeSheet();
            return;
        }
        if (pairingView) {
            pairingView = false;
            return;
        }
        close();
    }

    function handleTile(id) {
        if (!currentDevice)
            return;
        if (id === "ping") {
            if (link)
                link.send("/local/ping", { deviceId: currentDevice.id });
            pingActive = true;
            pingTimer.restart();
            toast(qsTr("Ping sent to %1").arg(currentDevice.name || ""), "", "");
            return;
        }
        openSheet(id);
    }

    function formatAge(ms) {
        if (!ms || ms <= 0)
            return qsTr("Unknown");
        var seconds = Math.max(0, Math.round((Date.now() - ms) / 1000));
        if (seconds < 60)
            return qsTr("just now");
        if (seconds < 3600)
            return qsTr("%1m ago").arg(Math.floor(seconds / 60));
        if (seconds < 86400)
            return qsTr("%1h ago").arg(Math.floor(seconds / 3600));
        return qsTr("%1d ago").arg(Math.floor(seconds / 86400));
    }

    function formatTime(ms) {
        if (!ms || ms <= 0)
            return qsTr("Unknown");
        return new Date(ms).toLocaleString(Qt.locale(), Locale.ShortFormat);
    }

    function formatLastSeen(device) {
        if (!device)
            return "";
        if (device.online)
            return qsTr("connected");
        if (device.lastSeenMs && device.lastSeenMs > 0)
            return qsTr("offline") + " \u00b7 " + qsTr("last seen %1").arg(formatAge(device.lastSeenMs));
        return qsTr("offline");
    }

    function notificationCount(device) {
        return device ? (device.notificationCount || 0) : 0;
    }

    function diagnosticsText() {
        var payload = {
            link: {
                connected: daemonConnected,
                error: link ? link.error : "",
                capabilities: link ? link.capabilities : []
            },
            device: currentDevice || null,
            desktop: link ? link.desktop : null
        };
        return JSON.stringify(payload, null, 2);
    }

    signal toast(string message, string action, string actionUrl)
    signal syncRequested()

    Timer {
        id: pingTimer
        interval: 2000
        onTriggered: root.pingActive = false
    }

    Timer {
        id: revokeArmTimer
        interval: 4000
        onTriggered: root.armedRevokeId = ""
    }

    Shortcut {
        sequence: "Escape"
        enabled: root.opened
        onActivated: root.handleBack()
    }

    title: headerTitle
    modal: true
    focus: true
    closePolicy: Popup.CloseOnPressOutside
    implicitWidth: Math.round(620 * textScale)
    implicitHeight: Math.round(560 * textScale)
    width: Math.max(0, Math.min(implicitWidth, containerWidth - 32))
    height: Math.max(0, Math.min(implicitHeight, containerHeight - 32))
    x: Math.round((containerWidth - width) / 2)
    y: Math.round((containerHeight - height) / 2)
    padding: 0

    onAboutToShow: {
        disarmRevoke();
        sheet = "";
        if (vault) {
            vault.refreshSyncStatus();
            vault.generatePairQr();
        }
        if (link) {
            link.start();
            link.refreshDevices();
        }
    }

    onAboutToHide: {
        sheet = "";
        pairingView = false;
        pingActive = false;
        disarmRevoke();
    }

    Connections {
        target: root.link
        function onSendFinished(path, ok, status, error) {
            if (!ok && error.length > 0)
                root.toast(error, "", "");
        }
    }

    Overlay.modal: Rectangle {
        color: Qt.rgba(root.pageColor.r, root.pageColor.g, root.pageColor.b, 0.8)
    }

    background: Rectangle {
        color: root.darkMode ? "#181818" : "#fbfbfb"
        border.color: root.darkMode ? "#343434" : "#d8d8d8"
        border.width: 1
        radius: 0
    }

    header: Item {
        LayoutMirroring.enabled: Qt.application.layoutDirection === Qt.RightToLeft
        LayoutMirroring.childrenInherit: true
        implicitHeight: headerRow.implicitHeight + 28

        RowLayout {
            id: headerRow
            anchors.left: parent.left
            anchors.right: parent.right
            anchors.verticalCenter: parent.verticalCenter
            anchors.leftMargin: 24
            anchors.rightMargin: 24
            spacing: 10

            Rectangle {
                objectName: "devicesBackButton"
                visible: root.sheet.length > 0 || root.pairingView
                implicitWidth: root.scaled(24)
                implicitHeight: root.scaled(24)
                color: "transparent"
                border.color: root.darkMode ? "#424242" : "#c4c4c4"
                border.width: 1
                radius: 0

                Label {
                    anchors.centerIn: parent
                    text: "\u2039"
                    color: root.strongTextColor
                    font.family: "IBM Plex Mono"
                    font.pixelSize: root.scaled(14)
                    font.bold: true
                }

                MouseArea {
                    anchors.fill: parent
                    cursorShape: Qt.PointingHandCursor
                    onClicked: root.handleBack()
                }
            }

            Label {
                objectName: "devicesHeaderTitle"
                Layout.fillWidth: true
                text: root.headerTitle
                color: root.strongTextColor
                elide: Text.ElideRight
                font.family: "IBM Plex Mono"
                font.pixelSize: root.scaled(15)
                font.bold: true
            }

            Rectangle {
                implicitWidth: statusPillLabel.implicitWidth + 16
                implicitHeight: root.scaled(24)
                color: (root.daemonConnected && root.deviceOnline)
                    ? (root.darkMode ? "#1f3322" : "#e3f3e6")
                    : "transparent"
                border.color: (root.daemonConnected && root.deviceOnline)
                    ? root.onlineColor
                    : (root.darkMode ? "#424242" : "#c4c4c4")
                border.width: 1
                radius: 0

                Label {
                    id: statusPillLabel
                    anchors.centerIn: parent
                    text: root.statusText
                    color: (root.daemonConnected && root.deviceOnline)
                        ? root.onlineColor
                        : root.mutedColor
                    font.family: "IBM Plex Mono"
                    font.pixelSize: root.scaled(10)
                }
            }
        }

        Rectangle {
            anchors.left: parent.left
            anchors.right: parent.right
            anchors.bottom: parent.bottom
            height: 1
            color: root.darkMode ? "#2a2a2a" : "#e2e2e2"
        }
    }

    contentItem: Flickable {
        id: flick
        clip: true
        contentWidth: width
        contentHeight: bodyCol.implicitHeight + 32
        boundsBehavior: Flickable.StopAtBounds

        ColumnLayout {
            id: bodyCol
            width: parent.width - 48
            x: 24
            y: 16
            spacing: 14

            Label {
                Layout.fillWidth: true
                visible: root.link && root.link.error.length > 0 && !root.daemonConnected
                text: root.link ? root.link.error : ""
                color: root.darkMode ? "#e57373" : "#c62828"
                wrapMode: Text.Wrap
                font.family: "IBM Plex Mono"
                font.pixelSize: root.scaled(11)
            }

            // ---- Sheet: feature body loaded from src/devices/<Name>.qml ----
            Loader {
                id: sheetLoader
                objectName: "devicesSheetLoader"
                visible: root.sheet.length > 0 && root.sheet !== "more"
                Layout.fillWidth: true
                Layout.preferredHeight: visible ? root.scaled(260) : 0
                source: (root.sheet.length > 0 && root.sheet !== "more")
                    ? root.sheetSourceFor(root.sheet)
                    : ""
                onLoaded: {
                    item.link = Qt.binding(function() { return root.link; });
                    item.device = Qt.binding(function() { return root.currentDevice; });
                    item.dialog = root;
                    item.sheetMode = true;
                    if (item.sheetClosed)
                        item.sheetClosed.connect(function() { root.closeSheet(); });
                }
            }

            // ---- Sheet: More (shell-owned device info + revoke) ----
            ColumnLayout {
                visible: root.sheet === "more"
                Layout.fillWidth: true
                spacing: 10

                Label {
                    text: qsTr("DEVICE INFO")
                    color: root.mutedColor
                    font.family: "IBM Plex Mono"
                    font.pixelSize: root.scaled(10)
                    font.bold: true
                }

                Repeater {
                    model: root.infoRows.length

                    Rectangle {
                        required property int index
                        readonly property var rowData: root.infoRows[index]
                        Layout.fillWidth: true
                        implicitHeight: infoRow.implicitHeight + 12
                        color: root.darkMode ? "#121212" : "#ffffff"
                        border.color: root.darkMode ? "#2d2d2d" : "#dcdcdc"
                        border.width: 1
                        radius: 0

                        RowLayout {
                            id: infoRow
                            anchors.left: parent.left
                            anchors.right: parent.right
                            anchors.verticalCenter: parent.verticalCenter
                            anchors.leftMargin: 10
                            anchors.rightMargin: 10
                            spacing: 8

                            Label {
                                text: rowData.label
                                color: root.mutedColor
                                font.family: "IBM Plex Mono"
                                font.pixelSize: root.scaled(10)
                            }

                            Label {
                                Layout.fillWidth: true
                                text: rowData.value
                                color: root.strongTextColor
                                elide: Text.ElideMiddle
                                horizontalAlignment: Text.AlignRight
                                font.family: "IBM Plex Mono"
                                font.pixelSize: root.scaled(11)
                            }
                        }
                    }
                }

                RowLayout {
                    Layout.fillWidth: true
                    spacing: 10

                    SquareDialogButton {
                        objectName: "devicesRevokeButton"
                        visible: root.currentDevice !== null
                        text: root.armedRevokeId === "__device__"
                            ? qsTr("Click again to revoke") : qsTr("Revoke device")
                        darkMode: root.darkMode
                        textScale: root.textScale
                        activeColor: root.accentColor
                        activeLabelColor: root.accentLabelColor
                        labelColor: root.darkMode ? "#e57373" : "#c62828"
                        onClicked: {
                            if (!root.currentDevice)
                                return;
                            if (root.armedRevokeId !== "__device__") {
                                root.armedRevokeId = "__device__";
                                revokeArmTimer.restart();
                                return;
                            }
                            root.disarmRevoke();
                            if (root.vault)
                                root.vault.revokeDevice(root.currentDevice.id);
                            if (root.link)
                                root.link.refreshDevices();
                            root.closeSheet();
                        }
                    }

                    SquareDialogButton {
                        objectName: "devicesDiagnosticsButton"
                        text: qsTr("Copy diagnostics")
                        darkMode: root.darkMode
                        textScale: root.textScale
                        activeColor: root.accentColor
                        activeLabelColor: root.accentLabelColor
                        onClicked: {
                            diagnosticsHelper.copyText(root.diagnosticsText());
                            root.toast(qsTr("Diagnostics copied"), "", "");
                        }
                    }

                    Item { Layout.fillWidth: true }
                }

                TextEdit {
                    id: diagnosticsHelper
                    visible: false
                    width: 0
                    height: 0
                    function copyText(value) {
                        text = value;
                        selectAll();
                        copy();
                    }
                }
            }

            // ---- Pairing (empty state and Add device) ----
            ColumnLayout {
                visible: root.sheet.length === 0 && (root.pairingView || root.currentDevice === null)
                Layout.fillWidth: true
                spacing: 12

                Label {
                    Layout.fillWidth: true
                    text: qsTr("Pair a phone")
                    color: root.strongTextColor
                    font.family: "IBM Plex Mono"
                    font.pixelSize: root.scaled(13)
                    font.bold: true
                }

                RowLayout {
                    Layout.fillWidth: true
                    spacing: 18

                    Rectangle {
                        implicitWidth: root.scaled(192)
                        implicitHeight: root.scaled(192)
                        color: "#ffffff"
                        border.color: root.darkMode ? "#343434" : "#d0d0d0"
                        border.width: 1
                        radius: 0

                        Image {
                            anchors.fill: parent
                            anchors.margins: 8
                            source: root.vault ? root.vault.qrDataUri : ""
                            fillMode: Image.PreserveAspectFit
                            smooth: false
                            visible: source.toString().length > 0
                        }

                        Label {
                            anchors.centerIn: parent
                            visible: !root.vault || root.vault.qrDataUri.length === 0
                            text: qsTr("No QR")
                            color: "#444444"
                            font.family: "IBM Plex Mono"
                            font.pixelSize: root.scaled(11)
                        }
                    }

                    ColumnLayout {
                        Layout.fillWidth: true
                        spacing: 8

                        Label {
                            text: qsTr("SCAN QR OR PAIR ON LAN")
                            color: root.mutedColor
                            font.family: "IBM Plex Mono"
                            font.pixelSize: root.scaled(10)
                            font.bold: true
                        }

                        Label {
                            Layout.fillWidth: true
                            text: qsTr("Scan from the notesmex Android app, or enter a server address and 6-character code below (valid 5 min).")
                            color: root.textColor
                            wrapMode: Text.Wrap
                            font.family: "IBM Plex Mono"
                            font.pixelSize: root.scaled(11)
                        }

                        Rectangle {
                            Layout.fillWidth: true
                            implicitHeight: root.scaled(40)
                            color: root.darkMode ? "#121212" : "#ffffff"
                            border.color: root.darkMode ? "#363636" : "#cccccc"
                            border.width: 1
                            radius: 0

                            Label {
                                anchors.centerIn: parent
                                text: (root.vault && root.vault.pairShortCode.length > 0)
                                    ? root.vault.pairShortCode
                                    : "------"
                                color: root.strongTextColor
                                font.family: "IBM Plex Mono"
                                font.pixelSize: root.scaled(18)
                                font.bold: true
                                font.letterSpacing: 3
                            }
                        }

                        ColumnLayout {
                            Layout.fillWidth: true
                            spacing: 2
                            Repeater {
                                model: root.vault ? root.vault.syncUrls : []
                                Label {
                                    required property string modelData
                                    Layout.fillWidth: true
                                    text: modelData
                                    elide: Text.ElideRight
                                    color: root.accentColor
                                    font.family: "IBM Plex Mono"
                                    font.pixelSize: root.scaled(11)
                                }
                            }
                        }

                        RowLayout {
                            spacing: 8
                            SquareDialogButton {
                                objectName: "devicesRefreshQrButton"
                                text: qsTr("Refresh QR & Code")
                                darkMode: root.darkMode
                                textScale: root.textScale
                                activeColor: root.accentColor
                                activeLabelColor: root.accentLabelColor
                                onClicked: {
                                    if (root.vault)
                                        root.vault.generatePairQr();
                                }
                            }
                            SquareDialogButton {
                                objectName: "devicesSyncSettingsButton"
                                text: qsTr("Open sync settings")
                                darkMode: root.darkMode
                                textScale: root.textScale
                                activeColor: root.accentColor
                                activeLabelColor: root.accentLabelColor
                                onClicked: root.syncRequested()
                            }
                        }
                    }
                }
            }

            // ---- Device card + 8 tile slots ----
            Rectangle {
                objectName: "devicesCard"
                visible: root.sheet.length === 0 && !root.pairingView && root.currentDevice !== null
                Layout.fillWidth: true
                implicitHeight: cardCol.implicitHeight + 28
                color: root.darkMode ? "#141414" : "#ffffff"
                border.color: root.darkMode ? "#2f2f2f" : "#d8d8d8"
                border.width: 1
                radius: 0

                ColumnLayout {
                    id: cardCol
                    anchors.left: parent.left
                    anchors.right: parent.right
                    anchors.top: parent.top
                    anchors.margins: 14
                    spacing: 10

                    RowLayout {
                        Layout.fillWidth: true
                        spacing: 8

                        Rectangle {
                            implicitWidth: root.scaled(8)
                            implicitHeight: root.scaled(8)
                            color: root.deviceOnline ? root.onlineColor : root.mutedColor
                            radius: 0
                        }

                        Label {
                            objectName: "devicesDeviceName"
                            Layout.fillWidth: true
                            text: root.currentDevice ? (root.currentDevice.name || qsTr("Unknown")) : ""
                            color: root.strongTextColor
                            elide: Text.ElideRight
                            font.family: "IBM Plex Mono"
                            font.pixelSize: root.scaled(13)
                            font.bold: true
                        }

                        Rectangle {
                            visible: root.batteryKnown
                            implicitWidth: batteryLabel.implicitWidth + 12
                            implicitHeight: root.scaled(22)
                            color: "transparent"
                            border.color: root.darkMode ? "#424242" : "#c4c4c4"
                            border.width: 1
                            radius: 0

                            Label {
                                id: batteryLabel
                                anchors.centerIn: parent
                                text: root.batteryKnown
                                    ? qsTr("%1%").arg(root.currentDevice.battery.level)
                                        + (root.currentDevice.battery.charging ? " \u26a1" : "")
                                    : ""
                                color: root.textColor
                                font.family: "IBM Plex Mono"
                                font.pixelSize: root.scaled(10)
                            }
                        }
                    }

                    Label {
                        Layout.fillWidth: true
                        text: root.formatLastSeen(root.currentDevice)
                            + (root.notificationCount(root.currentDevice) > 0
                                ? " \u00b7 " + qsTr("%1 notifications").arg(root.notificationCount(root.currentDevice))
                                : "")
                        color: root.mutedColor
                        elide: Text.ElideRight
                        font.family: "IBM Plex Mono"
                        font.pixelSize: root.scaled(10)
                    }

                    GridLayout {
                        objectName: "devicesTileGrid"
                        Layout.fillWidth: true
                        columns: 4
                        rowSpacing: 10
                        columnSpacing: 10

                        Repeater {
                            model: root.visibleTiles.length

                            Rectangle {
                                id: tileCell
                                required property int index
                                readonly property var tileData: root.visibleTiles[index]
                                objectName: "devicesTile_" + tileData.id
                                Layout.fillWidth: true
                                Layout.preferredHeight: root.scaled(64)
                                color: tileMouse.containsMouse
                                    ? (root.darkMode ? "#222222" : "#ededed")
                                    : "transparent"
                                border.color: activeFocus || tileMouse.containsMouse
                                    ? root.accentColor
                                    : (root.darkMode ? "#333333" : "#d8d8d8")
                                border.width: 1
                                radius: 0
                                focus: true
                                activeFocusOnTab: true

                                Keys.onReturnPressed: root.handleTile(tileCell.tileData.id)
                                Keys.onEnterPressed: root.handleTile(tileCell.tileData.id)
                                Keys.onSpacePressed: root.handleTile(tileCell.tileData.id)

                                Loader {
                                    anchors.fill: parent
                                    anchors.margins: 1
                                    source: tileCell.tileData.source
                                    onLoaded: {
                                        item.link = Qt.binding(function() { return root.link; });
                                        item.device = Qt.binding(function() { return root.currentDevice; });
                                        item.dialog = root;
                                        item.sheetMode = false;
                                    }
                                }

                                MouseArea {
                                    id: tileMouse
                                    anchors.fill: parent
                                    hoverEnabled: true
                                    cursorShape: Qt.PointingHandCursor
                                    onClicked: {
                                        tileCell.forceActiveFocus();
                                        root.handleTile(tileCell.tileData.id);
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    footer: Item {
        LayoutMirroring.enabled: Qt.application.layoutDirection === Qt.RightToLeft
        LayoutMirroring.childrenInherit: true
        implicitHeight: closeBtn.implicitHeight + 28

        Rectangle {
            anchors.left: parent.left
            anchors.right: parent.right
            anchors.top: parent.top
            height: 1
            color: root.darkMode ? "#2a2a2a" : "#e2e2e2"
        }

        SquareDialogButton {
            objectName: "devicesAddButton"
            anchors.left: parent.left
            anchors.verticalCenter: parent.verticalCenter
            anchors.leftMargin: 24
            visible: root.sheet.length === 0 && !root.pairingView && root.currentDevice !== null
            text: qsTr("Add device")
            darkMode: root.darkMode
            textScale: root.textScale
            activeColor: root.accentColor
            activeLabelColor: root.accentLabelColor
            onClicked: {
                root.pairingView = true;
                if (root.vault)
                    root.vault.generatePairQr();
            }
        }

        SquareDialogButton {
            id: closeBtn
            objectName: "devicesCloseButton"
            anchors.right: parent.right
            anchors.verticalCenter: parent.verticalCenter
            anchors.rightMargin: 24
            text: qsTr("Close")
            primary: true
            darkMode: root.darkMode
            textScale: root.textScale
            activeColor: root.accentColor
            activeLabelColor: root.accentLabelColor
            onClicked: root.close()
        }
    }
}
