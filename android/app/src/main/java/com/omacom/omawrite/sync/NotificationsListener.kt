package com.omacom.omawrite.sync

import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * Stub notification-listener service declared in AndroidManifest for the
 * Device-tab notification mirroring. The notifications builder fills in
 * redaction, relay to the daemon and reply/dismiss handling.
 */
class NotificationsListener : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification) {
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
    }
}
