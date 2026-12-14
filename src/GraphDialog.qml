import QtQuick
import QtQuick.Controls
import QtQuick.Layouts
import QtQuick.Window

Dialog {
    id: root
    objectName: "graphDialog"

    property var vault
    property string activeFileUrl: ""
    property bool darkMode: true
    property color pageColor: darkMode ? "#101010" : "#f4f4f4"
    property color panelColor: darkMode ? "#1d1d1d" : "#f0f0f0"
    property color textColor: darkMode ? "#d0d0d0" : "#42464c"
    property color strongTextColor: darkMode ? "#eeeeee" : "#222324"
    property color mutedColor: darkMode ? "#909191" : "#777a7f"
    property color accentColor: "#428bca"
    property real textScale: 1
    property int containerWidth: 1280
    property int containerHeight: 820

    property int maxNodes: 600
    property var shownNodes: []
    property var shownEdges: []
    property var nodesByPath: ({})
    property string centerPath: ""
    property string activePath: ""
    property string hoveredPath: ""
    property int totalNodes: 0
    property int truncatedCount: 0
    property string countsText: ""
    property string statusText: ""

    // Canonical signal for the Main wiring lane (see report). The dialog
    // closes itself before emitting, so a handler may open another modal
    // (unsaved-changes) without stacking; with no handler connected the
    // click still just closes. openPageRequested is the packet's name for
    // the same event, emitted as a compatibility alias: connect only one.
    signal pageSelected(string url)
    signal openPageRequested(url pageUrl)

    function scaled(px) {
        return Math.max(1, Math.round(px * textScale));
    }

    function vaultObject() {
        if (root.vault)
            return root.vault;
        if (typeof backend !== "undefined" && backend && backend.vault)
            return backend.vault;
        return null;
    }

    function relPathForUrl(url) {
        var src = root.vaultObject();
        if (!url || !src)
            return "";
        var p = decodeURIComponent(url.toString().replace(/^file:\/\//, ""));
        var rootPath = src.vaultDir || "";
        if (rootPath.length > 0 && p.indexOf(rootPath + "/") === 0)
            return p.slice(rootPath.length + 1);
        return "";
    }

    function urlForNode(node) {
        // Prefer the C++-emitted fileUrl verbatim (QUrl::fromLocalFile
        // encoding from graphData). Accept a bare path string for
        // compatibility; otherwise fall back to segment-encoding below.
        var path = "";
        if (typeof node === "string") {
            path = node;
        } else if (node) {
            if (typeof node.fileUrl === "string" && node.fileUrl.length > 0)
                return node.fileUrl;
            path = node.path || "";
        }
        var src = root.vaultObject();
        if (!src || !src.vaultDir || !path)
            return "";
        // Per-segment encodeURIComponent: encodeURI leaves "#" (fragment)
        // and "?" (query) intact, so a file named e.g. "a #b.md" would be
        // truncated when the string is parsed as a QUrl downstream.
        // Splitting on "/" keeps the separators while each segment's
        // reserved characters are percent-encoded. Characters left
        // unescaped by encodeURIComponent (e.g. "'") are valid in a URL
        // path segment.
        var segments = (src.vaultDir + "/" + path).split("/");
        for (var i = 0; i < segments.length; ++i)
            segments[i] = encodeURIComponent(segments[i]);
        return "file://" + segments.join("/");
    }

    function openGraph() {
        root.reloadGraph();
        if (!root.opened)
            root.open();
    }

    function degreeOf(node) {
        return (node.linksIn || 0) + (node.linksOut || 0);
    }

    function compareNodes(a, b) {
        var da = root.degreeOf(a);
        var db = root.degreeOf(b);
        if (da !== db)
            return db - da;
        var pa = a.path || "";
        var pb = b.path || "";
        return pa < pb ? -1 : (pa > pb ? 1 : 0);
    }

    function nodeRadius(node) {
        return Math.min(root.scaled(14),
                        root.scaled(3 + 2.5 * Math.sqrt(Math.max(0, node.linksIn || 0))));
    }

    function nodeByPath(path) {
        var map = root.nodesByPath || {};
        return map[path] || null;
    }

    function nodeAt(mx, my) {
        var nodes = root.shownNodes || [];
        for (var i = nodes.length - 1; i >= 0; --i) {
            var node = nodes[i];
            var threshold = Math.max(node.r || root.scaled(3), root.scaled(9));
            var dx = mx - node.x;
            var dy = my - node.y;
            if (dx * dx + dy * dy <= threshold * threshold)
                return node;
        }
        return null;
    }

    function truncateText(text) {
        var t = text || "";
        return t.length > 28 ? t.slice(0, 28) + "…" : t;
    }

    function rgbaString(c, a) {
        return "rgba(" + Math.round(c.r * 255) + "," + Math.round(c.g * 255) + ","
                + Math.round(c.b * 255) + "," + a + ")";
    }

    function refreshCountsText() {
        var shown = (root.shownNodes || []).length;
        var text = qsTr("%1 pages · %2 links").arg(shown).arg((root.shownEdges || []).length);
        if (root.truncatedCount > 0)
            text += " — " + qsTr("Showing %1 of %2 pages — most-linked shown").arg(shown).arg(root.totalNodes);
        root.countsText = text;
    }

    function refreshStatusText() {
        if (root.hoveredPath) {
            var node = root.nodeByPath(root.hoveredPath);
            if (node) {
                root.statusText = qsTr("%1 — %2 · %3 in · %4 out")
                    .arg(node.title || node.path)
                    .arg(node.collection || "")
                    .arg(node.linksIn || 0)
                    .arg(node.linksOut || 0);
                return;
            }
        }
        if (!root.shownNodes || root.shownNodes.length === 0)
            root.statusText = "";
        else if (!root.shownEdges || root.shownEdges.length === 0)
            root.statusText = qsTr("No links between pages yet");
        else
            root.statusText = "";
    }

    function computePositions() {
        var nodes = root.shownNodes || [];
        if (nodes.length === 0)
            return;
        var w = graphCanvasWrap.width;
        var h = graphCanvasWrap.height;
        if (w <= 0 || h <= 0)
            return;
        var cx = w / 2;
        var cy = h / 2;
        var usable = Math.max(0, Math.min(w, h) / 2 - root.scaled(28));

        var groups = {};
        var maxRing = 0;
        for (var i = 0; i < nodes.length; ++i) {
            var ring = nodes[i].ring || 0;
            if (ring > maxRing)
                maxRing = ring;
            if (!groups[ring])
                groups[ring] = [];
            groups[ring].push(nodes[i]);
        }
        for (var key in groups) {
            var r = parseInt(key, 10);
            var arr = groups[key];
            arr.sort(root.compareNodes);
            if (r === 0) {
                arr[0].x = cx;
                arr[0].y = cy;
                continue;
            }
            var radius = maxRing > 0 ? usable * Math.sqrt(r / maxRing) : 0;
            var startAngle = r * 0.7;
            for (var j = 0; j < arr.length; ++j) {
                var angle = startAngle + j * 2 * Math.PI / arr.length;
                arr[j].x = cx + radius * Math.cos(angle);
                arr[j].y = cy + radius * Math.sin(angle);
            }
        }
        for (var k = 0; k < nodes.length; ++k)
            nodes[k].r = root.nodeRadius(nodes[k]);
    }

    function reloadGraph() {
        var src = root.vaultObject();
        var raw = src ? src.graphData() : [];
        // graphData() returns a one-element list holding one
        // {"nodes": [...], "edges": [...]} map; unwrap [0].
        var g = (raw && raw.length > 0 && raw[0]) ? raw[0] : ({ "nodes": [], "edges": [] });
        var rawNodes = g.nodes || [];
        var rawEdges = g.edges || [];

        var active = root.relPathForUrl(root.activeFileUrl);

        var all = [];
        for (var i = 0; i < rawNodes.length; ++i) {
            var n = rawNodes[i];
            if (!n || !n.path)
                continue;
            all.push({
                "path": n.path || "",
                "fileUrl": (typeof n.fileUrl === "string" ? n.fileUrl : ""),
                "title": n.title || "",
                "collection": n.collection || "",
                "linksOut": n.linksOut || 0,
                "linksIn": n.linksIn || 0,
                "x": 0, "y": 0, "r": 0, "ring": 0
            });
        }

        var kept = all.slice();
        if (all.length > root.maxNodes) {
            var sorted = all.slice().sort(root.compareNodes);
            kept = sorted.slice(0, root.maxNodes - 1);
            if (active) {
                var hasActive = false;
                for (var a = 0; a < kept.length; ++a) {
                    if (kept[a].path === active) {
                        hasActive = true;
                        break;
                    }
                }
                if (!hasActive) {
                    for (var b = 0; b < all.length; ++b) {
                        if (all[b].path === active) {
                            kept.push(all[b]);
                            break;
                        }
                    }
                }
            }
        }

        var byPath = {};
        for (var c = 0; c < kept.length; ++c)
            byPath[kept[c].path] = kept[c];

        var adj = {};
        var edgesShown = [];
        var seenEdge = {};
        for (var e = 0; e < rawEdges.length; ++e) {
            var edge = rawEdges[e];
            if (!edge || !byPath[edge.source] || !byPath[edge.target]
                    || edge.source === edge.target)
                continue;
            var ekey = edge.source + "\u0000" + edge.target;
            if (seenEdge[ekey])
                continue;
            seenEdge[ekey] = true;
            edgesShown.push({ "source": edge.source, "target": edge.target });
            if (!adj[edge.source])
                adj[edge.source] = {};
            if (!adj[edge.target])
                adj[edge.target] = {};
            adj[edge.source][edge.target] = true;
            adj[edge.target][edge.source] = true;
        }

        var center = "";
        if (active && byPath[active])
            center = active;
        else if (kept.length > 0)
            center = kept.slice().sort(root.compareNodes)[0].path;

        var dist = {};
        var queue = [];
        if (center) {
            dist[center] = 0;
            queue.push(center);
        }
        for (var q = 0; q < queue.length; ++q) {
            var cur = queue[q];
            var neighbours = adj[cur] || {};
            for (var nb in neighbours) {
                if (!(nb in dist)) {
                    dist[nb] = dist[cur] + 1;
                    queue.push(nb);
                }
            }
        }
        var maxDist = 0;
        for (var p in dist) {
            if (dist[p] > maxDist)
                maxDist = dist[p];
        }
        for (var m = 0; m < kept.length; ++m) {
            var node = kept[m];
            node.ring = (node.path in dist) ? dist[node.path] : maxDist + 1;
            if (node.path === center)
                node.ring = 0;
        }

        root.totalNodes = all.length;
        root.truncatedCount = all.length - kept.length;
        root.activePath = active;
        root.centerPath = center;
        root.nodesByPath = byPath;
        root.shownEdges = edgesShown;
        root.shownNodes = kept;
        if (root.hoveredPath && !byPath[root.hoveredPath])
            root.hoveredPath = "";

        root.computePositions();
        root.refreshCountsText();
        root.refreshStatusText();
        graphCanvas.requestPaint();
    }

    function activateNode(node) {
        if (!node || !node.path)
            return;
        var pageUrl = root.urlForNode(node);
        // Close first, unconditionally: a connected handler may open the
        // unsaved-changes modal via requestOpen, and two modals must never
        // stack. With no handler connected the click still just closes.
        root.close();
        if (pageUrl.length > 0) {
            root.pageSelected(pageUrl);
            root.openPageRequested(pageUrl);
        }
    }

    Timer {
        id: reloadDebounceTimer
        interval: 300
        onTriggered: {
            if (root.opened)
                root.reloadGraph();
        }
    }

    Connections {
        target: root.vault ? root.vault : (typeof backend !== "undefined" && backend ? backend.vault : null)
        function onVaultChanged() {
            if (root.opened)
                reloadDebounceTimer.restart();
        }
    }

    onAccentColorChanged: graphCanvas.requestPaint()
    onStrongTextColorChanged: graphCanvas.requestPaint()
    onMutedColorChanged: graphCanvas.requestPaint()
    onTextScaleChanged: {
        root.computePositions();
        graphCanvas.requestPaint();
    }

    title: qsTr("Graph")
    modal: true
    focus: true
    closePolicy: Popup.CloseOnEscape | Popup.CloseOnPressOutside
    implicitWidth: Math.round(900 * textScale)
    implicitHeight: Math.round(640 * textScale)
    width: Math.max(0, Math.min(implicitWidth, containerWidth - 32))
    height: Math.max(0, Math.min(implicitHeight, containerHeight - 32))
    x: Math.round((containerWidth - width) / 2)
    y: Math.round((containerHeight - height) / 2)
    padding: 0

    onAboutToShow: root.reloadGraph()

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
                text: root.title
                color: root.strongTextColor
                font.family: "IBM Plex Mono"
                font.pixelSize: root.scaled(15)
                font.bold: true
            }

            Label {
                objectName: "graphCountsLabel"
                Layout.fillWidth: true
                text: root.countsText
                color: root.mutedColor
                font.family: "IBM Plex Mono"
                font.pixelSize: root.scaled(11)
                elide: Text.ElideRight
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

    contentItem: Item {
        Item {
            id: graphCanvasWrap
            anchors.fill: parent

            onWidthChanged: {
                root.computePositions();
                graphCanvas.requestPaint();
            }
            onHeightChanged: {
                root.computePositions();
                graphCanvas.requestPaint();
            }

            Canvas {
                id: graphCanvas
                objectName: "graphCanvas"

                // DPR pattern from FooterIconButton.qml: draw at the
                // physical size, scale the item back down, then draw in
                // logical coordinates via setTransform(dpr, ...).
                readonly property real dpr: Screen.devicePixelRatio
                width: graphCanvasWrap.width * dpr
                height: graphCanvasWrap.height * dpr
                transformOrigin: Item.TopLeft
                scale: 1 / dpr
                onDprChanged: requestPaint()

                onPaint: {
                    var context = getContext("2d");
                    context.setTransform(1, 0, 0, 1, 0, 0);
                    context.clearRect(0, 0, width, height);
                    context.setTransform(dpr, 0, 0, dpr, 0, 0);

                    var nodes = root.shownNodes || [];
                    if (nodes.length === 0)
                        return;

                    var highlight = root.hoveredPath || root.activePath;
                    var edges = root.shownEdges || [];
                    context.lineCap = "round";
                    for (var i = 0; i < edges.length; ++i) {
                        var s = root.nodeByPath(edges[i].source);
                        var t = root.nodeByPath(edges[i].target);
                        if (!s || !t)
                            continue;
                        var hot = highlight.length > 0
                                && (edges[i].source === highlight || edges[i].target === highlight);
                        context.strokeStyle = hot
                            ? root.rgbaString(root.accentColor, 0.9)
                            : root.rgbaString(root.mutedColor, 0.35);
                        context.lineWidth = hot ? root.scaled(1.5) : root.scaled(1);
                        context.beginPath();
                        context.moveTo(s.x, s.y);
                        context.lineTo(t.x, t.y);
                        context.stroke();
                    }

                    for (var j = 0; j < nodes.length; ++j) {
                        var node = nodes[j];
                        var isActive = node.path === root.activePath;
                        var isHovered = node.path === root.hoveredPath;
                        var isCenter = node.path === root.centerPath;
                        var r = Math.max(1, node.r || root.scaled(3));
                        context.fillStyle = (isActive || isHovered)
                            ? root.rgbaString(root.accentColor, 1)
                            : root.rgbaString(root.strongTextColor, 1);
                        context.beginPath();
                        context.arc(node.x, node.y, r, 0, Math.PI * 2);
                        context.fill();
                        if (isCenter) {
                            context.strokeStyle = root.rgbaString(root.accentColor, 1);
                            context.lineWidth = root.scaled(1.5);
                            context.beginPath();
                            context.arc(node.x, node.y, r + root.scaled(3), 0, Math.PI * 2);
                            context.stroke();
                        }
                    }

                    var showAll = nodes.length <= 80;
                    context.font = root.scaled(10) + "px \"IBM Plex Mono\"";
                    context.textAlign = "center";
                    context.textBaseline = "bottom";
                    context.fillStyle = root.rgbaString(root.strongTextColor, 1);
                    for (var k = 0; k < nodes.length; ++k) {
                        var n = nodes[k];
                        if (showAll || n.path === root.centerPath || n.path === root.hoveredPath) {
                            context.fillText(root.truncateText(n.title || n.path),
                                             n.x, n.y - Math.max(1, n.r || root.scaled(3)) - root.scaled(4));
                        }
                    }
                }
            }

            MouseArea {
                anchors.fill: parent
                hoverEnabled: true
                cursorShape: root.hoveredPath ? Qt.PointingHandCursor : Qt.ArrowCursor

                onPositionChanged: function(mouse) {
                    var hit = root.nodeAt(mouse.x, mouse.y);
                    var p = hit ? hit.path : "";
                    if (p !== root.hoveredPath) {
                        root.hoveredPath = p;
                        root.refreshStatusText();
                        graphCanvas.requestPaint();
                    }
                }
                onExited: {
                    if (root.hoveredPath.length > 0) {
                        root.hoveredPath = "";
                        root.refreshStatusText();
                        graphCanvas.requestPaint();
                    }
                }
                onClicked: function(mouse) {
                    var hit = root.nodeAt(mouse.x, mouse.y);
                    if (hit)
                        root.activateNode(hit);
                }
            }

            Label {
                objectName: "graphEmptyLabel"
                anchors.centerIn: parent
                visible: !root.shownNodes || root.shownNodes.length === 0
                text: qsTr("No pages yet")
                color: root.mutedColor
                font.family: "IBM Plex Mono"
                font.pixelSize: root.scaled(12)
            }
        }
    }

    footer: Item {
        LayoutMirroring.enabled: Qt.application.layoutDirection === Qt.RightToLeft
        LayoutMirroring.childrenInherit: true
        implicitHeight: footerRow.implicitHeight + 28

        Rectangle {
            anchors.left: parent.left
            anchors.right: parent.right
            anchors.top: parent.top
            height: 1
            color: root.darkMode ? "#2a2a2a" : "#e2e2e2"
        }

        RowLayout {
            id: footerRow
            anchors.left: parent.left
            anchors.right: parent.right
            anchors.verticalCenter: parent.verticalCenter
            anchors.leftMargin: 24
            anchors.rightMargin: 24
            spacing: 10

            Label {
                objectName: "graphStatusLabel"
                Layout.fillWidth: true
                text: root.statusText
                color: root.mutedColor
                font.family: "IBM Plex Mono"
                font.pixelSize: root.scaled(11)
                elide: Text.ElideRight
            }

            SquareDialogButton {
                id: closeBtn
                text: qsTr("Close")
                primary: true
                darkMode: root.darkMode
                textScale: root.textScale
                activeColor: root.accentColor
                activeLabelColor: "#ffffff"
                labelColor: root.strongTextColor
                onClicked: root.close()
            }
        }
    }
}
