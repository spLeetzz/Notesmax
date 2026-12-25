import QtQuick
import QtQuick.Controls
import QtQuick.Layouts
import QtQuick.Dialogs
import notesmex.files 1.0

// KDE-style file transfer tile: send a file from this PC to the paired phone
// through the daemon's loopback /local/files route, and list files the phone
// has just sent to this PC.
Rectangle {
    id: feature
    property var link: null
    property var device: null
    property var dialog: null
    property bool sheetMode: false
    property string sheetTitle: qsTr("Send file")
    signal activated()
    signal sheetClosed()

    readonly property bool dark: dialog ? dialog.darkMode : true
    readonly property color accent: dialog ? dialog.accentColor : "#428bca"
    readonly property color accentLabel: dialog ? dialog.accentLabelColor : "#ffffff"
    readonly property color strongText: dialog ? dialog.strongTextColor : "#eeeeee"
    readonly property color mutedText: dialog ? dialog.mutedColor : "#909191"
    readonly property color bodyText: dialog ? dialog.textColor : "#d0d0d0"
    readonly property color panelColor: dark ? "#141414" : "#ffffff"
    readonly property color rowBorder: dark ? "#2d2d2d" : "#dcdcdc"
    readonly property color failureColor: dark ? "#e57373" : "#c62828"
    readonly property color successColor: dark ? "#81c784" : "#2e7d32"
    property string lastStatus: ""

    function scaled(px) { return dialog ? dialog.scaled(px) : px }

    function deviceName() {
        return (device && device.name) ? device.name : qsTr("phone");
    }

    function humanSize(bytes) {
        if (!bytes || bytes <= 0)
            return "0 B";
        if (bytes < 1024)
            return bytes + " B";
        if (bytes < 1024 * 1024)
            return (bytes / 1024).toFixed(1) + " KB";
        if (bytes < 1024 * 1024 * 1024)
            return (bytes / (1024 * 1024)).toFixed(1) + " MB";
        return (bytes / (1024 * 1024 * 1024)).toFixed(1) + " GB";
    }

    function uploadRowIndex(id) {
        for (var i = 0; i < uploadsModel.count; ++i) {
            if (uploadsModel.get(i).uploadId === id)
                return i;
        }
        return -1;
    }

    function openFileDialog() {
        sendDialog.open();
    }

    // Uploads the file at fileUrl (a file:// QUrl or plain path) to the
    // phone; returns the upload id ("" when the file could not be read).
    function uploadUrl(fileUrl) {
        var url = (fileUrl && fileUrl.toString) ? fileUrl.toString() : String(fileUrl || "");
        if (url.length === 0)
            return "";
        if (!fileUploader) {
            lastStatus = qsTr("File transfer is unavailable.");
            return "";
        }
        var vaultDir = (link && link.vaultDir) ? link.vaultDir : "";
        if (vaultDir.length === 0 && typeof backend !== "undefined" && backend && backend.vault)
            vaultDir = backend.vault.vaultDir;
        var port = (link && link.daemonPort) ? link.daemonPort : 47821;
        var deviceId = device ? (device.id || "") : "";
        var slash = url.lastIndexOf("/");
        var name = decodeURIComponent(slash >= 0 ? url.substring(slash + 1) : url);
        var id = fileUploader.upload(fileUrl, vaultDir, port, deviceId);
        if (!id) {
            lastStatus = qsTr("Could not read %1").arg(name);
            return "";
        }
        uploadsModel.insert(0, {
            uploadId: id,
            name: name,
            sent: 0,
            total: 0,
            state: "uploading",
            message: qsTr("Sending\u2026")
        });
        return id;
    }

    function folderUrlFor(path) {
        var slash = path.lastIndexOf("/");
        var folder = slash > 0 ? path.substring(0, slash) : path;
        return folder.indexOf("file://") === 0 ? folder : "file://" + folder;
    }

    function updateUpload(id, sent, total, state, message) {
        var index = uploadRowIndex(id);
        if (index < 0)
            return;
        if (total > 0)
            uploadsModel.setProperty(index, "total", total);
        if (sent >= 0)
            uploadsModel.setProperty(index, "sent", sent);
        if (state.length > 0)
            uploadsModel.setProperty(index, "state", state);
        if (message.length >= 0)
            uploadsModel.setProperty(index, "message", message);
    }

    anchors.fill: parent
    color: "transparent"
    border.width: 0
    radius: 0

    // ---- Tile face ----
    RowLayout {
        visible: !feature.sheetMode
        anchors.fill: parent
        anchors.leftMargin: feature.scaled(10)
        anchors.rightMargin: feature.scaled(10)
        spacing: feature.scaled(10)

        Label {
            text: "\u{1f4ce}"
            color: feature.accent
            font.family: "IBM Plex Mono"
            font.pixelSize: feature.scaled(18)
        }

        ColumnLayout {
            Layout.fillWidth: true
            spacing: 0

            Label {
                Layout.fillWidth: true
                text: qsTr("Send file")
                color: feature.strongText
                elide: Text.ElideRight
                font.family: "IBM Plex Mono"
                font.pixelSize: feature.scaled(12)
                font.bold: true
            }

            Label {
                Layout.fillWidth: true
                text: qsTr("Phone \u2194 PC")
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
        spacing: feature.scaled(10)

        RowLayout {
            Layout.fillWidth: true
            spacing: feature.scaled(10)

            Label {
                Layout.fillWidth: true
                text: qsTr("Send a file to the phone. Files it sends back land in your Downloads folder.")
                color: feature.mutedText
                wrapMode: Text.Wrap
                font.family: "IBM Plex Mono"
                font.pixelSize: feature.scaled(11)
            }

            Rectangle {
                objectName: "devicesFilesSendButton"
                implicitWidth: sendLabel.implicitWidth + 32
                implicitHeight: feature.scaled(32)
                color: sendMouse.containsMouse
                    ? Qt.lighter(feature.accent, 1.1) : feature.accent
                border.color: Qt.darker(feature.accent, 1.1)
                border.width: 1
                radius: 0
                opacity: (feature.link && feature.link.connected) ? 1 : 0.5

                Label {
                    id: sendLabel
                    anchors.centerIn: parent
                    text: qsTr("Send file")
                    color: feature.accentLabel
                    font.family: "IBM Plex Mono"
                    font.pixelSize: feature.scaled(12)
                }

                MouseArea {
                    id: sendMouse
                    anchors.fill: parent
                    hoverEnabled: true
                    cursorShape: Qt.PointingHandCursor
                    onClicked: feature.openFileDialog()
                }
            }
        }

        Label {
            objectName: "devicesFilesResult"
            Layout.fillWidth: true
            visible: text.length > 0
            text: feature.lastStatus
            color: feature.lastStatus.indexOf(qsTr("Could not")) === 0
                || feature.lastStatus.indexOf(qsTr("rejected")) >= 0
                ? feature.failureColor : feature.mutedText
            wrapMode: Text.Wrap
            font.family: "IBM Plex Mono"
            font.pixelSize: feature.scaled(10)
        }

        Flickable {
            id: listFlick
            Layout.fillWidth: true
            Layout.fillHeight: true
            clip: true
            contentWidth: width
            contentHeight: listCol.implicitHeight
            boundsBehavior: Flickable.StopAtBounds

            ColumnLayout {
                id: listCol
                width: listFlick.width
                spacing: feature.scaled(6)

                Label {
                    visible: uploadsModel.count > 0
                    text: qsTr("UPLOADS")
                    color: feature.mutedText
                    font.family: "IBM Plex Mono"
                    font.pixelSize: feature.scaled(10)
                    font.bold: true
                }

                Repeater {
                    model: ListModel { id: uploadsModel }

                    Rectangle {
                        id: uploadRow
                        objectName: "devicesFilesUploadRow"
                        required property string name
                        required property int sent
                        required property int total
                        required property string state
                        required property string message
                        Layout.fillWidth: true
                        implicitHeight: uploadCol.implicitHeight + 12
                        color: feature.panelColor
                        border.color: feature.rowBorder
                        border.width: 1
                        radius: 0

                        ColumnLayout {
                            id: uploadCol
                            anchors.left: parent.left
                            anchors.right: parent.right
                            anchors.verticalCenter: parent.verticalCenter
                            anchors.leftMargin: 10
                            anchors.rightMargin: 10
                            spacing: 4

                            RowLayout {
                                Layout.fillWidth: true
                                spacing: 8

                                Label {
                                    Layout.fillWidth: true
                                    text: uploadRow.name
                                    color: feature.strongText
                                    elide: Text.ElideMiddle
                                    font.family: "IBM Plex Mono"
                                    font.pixelSize: feature.scaled(11)
                                }

                                Label {
                                    text: uploadRow.state === "failed"
                                        ? qsTr("Failed") : uploadRow.state === "done"
                                            ? qsTr("Sent") : qsTr("Sending\u2026")
                                    color: uploadRow.state === "failed"
                                        ? feature.failureColor
                                        : uploadRow.state === "done"
                                            ? feature.successColor : feature.mutedText
                                    font.family: "IBM Plex Mono"
                                    font.pixelSize: feature.scaled(10)
                                }
                            }

                            Rectangle {
                                Layout.fillWidth: true
                                implicitHeight: feature.scaled(4)
                                color: feature.dark ? "#262626" : "#e4e4e4"

                                readonly property real fraction: {
                                    if (uploadRow.state === "done")
                                        return 1;
                                    if (uploadRow.total > 0)
                                        return Math.max(0, Math.min(1, uploadRow.sent / uploadRow.total));
                                    return uploadRow.state === "uploading" ? 0.05 : 0;
                                }

                                Rectangle {
                                    width: parent.width * parent.fraction
                                    height: parent.height
                                    color: uploadRow.state === "failed" ? feature.failureColor : feature.accent
                                }
                            }

                            Label {
                                Layout.fillWidth: true
                                visible: text.length > 0
                                text: uploadRow.message
                                color: uploadRow.state === "failed" ? feature.failureColor : feature.mutedText
                                wrapMode: Text.Wrap
                                font.family: "IBM Plex Mono"
                                font.pixelSize: feature.scaled(9)
                            }
                        }
                    }
                }

                Label {
                    visible: receivedModel.count > 0
                    Layout.topMargin: 4
                    text: qsTr("RECEIVED FROM PHONE")
                    color: feature.mutedText
                    font.family: "IBM Plex Mono"
                    font.pixelSize: feature.scaled(10)
                    font.bold: true
                }

                Repeater {
                    model: ListModel { id: receivedModel }

                    Rectangle {
                        id: receivedRow
                        objectName: "devicesFilesReceivedRow"
                        required property string name
                        required property string path
                        Layout.fillWidth: true
                        implicitHeight: receivedCol.implicitHeight + 12
                        color: feature.panelColor
                        border.color: feature.rowBorder
                        border.width: 1
                        radius: 0

                        ColumnLayout {
                            id: receivedCol
                            anchors.left: parent.left
                            anchors.right: parent.right
                            anchors.verticalCenter: parent.verticalCenter
                            anchors.leftMargin: 10
                            anchors.rightMargin: 10
                            spacing: 2

                            Label {
                                Layout.fillWidth: true
                                text: receivedRow.name
                                color: feature.strongText
                                elide: Text.ElideMiddle
                                font.family: "IBM Plex Mono"
                                font.pixelSize: feature.scaled(11)
                            }

                            Label {
                                objectName: "devicesFilesReceivedPath"
                                Layout.fillWidth: true
                                text: receivedRow.path
                                color: feature.mutedText
                                elide: Text.ElideMiddle
                                font.family: "IBM Plex Mono"
                                font.pixelSize: feature.scaled(9)
                            }
                        }

                        MouseArea {
                            anchors.fill: parent
                            cursorShape: Qt.PointingHandCursor
                            onClicked: Qt.openUrlExternally(feature.folderUrlFor(receivedRow.path))
                        }
                    }
                }
            }
        }
    }

    FileDialog {
        id: sendDialog
        objectName: "devicesFilesDialog"
        title: qsTr("Send file to %1").arg(feature.deviceName())
        fileMode: FileDialog.OpenFile
        onAccepted: feature.uploadUrl(selectedFile)
    }

    FileUploader {
        id: fileUploader
        onUploadStarted: function(id, name, totalBytes) {
            feature.updateUpload(id, 0, totalBytes, "", "");
        }
        onUploadProgress: function(id, sentBytes, totalBytes) {
            feature.updateUpload(id, sentBytes, totalBytes, "", "");
        }
        onUploadFinished: function(id, ok, status, error) {
            var index = feature.uploadRowIndex(id);
            var name = index >= 0 ? uploadsModel.get(index).name : "";
            var total = index >= 0 ? uploadsModel.get(index).total : 0;
            if (ok) {
                feature.updateUpload(id, Math.max(total, 1), total, "done", "");
                feature.lastStatus = qsTr("%1 sent to %2").arg(name).arg(feature.deviceName());
                if (feature.dialog)
                    feature.dialog.toast(feature.lastStatus, "", "");
            } else {
                var detail = (error && error.length > 0) ? error : qsTr("Upload failed.");
                feature.updateUpload(id, -1, -1, "failed", detail);
                feature.lastStatus = detail;
                if (feature.dialog)
                    feature.dialog.toast(detail, "", "");
            }
        }
    }

    Connections {
        target: feature.link
        function onFileReceived(from, data) {
            if (!data || !data.path)
                return;
            receivedModel.insert(0, {
                name: data.name || String(data.path),
                path: String(data.path)
            });
        }
    }

    MouseArea {
        visible: !feature.sheetMode
        anchors.fill: parent
        cursorShape: Qt.PointingHandCursor
        onClicked: feature.activated()
    }
}
