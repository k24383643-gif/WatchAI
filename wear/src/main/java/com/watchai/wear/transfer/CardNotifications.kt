package com.watchai.wear.transfer

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.watchai.wear.MainActivity
import com.watchai.wear.R

object CardNotifications {
    fun show(context: Context, count: Int) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("new_cards", "Новые карточки", NotificationManager.IMPORTANCE_DEFAULT))
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notification = NotificationCompat.Builder(context, "new_cards").setSmallIcon(R.drawable.ic_watch_ai)
            .setContentTitle("Watch AI: получено $count карточек").setContentText("Нажмите, чтобы читать на часах")
            .setContentIntent(open).setAutoCancel(true).addAction(0, "Открыть", open).build()
        try { NotificationManagerCompat.from(context).notify(100, notification) } catch (_: SecurityException) { }
    }
}
