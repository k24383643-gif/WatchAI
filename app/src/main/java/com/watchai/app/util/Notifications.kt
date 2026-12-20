package com.watchai.app.util

import android.Manifest
import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.watchai.app.MainActivity
import com.watchai.app.R
import com.watchai.app.mode.ModeActionReceiver

class Notifications(private val context: Context) {
    private val manager = context.getSystemService(NotificationManager::class.java)
    init {
        manager.createNotificationChannel(NotificationChannel("watch_mode", "Режим Watch AI", NotificationManager.IMPORTANCE_LOW))
        manager.createNotificationChannel(NotificationChannel("watch_results", "Готовые карточки", NotificationManager.IMPORTANCE_DEFAULT))
    }
    private fun canNotify() = ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    private fun open() = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    fun mode(enabled: Boolean) {
        if (!enabled) { manager.cancel(1); return }
        if (!canNotify()) return
        val stop = PendingIntent.getBroadcast(context, 0, Intent(context, ModeActionReceiver::class.java), PendingIntent.FLAG_IMMUTABLE)
        manager.notify(1, NotificationCompat.Builder(context, "watch_mode")
            .setSmallIcon(R.drawable.ic_watch_ai).setContentTitle("Watch AI включён")
            .setContentText("Новые фото камеры отправляются в Gemini. В фоне возможна задержка.")
            .setContentIntent(open()).setOngoing(true).setSilent(true)
            .addAction(0, "Выключить", stop).build())
    }
    fun completed(jobId: Long, count: Int) {
        if (!canNotify()) return
        manager.notify((jobId % 1_000_000 + 100).toInt(), NotificationCompat.Builder(context, "watch_results")
            .setSmallIcon(R.drawable.ic_watch_ai).setContentTitle("Watch AI: создано $count карточек")
            .setContentText("Альбом Watch AI в галерее").setContentIntent(open()).setAutoCancel(true).build())
    }
}
