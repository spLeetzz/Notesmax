import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

Dialog {
    id: root
    objectName: "syncDialog"

    property var vault
    property bool darkMode: true
    property color pageColor: darkMode ? "#101010" : "#f4f4f4"
    property color panelColor: darkMode ? "#1d1d1d" : "#f0f0f0"
    property color textColor: darkMode ? "#d0d0d0" : "#42464c"
    property color strongTextColor: darkMode ? "#eeeeee" : "#222324"
    property color mutedColor: darkMode ? "#909191" : "#777a7f"
    property color activeButtonColor: "#428bca"
    property color activeButtonLabelColor: "#ffffff"
    property real textScale: 1
    property int containerWidth: 1280
    property int containerHeight: 820
    property string armedRevokeId: ""

    function scaled(px) {
        return Math.max(1, Math.round(px * textScale));
    }

    function disarmRevoke() {
        armedRevokeId = "";
        revokeArmTimer.stop();
    }

    Timer {
        id: revokeArmTimer
        interval: 4000
        onTriggered: root.armedRevokeId = ""
    }

    title: qsTr("Phone Sync & Pairing")
    modal: true
    focus: true
    closePolicy: Popup.CloseOnEscape | Popup.CloseOnPressOutside
    implicitWidth: Math.round(580 * textScale)
    implicitHeight: Math.round(660 * textScale)
    width: Math.max(0, Math.min(implicitWidth, containerWidth - 32))
    height: Math.max(0, Math.min(implicitHeight, containerHeight - 32))
    x: Math.round((containerWidth - width) / 2)
    y: Math.round((containerHeight - height) / 2)
    padding: 0

    onAboutToShow: {
        disarmRevoke();
        if (vault) {
            vault.refreshSyncStatus();
            vault.generatePairQr();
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

            Label {
                Layout.fillWidth: true
                text: root.title
                color: root.strongTextColor
                font.family: "IBM Plex Mono"
                font.pixelSize: root.scaled(15)
                font.bold: true
            }

            Rectangle {
                implicitWidth: statusPillLabel.implicitWidth + 16
                implicitHeight: root.scaled(24)
                color: (root.vault && root.vault.syncOnline)
                    ? (root.darkMode ? "#1f3322" : "#e3f3e6")
                    : "transparent"
                border.color: (root.vault && root.vault.syncOnline)
                    ? "#4caf50"
                    : (root.darkMode ? "#424242" : "#c4c4c4")
                border.width: 1

                Label {
                    id: statusPillLabel
                    anchors.centerIn: parent
                    text: (root.vault && root.vault.syncOnline)
                        ? qsTr("Sync Running")
                        : qsTr("Daemon Offline")
                    color: (root.vault && root.vault.syncOnline) ? "#4caf50" : root.mutedColor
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
                visible: root.vault && root.vault.syncError.length > 0
                text: root.vault ? root.vault.syncError : ""
                color: root.darkMode ? "#e57373" : "#c62828"
                wrapMode: Text.Wrap
                font.family: "IBM Plex Mono"
                font.pixelSize: root.scaled(11)
            }

            // QR + manual LAN code side-by-side
            RowLayout {
                Layout.fillWidth: true
                spacing: 18

                Rectangle {
                    implicitWidth: root.scaled(192)
                    implicitHeight: root.scaled(192)
                    color: "#ffffff"
                    border.color: root.darkMode ? "#343434" : "#d0d0d0"
                    border.width: 1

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
                        text: qsTr("Scan from Notesmax Android, or enter a server address and 6-character code below (valid 5 min).")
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
                                color: root.activeButtonColor
                                font.family: "IBM Plex Mono"
                                font.pixelSize: root.scaled(11)
                            }
                        }
                    }

                    SquareDialogButton {
                        text: qsTr("Refresh QR & Code")
                        darkMode: root.darkMode
                        textScale: root.textScale
                        activeColor: root.activeButtonColor
                        activeLabelColor: root.activeButtonLabelColor
                        labelColor: root.strongTextColor
                        onClicked: {
                            root.disarmRevoke();
                            if (root.vault)
                                root.vault.generatePairQr();
                        }
                    }
                }
            }

            // Share AI toggle + Vault path
            Rectangle {
                Layout.fillWidth: true
                height: 1
                color: root.darkMode ? "#2a2a2a" : "#e2e2e2"
            }

            RowLayout {
                Layout.fillWidth: true
                spacing: 12

                ColumnLayout {
                    Layout.fillWidth: true
                    spacing: 2
                    Label {
                        text: qsTr("VAULT FOLDER")
                        color: root.mutedColor
                        font.family: "IBM Plex Mono"
                        font.pixelSize: root.scaled(10)
                        font.bold: true
                    }
                    Label {
                        Layout.fillWidth: true
                        text: root.vault ? root.vault.vaultDir : ""
                        elide: Text.ElideMiddle
                        color: root.textColor
                        font.family: "IBM Plex Mono"
                        font.pixelSize: root.scaled(11)
                    }
                }

                Rectangle {
                    implicitWidth: shareAiLabel.implicitWidth + 16
                    implicitHeight: root.scaled(26)
                    color: (root.vault && root.vault.shareAiOnPair)
                        ? root.activeButtonColor
                        : "transparent"
                    border.color: (root.vault && root.vault.shareAiOnPair)
                        ? root.activeButtonColor
                        : (root.darkMode ? "#424242" : "#c4c4c4")
                    border.width: 1

                    Label {
                        id: shareAiLabel
                        anchors.centerIn: parent
                        text: (root.vault && root.vault.shareAiOnPair)
                            ? qsTr("Share AI Key: On")
                            : qsTr("Share AI Key: Off")
                        color: (root.vault && root.vault.shareAiOnPair)
                            ? root.activeButtonLabelColor
                            : root.mutedColor
                        font.family: "IBM Plex Mono"
                        font.pixelSize: root.scaled(10)
                    }

                    MouseArea {
                        anchors.fill: parent
                        cursorShape: Qt.PointingHandCursor
                        onClicked: {
                            root.disarmRevoke();
                            if (root.vault)
                                root.vault.setShareAiOnPair(!root.vault.shareAiOnPair);
                        }
                    }
                }
            }

            // Paired devices
            ColumnLayout {
                Layout.fillWidth: true
                spacing: 6

                Label {
                    text: qsTr("PAIRED DEVICES")
                    color: root.mutedColor
                    font.family: "IBM Plex Mono"
                    font.pixelSize: root.scaled(10)
                    font.bold: true
                }

                Label {
                    visible: !root.vault || root.vault.pairedDevices.length === 0
                    text: qsTr("No phones paired yet.")
                    color: root.mutedColor
                    font.family: "IBM Plex Mono"
                    font.pixelSize: root.scaled(11)
                }

                Repeater {
                    model: root.vault ? root.vault.pairedDevices : []

                    Rectangle {
                        id: devRow
                        required property var modelData
                        readonly property bool revokeArmed: root.armedRevokeId === modelData.id
                        Layout.fillWidth: true
                        implicitHeight: root.scaled(34)
                        color: root.darkMode ? "#121212" : "#ffffff"
                        border.color: root.darkMode ? "#2d2d2d" : "#dcdcdc"
                        border.width: 1

                        RowLayout {
                            anchors.fill: parent
                            anchors.leftMargin: 10
                            anchors.rightMargin: 8
                            spacing: 8

                            Label {
                                Layout.fillWidth: true
                                text: devRow.modelData.name
                                color: root.strongTextColor
                                elide: Text.ElideRight
                                font.family: "IBM Plex Mono"
                                font.pixelSize: root.scaled(12)
                            }

                            Label {
                                text: devRow.revokeArmed ? qsTr("Click again to revoke") : qsTr("Revoke")
                                color: root.darkMode ? "#e57373" : "#c62828"
                                font.family: "IBM Plex Mono"
                                font.pixelSize: root.scaled(11)
                                font.bold: devRow.revokeArmed

                                MouseArea {
                                    anchors.fill: parent
                                    cursorShape: Qt.PointingHandCursor
                                    onClicked: {
                                        if (!devRow.revokeArmed) {
                                            root.armedRevokeId = devRow.modelData.id;
                                            revokeArmTimer.restart();
                                            return;
                                        }
                                        root.disarmRevoke();
                                        if (root.vault)
                                            root.vault.revokeDevice(devRow.modelData.id);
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
            anchors.left: parent.left
            anchors.verticalCenter: parent.verticalCenter
            anchors.leftMargin: 24
            visible: root.vault && root.vault.pairedDevices.length > 0
            text: root.armedRevokeId === "__all__"
                ? qsTr("Click again to revoke all") : qsTr("Revoke all devices")
            darkMode: root.darkMode
            textScale: root.textScale
            activeColor: root.activeButtonColor
            activeLabelColor: root.activeButtonLabelColor
            onClicked: {
                if (root.armedRevokeId !== "__all__") {
                    root.armedRevokeId = "__all__";
                    revokeArmTimer.restart();
                    return;
                }
                root.disarmRevoke();
                if (root.vault)
                    root.vault.revokeAllDevices();
            }
        }

        SquareDialogButton {
            id: closeBtn
            anchors.right: parent.right
            anchors.verticalCenter: parent.verticalCenter
            anchors.rightMargin: 24
            text: qsTr("Close")
            primary: true
            darkMode: root.darkMode
            textScale: root.textScale
            activeColor: root.activeButtonColor
            activeLabelColor: root.activeButtonLabelColor
            onClicked: root.close()
        }
    }
}
