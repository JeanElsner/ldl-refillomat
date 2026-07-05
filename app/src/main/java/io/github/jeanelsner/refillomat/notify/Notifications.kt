/*
 * Notification channel and helpers — the Android counterpart of the
 * desktop app's tray-icon notifications.
 */
package io.github.jeanelsner.refillomat.notify

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import io.github.jeanelsner.refillomat.MainActivity
import io.github.jeanelsner.refillomat.R
import io.github.jeanelsner.refillomat.api.DataStatus

object Notifications {

    private const val CHANNEL_ID = "refillomat"
    private const val NOTIFICATION_ID_REFILL = 1
    private const val NOTIFICATION_ID_ERROR = 2

    fun ensureChannel(context: Context) {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "refillomat",
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = "Refill confirmations and errors"
        }
        context.getSystemService(NotificationManager::class.java)
            .createNotificationChannel(channel)
    }

    fun notifyRefill(context: Context, status: DataStatus) {
        val left = status.refill?.left ?: return
        notify(
            context,
            NOTIFICATION_ID_REFILL,
            title = "1 GB refill booked",
            text = "Refillable data is back at %.2f GB.".format(left),
        )
    }

    fun notifyError(context: Context, message: String) {
        notify(context, NOTIFICATION_ID_ERROR, title = "refillomat error", text = message)
    }

    private fun notify(context: Context, id: Int, title: String, text: String) {
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) {
            return // permission not granted — the status screen still shows everything
        }
        ensureChannel(context)
        val contentIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(contentIntent)
            .setAutoCancel(true)
            .build()
        try {
            manager.notify(id, notification)
        } catch (e: SecurityException) {
            // POST_NOTIFICATIONS revoked between the check and the call — ignore.
        }
    }
}
