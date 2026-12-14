import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

Dialog {
    id: root
    objectName: "aiSettingsDialog"

    property var ai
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

    property bool draftEnabled: true
    property bool draftMouseFlickAccept: true
    property int draftContextTokens: 400
    property string draftReasoningMode: "auto"
    readonly property var reasoningModes: ["auto", "none", "minimal", "low", "medium", "high", "xhigh"]
    property string draftBaseUrl: ""
    property string draftApiKey: ""
    property string draftModel: ""
    property bool showApiKey: false

    signal controlsRequested()

    readonly property var filteredModels: {
        var models = ai ? ai.availableModels : [];
        var query = modelFilterField.text.trim().toLocaleLowerCase();
        if (query.length === 0)
            return models;
        return models.filter(function(id) {
            return id.toLocaleLowerCase().indexOf(query) !== -1;
        });
    }

    function scaledSize(pixels) {
        return Math.max(1, Math.round(pixels * textScale));
    }

    function saveAndClose() {
        if (ai) {
            var chosenModel = modelInput.text.trim();
            ai.mouseFlickAccept = draftMouseFlickAccept;
            ai.contextTokens = draftContextTokens;
            ai.reasoningMode = draftReasoningMode;
            ai.configure(draftEnabled, baseUrlInput.text.trim(),
                         apiKeyInput.text.trim(), chosenModel);
        }
        root.close();
    }

    function requestModels() {
        if (ai)
            ai.fetchModels(baseUrlInput.text.trim(), apiKeyInput.text.trim(), true);
    }

    title: qsTr("AI Autocomplete")
    modal: true
    focus: true
    closePolicy: Popup.CloseOnEscape
    implicitWidth: Math.round(640 * textScale)
    implicitHeight: Math.round(720 * textScale)
    width: Math.max(0, Math.min(implicitWidth, containerWidth - 32))
    height: Math.max(0, Math.min(implicitHeight, containerHeight - 32))
    x: Math.round((containerWidth - width) / 2)
    y: Math.round((containerHeight - height) / 2)
    padding: 0

    onAboutToShow: {
        if (ai) {
            draftEnabled = ai.enabled;
            draftMouseFlickAccept = ai.mouseFlickAccept;
            draftContextTokens = ai.contextTokens;
            draftReasoningMode = ai.reasoningMode;
            draftBaseUrl = ai.baseUrl;
            draftApiKey = ai.apiKey;
            draftModel = ai.model;
            baseUrlInput.text = ai.baseUrl;
            apiKeyInput.text = ai.apiKey;
            modelInput.text = ai.model;
        }
        modelFilterField.text = "";
        showApiKey = false;
    }

    onOpened: {
        if (apiKeyInput.text.length === 0)
            apiKeyInput.forceActiveFocus();
        else if (modelInput.text.length === 0)
            modelFilterField.forceActiveFocus();
        else
            saveButton.forceActiveFocus();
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
        objectName: "aiDialogHeader"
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
            spacing: 12

            Label {
                Layout.fillWidth: true
                text: root.title
                color: root.strongTextColor
                font.family: "IBM Plex Mono"
                font.pixelSize: root.scaledSize(15)
                font.bold: true
            }

            Rectangle {
                id: mouseFlickToggle
                objectName: "aiMouseFlickToggle"
                implicitWidth: mouseFlickLabel.implicitWidth + 18
                implicitHeight: root.scaledSize(26)
                color: root.draftMouseFlickAccept
                    ? (root.darkMode ? "#262626" : "#e8e8e8")
                    : "transparent"
                border.color: root.draftMouseFlickAccept
                    ? root.activeButtonColor
                    : (root.darkMode ? "#424242" : "#c4c4c4")
                border.width: 1

                Label {
                    id: mouseFlickLabel
                    anchors.centerIn: parent
                    text: root.draftMouseFlickAccept
                        ? qsTr("Mouse → On")
                        : qsTr("Mouse → Off")
                    color: root.draftMouseFlickAccept ? root.strongTextColor : root.mutedColor
                    font.family: "IBM Plex Mono"
                    font.pixelSize: root.scaledSize(11)
                }

                MouseArea {
                    anchors.fill: parent
                    cursorShape: Qt.PointingHandCursor
                    onClicked: root.draftMouseFlickAccept = !root.draftMouseFlickAccept
                }
            }

            Rectangle {
                id: enabledToggle
                objectName: "aiEnabledToggle"
                implicitWidth: toggleLabel.implicitWidth + 20
                implicitHeight: root.scaledSize(26)
                color: root.draftEnabled ? root.activeButtonColor : "transparent"
                border.color: root.draftEnabled
                    ? root.activeButtonColor
                    : (root.darkMode ? "#424242" : "#c4c4c4")
                border.width: 1

                Label {
                    id: toggleLabel
                    anchors.centerIn: parent
                    text: root.draftEnabled ? qsTr("Enabled") : qsTr("Paused")
                    color: root.draftEnabled ? root.activeButtonLabelColor : root.mutedColor
                    font.family: "IBM Plex Mono"
                    font.pixelSize: root.scaledSize(11)
                    font.bold: root.draftEnabled
                }

                MouseArea {
                    anchors.fill: parent
                    cursorShape: Qt.PointingHandCursor
                    onClicked: root.draftEnabled = !root.draftEnabled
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
        objectName: "aiDialogContent"
        clip: true
        contentWidth: width
        contentHeight: bodyCol.height + 30
        boundsBehavior: Flickable.StopAtBounds
        ScrollBar.vertical: ScrollBar { policy: ScrollBar.AsNeeded }

        ColumnLayout {
            id: bodyCol
            width: parent.width - 48
            x: 24
            y: 16
            // No height binding to the Flickable: the dialog's own height
            // derives from contentHeight, so parent.height here loops.
            // The column takes its implicit height and the Flickable
            // scrolls when that exceeds the dialog.
            LayoutMirroring.enabled: Qt.application.layoutDirection === Qt.RightToLeft
            LayoutMirroring.childrenInherit: true
            spacing: 12

            // Provider presets
            ColumnLayout {
                Layout.fillWidth: true
                spacing: 6

                Label {
                    text: qsTr("PROVIDER BASE")
                    color: root.mutedColor
                    font.family: "IBM Plex Mono"
                    font.pixelSize: root.scaledSize(10)
                    font.bold: true
                }

                Flow {
                    Layout.fillWidth: true
                    spacing: 6

                    Repeater {
                        model: root.ai ? root.ai.baseUrlPresets : []

                        Rectangle {
                            id: presetChip
                            required property var modelData
                            readonly property bool selected: baseUrlInput.text.trim().replace(/\/+$/, "")
                                === modelData.url

                            width: chipText.implicitWidth + 16
                            height: root.scaledSize(24)
                            color: selected
                                ? root.activeButtonColor
                                : (chipMouse.containsMouse
                                    ? (root.darkMode ? "#282828" : "#ececec")
                                    : (root.darkMode ? "#202020" : "#f3f3f3"))
                            border.color: selected
                                ? root.activeButtonColor
                                : (root.darkMode ? "#363636" : "#d4d4d4")
                            border.width: 1

                            Label {
                                id: chipText
                                anchors.centerIn: parent
                                text: presetChip.modelData.name
                                color: presetChip.selected ? root.activeButtonLabelColor : root.textColor
                                font.family: "IBM Plex Mono"
                                font.pixelSize: root.scaledSize(11)
                            }

                            MouseArea {
                                id: chipMouse
                                anchors.fill: parent
                                hoverEnabled: true
                                cursorShape: Qt.PointingHandCursor
                                onClicked: {
                                    baseUrlInput.text = presetChip.modelData.url;
                                }
                            }
                        }
                    }
                }

                Rectangle {
                    Layout.fillWidth: true
                    implicitHeight: root.scaledSize(34)
                    color: root.darkMode ? "#121212" : "#ffffff"
                    border.color: baseUrlInput.activeFocus
                        ? root.activeButtonColor
                        : (root.darkMode ? "#363636" : "#cccccc")
                    border.width: 1

                    TextInput {
                        id: baseUrlInput
                        objectName: "aiBaseUrlInput"
                        anchors.fill: parent
                        anchors.leftMargin: 10
                        anchors.rightMargin: 10
                        verticalAlignment: TextInput.AlignVCenter
                        color: root.strongTextColor
                        selectionColor: root.activeButtonColor
                        selectedTextColor: root.activeButtonLabelColor
                        selectByMouse: true
                        clip: true
                        font.family: "IBM Plex Mono"
                        font.pixelSize: root.scaledSize(12)
                        Keys.onReturnPressed: root.requestModels()
                        Keys.onEnterPressed: root.requestModels()
                    }

                    Label {
                        anchors.left: baseUrlInput.left
                        anchors.verticalCenter: parent.verticalCenter
                        text: "https://api.openai.com/v1"
                        visible: baseUrlInput.text.length === 0
                        color: root.mutedColor
                        font: baseUrlInput.font
                    }
                }
            }

            // API Key
            ColumnLayout {
                Layout.fillWidth: true
                spacing: 6

                RowLayout {
                    Layout.fillWidth: true
                    Label {
                        text: qsTr("API KEY")
                        color: root.mutedColor
                        font.family: "IBM Plex Mono"
                        font.pixelSize: root.scaledSize(10)
                        font.bold: true
                    }
                    Item { Layout.fillWidth: true }
                    Label {
                        text: qsTr("Optional for Ollama / LM Studio")
                        color: root.mutedColor
                        opacity: 0.75
                        font.family: "IBM Plex Mono"
                        font.pixelSize: root.scaledSize(10)
                    }
                }

                Rectangle {
                    Layout.fillWidth: true
                    implicitHeight: root.scaledSize(34)
                    color: root.darkMode ? "#121212" : "#ffffff"
                    border.color: apiKeyInput.activeFocus
                        ? root.activeButtonColor
                        : (root.darkMode ? "#363636" : "#cccccc")
                    border.width: 1

                    TextInput {
                        id: apiKeyInput
                        objectName: "aiApiKeyInput"
                        anchors.left: parent.left
                        anchors.right: revealKeyButton.left
                        anchors.top: parent.top
                        anchors.bottom: parent.bottom
                        anchors.leftMargin: 10
                        anchors.rightMargin: 6
                        verticalAlignment: TextInput.AlignVCenter
                        echoMode: root.showApiKey ? TextInput.Normal : TextInput.Password
                        color: root.strongTextColor
                        selectionColor: root.activeButtonColor
                        selectedTextColor: root.activeButtonLabelColor
                        selectByMouse: true
                        clip: true
                        font.family: "IBM Plex Mono"
                        font.pixelSize: root.scaledSize(12)
                        Keys.onReturnPressed: root.requestModels()
                        Keys.onEnterPressed: root.requestModels()
                    }

                    Label {
                        anchors.left: apiKeyInput.left
                        anchors.verticalCenter: parent.verticalCenter
                        text: "sk-..."
                        visible: apiKeyInput.text.length === 0
                        color: root.mutedColor
                        font: apiKeyInput.font
                    }

                    Item {
                        id: revealKeyButton
                        anchors.right: parent.right
                        anchors.top: parent.top
                        anchors.bottom: parent.bottom
                        width: revealLabel.implicitWidth + 16

                        Label {
                            id: revealLabel
                            anchors.centerIn: parent
                            text: root.showApiKey ? qsTr("Hide") : qsTr("Show")
                            color: root.mutedColor
                            font.family: "IBM Plex Mono"
                            font.pixelSize: root.scaledSize(11)
                        }

                        MouseArea {
                            anchors.fill: parent
                            cursorShape: Qt.PointingHandCursor
                            onClicked: root.showApiKey = !root.showApiKey
                        }
                    }
                }
            }

            // Model selector + /models fetch
            ColumnLayout {
                Layout.fillWidth: true
                Layout.fillHeight: true
                spacing: 6

                RowLayout {
                    Layout.fillWidth: true
                    spacing: 8

                    Label {
                        text: qsTr("MODEL")
                        color: root.mutedColor
                        font.family: "IBM Plex Mono"
                        font.pixelSize: root.scaledSize(10)
                        font.bold: true
                    }

                    Label {
                        Layout.fillWidth: true
                        text: root.ai
                            ? (root.ai.fetchError.length > 0 ? root.ai.fetchError : root.ai.fetchStatus)
                            : ""
                        color: (root.ai && root.ai.fetchError.length > 0)
                            ? (root.darkMode ? "#e57373" : "#c62828")
                            : root.mutedColor
                        elide: Text.ElideRight
                        font.family: "IBM Plex Mono"
                        font.pixelSize: root.scaledSize(10)
                    }

                    SquareDialogButton {
                        id: fetchModelsButton
                        objectName: "aiFetchModelsButton"
                        text: (root.ai && root.ai.fetchingModels)
                            ? qsTr("Fetching...")
                            : qsTr("Fetch /models")
                        enabled: !(root.ai && root.ai.fetchingModels)
                        darkMode: root.darkMode
                        textScale: root.textScale
                        activeColor: root.activeButtonColor
                        activeLabelColor: root.activeButtonLabelColor
                        labelColor: root.strongTextColor
                        leftPadding: 10
                        rightPadding: 10
                        topPadding: 4
                        bottomPadding: 4
                        onClicked: root.requestModels()
                    }
                }

                // Selected / manual model input
                Rectangle {
                    Layout.fillWidth: true
                    implicitHeight: root.scaledSize(34)
                    color: root.darkMode ? "#121212" : "#ffffff"
                    border.color: modelInput.activeFocus
                        ? root.activeButtonColor
                        : (root.darkMode ? "#363636" : "#cccccc")
                    border.width: 1

                    TextInput {
                        id: modelInput
                        objectName: "aiModelInput"
                        anchors.fill: parent
                        anchors.leftMargin: 10
                        anchors.rightMargin: 10
                        verticalAlignment: TextInput.AlignVCenter
                        color: root.strongTextColor
                        selectionColor: root.activeButtonColor
                        selectedTextColor: root.activeButtonLabelColor
                        selectByMouse: true
                        clip: true
                        font.family: "IBM Plex Mono"
                        font.pixelSize: root.scaledSize(12)
                        Keys.onReturnPressed: root.saveAndClose()
                        Keys.onEnterPressed: root.saveAndClose()
                    }

                    Label {
                        anchors.left: modelInput.left
                        anchors.verticalCenter: parent.verticalCenter
                        text: qsTr("Select from list below or type model id...")
                        visible: modelInput.text.length === 0
                        color: root.mutedColor
                        font: modelInput.font
                    }
                }

                // Searchable /models list box
                Rectangle {
                    Layout.fillWidth: true
                    Layout.fillHeight: true
                    Layout.minimumHeight: root.scaledSize(120)
                    color: root.darkMode ? "#121212" : "#ffffff"
                    border.color: root.darkMode ? "#303030" : "#d4d4d4"
                    border.width: 1

                    ColumnLayout {
                        anchors.fill: parent
                        spacing: 0

                        Item {
                            Layout.fillWidth: true
                            implicitHeight: root.scaledSize(30)

                            TextInput {
                                id: modelFilterField
                                objectName: "aiModelFilterInput"
                                anchors.fill: parent
                                anchors.leftMargin: 10
                                anchors.rightMargin: 10
                                verticalAlignment: TextInput.AlignVCenter
                                color: root.textColor
                                selectByMouse: true
                                clip: true
                                font.family: "IBM Plex Mono"
                                font.pixelSize: root.scaledSize(11)
                                onTextChanged: modelListView.currentIndex = 0
                                Keys.onUpPressed: modelListView.decrementCurrentIndex()
                                Keys.onDownPressed: modelListView.incrementCurrentIndex()
                                Keys.onReturnPressed: {
                                    if (root.filteredModels.length > 0 && modelListView.currentIndex >= 0) {
                                        modelInput.text = root.filteredModels[modelListView.currentIndex];
                                    }
                                }
                            }

                            Label {
                                anchors.left: modelFilterField.left
                                anchors.verticalCenter: parent.verticalCenter
                                text: qsTr("Filter fetched models...")
                                visible: modelFilterField.text.length === 0
                                color: root.mutedColor
                                opacity: 0.75
                                font: modelFilterField.font
                            }
                        }

                        Rectangle {
                            Layout.fillWidth: true
                            height: 1
                            color: root.darkMode ? "#262626" : "#e6e6e6"
                        }

                        Item {
                            Layout.fillWidth: true
                            Layout.fillHeight: true

                            ListView {
                                id: modelListView
                                objectName: "aiModelList"
                                anchors.fill: parent
                                clip: true
                                model: root.filteredModels
                                boundsBehavior: Flickable.StopAtBounds
                                highlightMoveDuration: 0
                                ScrollBar.vertical: ScrollBar { policy: ScrollBar.AsNeeded }

                                delegate: ItemDelegate {
                                    id: modelRow
                                    required property string modelData
                                    required property int index
                                    readonly property bool isChosen: modelInput.text.trim() === modelData

                                    width: modelListView.width
                                    height: root.scaledSize(30)
                                    leftPadding: 10
                                    rightPadding: 10
                                    onClicked: {
                                        modelListView.currentIndex = index;
                                        modelInput.text = modelData;
                                    }
                                    onDoubleClicked: {
                                        modelListView.currentIndex = index;
                                        modelInput.text = modelData;
                                        root.saveAndClose();
                                    }

                                    background: Rectangle {
                                        color: root.activeButtonColor
                                        opacity: modelRow.isChosen ? 0.24
                                            : (modelRow.hovered || modelRow.ListView.isCurrentItem ? 0.12 : 0)
                                    }

                                    contentItem: RowLayout {
                                        spacing: 8
                                        Label {
                                            Layout.fillWidth: true
                                            text: modelRow.modelData
                                            elide: Text.ElideRight
                                            color: modelRow.isChosen ? root.strongTextColor : root.textColor
                                            font.family: "IBM Plex Mono"
                                            font.pixelSize: root.scaledSize(12)
                                            font.bold: modelRow.isChosen
                                        }
                                        Label {
                                            text: modelRow.isChosen ? "✓" : ""
                                            color: root.activeButtonColor
                                            font.family: "IBM Plex Mono"
                                            font.pixelSize: root.scaledSize(12)
                                            font.bold: true
                                        }
                                    }
                                }
                            }

                            Label {
                                anchors.centerIn: parent
                                width: parent.width - 24
                                horizontalAlignment: Text.AlignHCenter
                                wrapMode: Text.Wrap
                                visible: root.filteredModels.length === 0
                                text: (root.ai && root.ai.availableModels.length > 0)
                                    ? qsTr("No models match your filter.")
                                    : qsTr("Click \"Fetch /models\" to load models from this endpoint.")
                                color: root.mutedColor
                                font.family: "IBM Plex Mono"
                                font.pixelSize: root.scaledSize(11)
                            }
                        }
                    }
                }
            }

            // Context tokens slider (50 - 4000, default 400)
            ColumnLayout {
                Layout.fillWidth: true
                spacing: 4

                RowLayout {
                    Layout.fillWidth: true
                    Label {
                        text: qsTr("CONTEXT WINDOW")
                        color: root.mutedColor
                        font.family: "IBM Plex Mono"
                        font.pixelSize: root.scaledSize(10)
                        font.bold: true
                    }
                    Item { Layout.fillWidth: true }
                    Label {
                        text: qsTr("%1 tokens").arg(root.draftContextTokens)
                        color: root.strongTextColor
                        font.family: "IBM Plex Mono"
                        font.pixelSize: root.scaledSize(11)
                        font.bold: true
                    }
                }

                Slider {
                    id: contextSlider
                    objectName: "aiContextSlider"
                    Layout.fillWidth: true
                    from: 50
                    to: 4000
                    stepSize: 50
                    value: root.draftContextTokens
                    onMoved: root.draftContextTokens = Math.round(value)
                }
            }

            ColumnLayout {
                Layout.fillWidth: true
                spacing: 4

                Label {
                    text: qsTr("REASONING EFFORT")
                    color: root.mutedColor
                    font.family: "IBM Plex Mono"
                    font.pixelSize: root.scaledSize(10)
                    font.bold: true
                }

                ComboBox {
                    id: reasoningModeCombo
                    objectName: "reasoningModeCombo"
                    Layout.fillWidth: true
                    model: root.reasoningModes
                    currentIndex: Math.max(0, root.reasoningModes.indexOf(root.draftReasoningMode))
                    onActivated: function(index) { root.draftReasoningMode = root.reasoningModes[index]; }
                }

                Label {
                    Layout.fillWidth: true
                    visible: !!ai
                    text: qsTr("Effective effort: %1").arg(root.draftReasoningMode === "auto"
                                                           ? (ai && ai.activeReasoningEffort.length > 0
                                                              ? ai.activeReasoningEffort
                                                              : qsTr("provider default"))
                                                           : root.draftReasoningMode)
                    color: root.mutedColor
                    font.family: "IBM Plex Mono"
                    font.pixelSize: root.scaledSize(10)
                }

                Label {
                    Layout.fillWidth: true
                    visible: ai && ai.autoLatencyLimited
                    text: qsTr("AI auto-suggestion paused after a slow request (%1 ms). Ctrl+Space still works.").arg(ai ? ai.lastLatencyMs : 0)
                    color: root.activeButtonColor
                    font.family: "IBM Plex Mono"
                    font.pixelSize: root.scaledSize(10)
                    wrapMode: Text.Wrap
                }
            }

            Label {
                Layout.fillWidth: true
                text: qsTr("Tab / Right (at line end) / Mouse →: accept  ·  Mouse ←: undo / dismiss  ·  Ctrl+Right: next word")
                color: root.mutedColor
                opacity: 0.8
                wrapMode: Text.Wrap
                font.family: "IBM Plex Mono"
                font.pixelSize: root.scaledSize(10)
            }
        }
    }

    footer: Item {
        objectName: "aiDialogFooter"
        LayoutMirroring.enabled: Qt.application.layoutDirection === Qt.RightToLeft
        LayoutMirroring.childrenInherit: true
        implicitHeight: footerButtons.implicitHeight + 28

        Rectangle {
            anchors.left: parent.left
            anchors.right: parent.right
            anchors.top: parent.top
            height: 1
            color: root.darkMode ? "#2a2a2a" : "#e2e2e2"
        }

        SquareDialogButton {
            id: controlsButton
            objectName: "aiControlsButton"
            anchors.left: parent.left
            anchors.verticalCenter: parent.verticalCenter
            anchors.leftMargin: 24
            text: qsTr("Controls")
            darkMode: root.darkMode
            textScale: root.textScale
            activeColor: root.activeButtonColor
            activeLabelColor: root.activeButtonLabelColor
            labelColor: root.mutedColor
            onClicked: root.controlsRequested()
        }

        RowLayout {
            id: footerButtons
            anchors.right: parent.right
            anchors.verticalCenter: parent.verticalCenter
            anchors.rightMargin: 24
            spacing: 10

            SquareDialogButton {
                id: cancelButton
                objectName: "aiCancelButton"
                text: qsTr("Cancel")
                darkMode: root.darkMode
                textScale: root.textScale
                activeColor: root.activeButtonColor
                activeLabelColor: root.activeButtonLabelColor
                labelColor: root.textColor
                onClicked: root.close()
            }

            SquareDialogButton {
                id: saveButton
                objectName: "aiSaveButton"
                text: qsTr("Save")
                primary: true
                darkMode: root.darkMode
                textScale: root.textScale
                activeColor: root.activeButtonColor
                activeLabelColor: root.activeButtonLabelColor
                onClicked: root.saveAndClose()
            }
        }
    }
}
