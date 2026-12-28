package com.pickle.kanaroqlauncher

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * 알림 액세스(NotificationListenerService) 권한을 얻기 위한 리스너 서비스.
 *
 * 실제 재생 정보/제어는 MainActivity 가 MediaSessionManager + MediaController 로 처리하고,
 * 이 서비스는 알림 액세스가 켜져 있는 동안 미디어 관련 알림이 올 때 MainActivity 에게
 * "지금 상태를 다시 읽어라"는 신호만 보낸다. (메타데이터를 여기서 보관하지 않는다.)
 */
class MediaNotificationListener : NotificationListenerService() {

    companion object {
        /** MainActivity 가 onResume/onPause 때 등록/해제하는 콜백 */
        @Volatile
        var onMediaEvent: (() -> Unit)? = null

        /** 미디어 상태가 바뀌었을 가능성이 있을 때 호출 */
        fun notifyEvent() {
            val cb = onMediaEvent ?: return
            try {
                cb()
            } catch (_: Throwable) {
                // WebView/Activity 가 이미 정리된 경우 등 — 무시
            }
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        notifyEvent()
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        notifyEvent()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        super.onNotificationPosted(sbn)
        if (sbn != null && isMediaRelated(sbn)) notifyEvent()
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        super.onNotificationRemoved(sbn)
        if (sbn != null && isMediaRelated(sbn)) notifyEvent()
    }

    private fun isMediaRelated(sbn: StatusBarNotification): Boolean {
        val n = sbn.notification ?: return false
        if (n.category == Notification.CATEGORY_TRANSPORT) return true
        val extras = n.extras ?: return false
        return extras.containsKey(Notification.EXTRA_MEDIA_SESSION) ||
            extras.containsKey("android.media.session.MediaController")
    }
}
