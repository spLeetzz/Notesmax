package com.omacom.omawrite.sync

import android.app.Notification
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import java.util.concurrent.ConcurrentHashMap

/**
 * Notification mirroring (spec §4.1, §5.4): redacts and relays posted/removed
 * notifications to the PC, and answers desktop `notification.reply` (via the
 * notification's RemoteInput action) and `notification.dismiss` events.
 *
 * Nothing is written to disk; live notifications stay in memory only.
 */
class NotificationsListener : NotificationListenerService() {

    private class Live(val key: String, val sbn: StatusBarNotification)

    private val live = ConcurrentHashMap<String, Live>()
    private val mirrored = ConcurrentHashMap.newKeySet<String>()
    private val lastPayload = ConcurrentHashMap<String, String>()

    private val hubListener: (HubEvent) -> Unit = { event ->
        when (val cmd = NotificationCodec.parseCommand(event.type, event.data)) {
            is NotificationCodec.DesktopCommand.Reply -> handleReply(cmd.key, cmd.text)
            is NotificationCodec.DesktopCommand.Dismiss -> handleDismiss(cmd.key)
            null -> Unit
        }
    }

    override fun onCreate() {
        super.onCreate()
        DeviceHub.get(this).addEventListener(hubListener)
        FileTransferManager.ensureHubListener(this)
    }

    override fun onDestroy() {
        runCatching { DeviceHub.get(this).removeEventListener(hubListener) }
        NotificationMirror.setListenerConnected(false)
        live.clear()
        mirrored.clear()
        lastPayload.clear()
        super.onDestroy()
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        NotificationMirror.setListenerConnected(true)
        DeviceHub.ensureRunning(applicationContext)
        NotificationMirror.setActiveCount(mirrored.size)
        runCatching {
            activeNotifications?.forEach { sbn -> onNotificationPosted(sbn) }
        }
    }

    override fun onListenerDisconnected() {
        NotificationMirror.setListenerConnected(false)
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val app = applicationContext
        val snap = snapshotOf(sbn, app)
        val key = NotificationCodec.keyFor(snap.packageName, snap.tag, snap.id)
        if (key.isEmpty()) return
        live[key] = Live(key, sbn)
        when (val decision = NotificationCodec.decide(snap, NotificationMirror.options(app))) {
            is NotificationCodec.Decision.Drop -> {
                if (mirrored.remove(key)) {
                    lastPayload.remove(key)
                    DeviceHub.get(app).sendInBackground(
                        "notification.removed",
                        NotificationCodec.removedPayload(key),
                    )
                    NotificationMirror.setActiveCount(mirrored.size)
                }
            }
            is NotificationCodec.Decision.Mirror -> {
                val serialized = decision.payload.toString()
                if (lastPayload[key] == serialized && mirrored.contains(key)) return
                lastPayload[key] = serialized
                mirrored.add(key)
                NotificationMirror.recordMirrored(snap.packageName, snap.appName)
                NotificationMirror.setActiveCount(mirrored.size)
                DeviceHub.get(app).sendInBackground("notification.posted", decision.payload)
            }
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val key = NotificationCodec.keyFor(sbn.packageName ?: "", sbn.tag, sbn.id)
        if (key.isEmpty()) return
        live.remove(key)
        lastPayload.remove(key)
        if (mirrored.remove(key)) {
            DeviceHub.get(applicationContext).sendInBackground(
                "notification.removed",
                NotificationCodec.removedPayload(key),
            )
            NotificationMirror.setActiveCount(mirrored.size)
        }
    }

    private fun handleReply(key: String, text: String) {
        val entry = live[key] ?: return
        val actions = entry.sbn.notification.actions ?: return
        val action = actions.firstOrNull { a -> a?.remoteInputs?.any { it != null } == true } ?: return
        val inputs = action.remoteInputs ?: return
        val intent = Intent()
        val results = Bundle()
        for (input in inputs) {
            if (input != null) results.putCharSequence(input.resultKey, text)
        }
        RemoteInput.addResultsToIntent(inputs, intent, results)
        runCatching { action.actionIntent.send(this, 0, intent) }
    }

    private fun handleDismiss(key: String) {
        val entry = live.remove(key) ?: return
        runCatching { cancelNotification(entry.sbn.key) }
        val wasMirrored = mirrored.remove(key)
        lastPayload.remove(key)
        if (wasMirrored) {
            DeviceHub.get(applicationContext).sendInBackground(
                "notification.removed",
                NotificationCodec.removedPayload(key),
            )
            NotificationMirror.setActiveCount(mirrored.size)
        }
    }

    private fun snapshotOf(sbn: StatusBarNotification, context: Context): NotificationSnapshot {
        val n = sbn.notification
        val extras = n.extras
        val flags = n.flags
        val title = firstNonBlank(
            extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString(),
            extras?.getCharSequence(Notification.EXTRA_TITLE_BIG)?.toString(),
        )
        val lines = extras?.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
            ?.joinToString("\n") { it?.toString().orEmpty() }
        val text = firstNonBlank(
            extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString(),
            extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString(),
            extras?.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString(),
            lines,
        )
        val isSensitive = extras?.getBoolean(Notification.EXTRA_IS_SENSITIVE, false) == true
        val hasReply = n.actions?.any { action -> action?.remoteInputs?.any { it != null } == true } == true
        val pkg = sbn.packageName ?: ""
        return NotificationSnapshot(
            packageName = pkg,
            appName = appLabel(context, pkg),
            tag = sbn.tag,
            id = sbn.id,
            title = title,
            text = text,
            isSensitive = isSensitive,
            secureFlag = (flags and Notification.FLAG_SECURE) != 0,
            ongoing = (flags and Notification.FLAG_ONGOING_EVENT) != 0,
            groupSummary = (flags and Notification.FLAG_GROUP_SUMMARY) != 0,
            hasReply = hasReply,
            tsMs = sbn.postTime,
        )
    }

    private fun firstNonBlank(vararg values: String?): String {
        for (value in values) {
            if (value != null && value.isNotBlank()) return value
        }
        return ""
    }

    private fun appLabel(context: Context, pkg: String): String {
        if (pkg.isEmpty()) return ""
        return runCatching {
            val pm = context.packageManager
            val info = pm.getApplicationInfo(pkg, 0)
            pm.getApplicationLabel(info).toString()
        }.getOrDefault(pkg)
    }
}
