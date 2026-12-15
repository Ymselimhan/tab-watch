package com.tabwatch.tablet

import android.app.Notification
import android.app.RemoteInput
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import com.tabwatch.protocol.TabletNotificationItem

class TabWatchNotificationService : NotificationListenerService() {

    companion object {
        private const val TAG = "TabWatchNotifSvc"

        @Volatile
        var instance: TabWatchNotificationService? = null
            private set
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        TabletRepository.setNotificationAccessActive(true)
        runCatching { TabletBleServerService.start(applicationContext) }
        refreshNotifications()
        TabletBleServerService.requestImmediateBroadcast()
    }

    override fun onListenerDisconnected() {
        if (instance === this) instance = null
        TabletRepository.setNotificationAccessActive(false)
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        refreshNotifications()
        TabletBleServerService.requestImmediateBroadcast()
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        refreshNotifications()
        TabletBleServerService.requestImmediateBroadcast()
    }

    fun refreshNotifications(): List<TabletNotificationItem> {
        val list = try {
            val active = activeNotifications ?: emptyArray()
            active.mapNotNull { sbn -> toItem(sbn) }
                .sortedByDescending { it.timestamp }
                .take(8)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to read active notifications: ${e.message}")
            emptyList()
        }
        TabletRepository.updateNotifications(list)
        return list
    }

    private fun toItem(sbn: StatusBarNotification): TabletNotificationItem? {
        val n = sbn.notification ?: return null
        if (sbn.packageName == "android" ||
            sbn.packageName == "com.android.systemui" ||
            sbn.packageName == packageName ||
            sbn.packageName == "org.kde.kdeconnect_tp"
        ) return null
        if ((n.flags and Notification.FLAG_ONGOING_EVENT) != 0) return null
        if ((n.flags and Notification.FLAG_FOREGROUND_SERVICE) != 0) return null
        if ((n.flags and Notification.FLAG_NO_CLEAR) != 0) return null
        if ((n.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return null
        if (n.category == Notification.CATEGORY_SERVICE ||
            n.category == Notification.CATEGORY_PROGRESS ||
            n.category == Notification.CATEGORY_TRANSPORT
        ) return null
        val extrasCheck = n.extras ?: Bundle.EMPTY
        if (extrasCheck.containsKey(Notification.EXTRA_MEDIA_SESSION) ||
            extrasCheck.getString(Notification.EXTRA_TEMPLATE)?.contains("MediaStyle", ignoreCase = true) == true
        ) return null

        val extras = n.extras ?: Bundle.EMPTY
        val title = (extras.getCharSequence(Notification.EXTRA_TITLE)
            ?: extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)
            ?: "").toString().trim()
        val text = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?: extras.getCharSequence(Notification.EXTRA_TEXT)
            ?: "").toString().trim()
        if (title.isEmpty() && text.isEmpty()) return null

        val appName = try {
            val ai = packageManager.getApplicationInfo(sbn.packageName, 0)
            packageManager.getApplicationLabel(ai).toString()
        } catch (_: Exception) {
            sbn.packageName.substringAfterLast('.')
        }

        val hasReply = findReplyAction(n) != null
        return TabletNotificationItem(
            key = sbn.key,
            appName = appName,
            title = title,
            text = text,
            canReply = hasReply,
            timestamp = sbn.postTime
        )
    }

    private fun findReplyAction(n: Notification): Notification.Action? {
        val actions = n.actions ?: return null
        return actions.firstOrNull { action ->
            action.actionIntent != null && !action.remoteInputs.isNullOrEmpty()
        }
    }

    fun dismissByKey(key: String): Boolean {
        return try {
            cancelNotification(key)
            refreshNotifications()
            true
        } catch (e: Exception) {
            Log.e(TAG, "Dismiss failed for $key", e)
            false
        }
    }

    fun replyByKey(key: String, replyText: String): Boolean {
        return try {
            val sbn = activeNotifications?.firstOrNull { it.key == key } ?: return false
            val action = findReplyAction(sbn.notification) ?: return false
            val remoteInputs = action.remoteInputs ?: return false
            val fillInIntent = Intent()
            val results = Bundle()
            for (ri in remoteInputs) {
                results.putCharSequence(ri.resultKey, replyText)
            }
            RemoteInput.addResultsToIntent(remoteInputs, fillInIntent, results)
            action.actionIntent.send(applicationContext, 0, fillInIntent)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Reply failed for $key", e)
            false
        }
    }

    data class MediaSnapshot(
        val playing: Boolean = false,
        val title: String = "",
        val artist: String = "",
        val appName: String = ""
    )

    fun getMediaSnapshot(context: Context): MediaSnapshot {
        val ctrl = getActiveController(context) ?: return MediaSnapshot()
        val pb = ctrl.playbackState
        val playing = pb?.state == PlaybackState.STATE_PLAYING || pb?.state == PlaybackState.STATE_BUFFERING
        val meta = ctrl.metadata
        val title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE)
            ?: meta?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
            ?: ""
        val artist = meta?.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: meta?.getString(MediaMetadata.METADATA_KEY_ALBUM)
            ?: ""
        val appName = try {
            val ai = context.packageManager.getApplicationInfo(ctrl.packageName, 0)
            context.packageManager.getApplicationLabel(ai).toString()
        } catch (_: Exception) {
            ctrl.packageName.substringAfterLast('.')
        }
        return MediaSnapshot(playing = playing, title = title, artist = artist, appName = appName)
    }

    fun getActiveController(context: Context): MediaController? {
        return try {
            val msm = context.getSystemService(MediaSessionManager::class.java) ?: return null
            val cn = ComponentName(context, TabWatchNotificationService::class.java)
            val controllers = msm.getActiveSessions(cn)
            controllers.firstOrNull {
                val st = it.playbackState?.state
                st == PlaybackState.STATE_PLAYING || st == PlaybackState.STATE_BUFFERING
            } ?: controllers.firstOrNull()
        } catch (_: Exception) {
            null
        }
    }
}
