package dev.synq.app

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import dev.synq.protocol.Message
import java.util.concurrent.ConcurrentHashMap

/**
 * Mirrors the phone's notifications to the Mac (PROTOCOL.md 7.3). Contents go only over the
 * session and are never logged. Which apps show on the Mac is chosen there; this side leaves out
 * what is not a message for the user: ongoing ones (music, navigation, synq's own), group
 * summaries, and those the app marked as local to this device.
 */
class NotifListener : NotificationListenerService() {
    private val labels = ConcurrentHashMap<String, String>()

    override fun onListenerConnected() { instance = this }

    override fun onListenerDisconnected() { if (instance === this) instance = null }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        toMessage(sbn)?.let { m -> sink?.invoke(m) }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        if (mirrored(sbn)) sink?.invoke(Message.NotifGone(sbn.key))
    }

    /** Everything currently mirrored: the state sent after the hellos. Any thread. */
    fun snapshot(): List<Message.Notif> = try {
        activeNotifications.orEmpty().mapNotNull { toMessage(it) }
    } catch (e: SecurityException) {
        emptyList()  // access was just revoked
    }

    /** The user dismissed it on the Mac. */
    fun dismiss(key: String) = try { cancelNotification(key) } catch (_: SecurityException) {}

    private fun mirrored(sbn: StatusBarNotification): Boolean {
        val n = sbn.notification
        return sbn.packageName != packageName && !sbn.isOngoing &&
            n.flags and (Notification.FLAG_GROUP_SUMMARY or Notification.FLAG_LOCAL_ONLY or Notification.FLAG_FOREGROUND_SERVICE) == 0
    }

    private fun toMessage(sbn: StatusBarNotification): Message.Notif? {
        if (!mirrored(sbn)) return null
        val e = sbn.notification.extras
        val title = e.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim()?.take(MAX_TITLE)
        val text = (e.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: e.getCharSequence(Notification.EXTRA_TEXT))
            ?.toString()?.trim()?.take(MAX_TEXT)
        if (title.isNullOrEmpty() && text.isNullOrEmpty()) return null
        return Message.Notif(sbn.key, sbn.packageName, label(sbn.packageName), title?.ifEmpty { null }, text?.ifEmpty { null }, sbn.postTime)
    }

    private fun label(pkg: String) = labels.getOrPut(pkg) {
        try { packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString() } catch (e: Exception) { pkg }
    }

    companion object {
        /** Set while the system has the listener bound. */
        @Volatile var instance: NotifListener? = null
            private set
        /** Where mirrored notifications go; set by [SynqService] while it runs. */
        @Volatile var sink: ((Message) -> Unit)? = null

        private const val MAX_TITLE = 200
        private const val MAX_TEXT = 4000

        fun hasAccess(context: Context): Boolean {
            val enabled = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners") ?: return false
            val me = ComponentName(context, NotifListener::class.java)
            return enabled.split(':').any { ComponentName.unflattenFromString(it) == me }
        }
    }
}
