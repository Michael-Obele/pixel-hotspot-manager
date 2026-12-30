package com.michaelobele.phm

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log

/**
 * Product foreground watch service (app process). Keeps the process alive so
 * the plugin poll loop can evaluate join/unknown alerts in the background.
 * Started/stopped by PhmPlugin according to background-watch, hotspot-on, and
 * persistent-notification settings.
 */
class PhmWatchService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm?.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Hotspot watch", NotificationManager.IMPORTANCE_LOW)
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val openApp = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val count = liveClientCount
        val text = if (count >= 0) "Watching hotspot clients · $count connected"
        else "Watching hotspot clients"
        val notification: Notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Pixel Hotspot Manager")
            .setContentText(text)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setOngoing(true)
            .setContentIntent(openApp)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notification)
        }
        Log.i(TAG, "PhmWatchService foreground ($text)")
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        Log.i(TAG, "PhmWatchService stopped")
        super.onDestroy()
    }

    companion object {
        private const val TAG = "PhmPlugin"
        private const val CHANNEL_ID = "phm-watch"
        private const val NOTIF_ID = 8801

        /** Latest known connected count, set by the plugin poll loop. */
        @Volatile
        var liveClientCount: Int = -1
    }
}
