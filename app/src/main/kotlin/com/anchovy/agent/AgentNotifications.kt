package com.anchovy.agent

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat

/** A persistent "Running / Stop" notification so the agent can be stopped from inside any app. */
object AgentNotifications {
    private const val CHANNEL_ID = "agent_running"
    private const val RESULT_CHANNEL_ID = "agent_result"
    private const val NOTIFICATION_ID = 1

    fun showRunning(context: Context) {
        val manager = NotificationManagerCompat.from(context)
        if (!canNotify(context)) return
        val t = Language.from(SettingsStore.load(context).language).strings
        manager.createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
                .setName(t.channelTasks)
                .setShowBadge(false)
                .build()
        )
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val stop = PendingIntent.getService(
            context,
            0,
            Intent(context, AgentAccessibilityService::class.java).setAction(AgentAccessibilityService.ACTION_STOP),
            flags
        )
        val open = context.packageManager.getLaunchIntentForPackage(context.packageName)
        val contentIntent = open?.let {
            PendingIntent.getActivity(context, 1, it, flags)
        }
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(t.runningTitle)
            .setContentText(t.runningText)
            .setOngoing(true)
            .setAutoCancel(false)
            .setContentIntent(contentIntent)
            .addAction(0, t.stop, stop)
            .build()
        manager.notify(NOTIFICATION_ID, notification)
    }

    /** Posted when a task ends, so the user learns the result without watching the phone. */
    fun showFinished(context: Context, done: Boolean, message: String) {
        if (!canNotify(context)) return
        val manager = NotificationManagerCompat.from(context)
        val t = Language.from(SettingsStore.load(context).language).strings
        manager.createNotificationChannel(
            NotificationChannelCompat.Builder(RESULT_CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_DEFAULT)
                .setName(t.channelResults)
                .setShowBadge(false)
                .build()
        )
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val open = context.packageManager.getLaunchIntentForPackage(context.packageName)
        val contentIntent = open?.let { PendingIntent.getActivity(context, 1, it, flags) }
        val title = if (done) t.finishedTitle else t.stoppedTitle
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(message.ifBlank { t.tapToSee })
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setAutoCancel(true)
            .setContentIntent(contentIntent)
            .build()
        // Reuses the running notification's id, so it replaces it.
        manager.notify(NOTIFICATION_ID, notification)
    }

    private fun canNotify(context: Context): Boolean {
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return false
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        return true
    }

    fun cancel(context: Context) {
        NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)
    }
}
