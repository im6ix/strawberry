package ai.strawberry.notify

import ai.strawberry.MainActivity
import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import java.util.Collections

/** Posts scheduled-run chat updates and deep-links taps back to the bound chat. */
open class ScheduleNotifier(
    private val context: Context,
    private val presence: AppPresence,
) {

    private val postedIds: MutableSet<Int> = Collections.synchronizedSet(mutableSetOf())
    private val postedApprovalIds: MutableMap<Long, Int> = Collections.synchronizedMap(mutableMapOf())

    open fun notify(chatId: Long, title: String, body: String, id: Int) {
        if (!presence.shouldNotify(chatId)) return
        if (Build.VERSION.SDK_INT >= 33) {
            val granted = context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Scheduled updates",
                NotificationManager.IMPORTANCE_DEFAULT,
            )
            manager.createNotificationChannel(channel)
        }

        val intent = Intent(context, MainActivity::class.java).apply {
            putExtra(EXTRA_CHAT_ID, chatId)
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pending = PendingIntent.getActivity(
            context,
            id,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        @Suppress("DEPRECATION")
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, CHANNEL_ID)
        } else {
            Notification.Builder(context)
        }
        val notification = builder
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setContentIntent(pending)
            .setAutoCancel(true)
            .build()
        manager.notify(id, notification)
        postedIds += id
    }


    /** Posts an approval card notification with tap-through to its thread/approval. */
    open fun notifyApproval(
        threadId: Long,
        approvalId: Long,
        title: String,
        body: String,
    ) {
        if (!presence.shouldNotify(threadId)) return
        if (Build.VERSION.SDK_INT >= 33) {
            val granted = context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                APPROVAL_CHANNEL_ID,
                "Approvals",
                NotificationManager.IMPORTANCE_DEFAULT,
            )
            manager.createNotificationChannel(channel)
        }
        val notificationId = APPROVAL_NOTIFICATION_BASE + (approvalId % 100_000_000L).toInt()
        val intent = Intent(context, MainActivity::class.java).apply {
            putExtra(EXTRA_CHAT_ID, threadId)
            putExtra(EXTRA_APPROVAL_ID, approvalId)
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pending = PendingIntent.getActivity(
            context,
            notificationId,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        @Suppress("DEPRECATION")
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, APPROVAL_CHANNEL_ID)
        } else {
            Notification.Builder(context)
        }
        val notification = builder
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setContentIntent(pending)
            .setAutoCancel(true)
            .build()
        manager.notify(notificationId, notification)
        postedApprovalIds[approvalId] = notificationId
        postedIds += notificationId
    }

    /** Clears one approval's notification after it was answered, cancelled, or expired. */
    fun cancelApproval(approvalId: Long) {
        val notificationId = postedApprovalIds.remove(approvalId)
            ?: (APPROVAL_NOTIFICATION_BASE + (approvalId % 100_000_000L).toInt())
        postedIds.remove(notificationId)
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.cancel(notificationId)
    }

    fun cancelAll() {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        postedApprovalIds.clear()
        val ids = synchronized(postedIds) {
            postedIds.toList().also { postedIds.clear() }
        }
        ids.forEach { manager.cancel(it) }
    }

    companion object {
        const val EXTRA_CHAT_ID = "ai.strawberry.CHAT_ID"
        const val EXTRA_APPROVAL_ID = "ai.strawberry.APPROVAL_ID"
        const val CHANNEL_ID = "scheduled_updates"
        const val APPROVAL_CHANNEL_ID = "approvals"
        private const val APPROVAL_NOTIFICATION_BASE = 0x40000000
    }
}
