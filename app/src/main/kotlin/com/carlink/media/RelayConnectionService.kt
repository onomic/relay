package com.carlink.media

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.carlink.MainActivity
import com.carlink.R

private const val TAG = "RELAY_SERVICE"

/**
 * Minimal foreground service keeping the USB adapter session alive when Relay is
 * backgrounded or during reconnects. Zero Media3 / AAOS dependencies.
 */
class RelayConnectionService : Service() {
    private var isForeground = false
    private val foregroundLock = Any()

    override fun onCreate() {
        super.onCreate()
        instance = this
        createNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        when (intent?.action) {
            ACTION_START_FOREGROUND -> startForegroundMode()
            ACTION_STOP_FOREGROUND -> {
                stopForegroundMode()
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopForegroundMode()
        instance = null
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        val channel =
            NotificationChannel(
                NOTIFICATION_CHANNEL_ID,
                "Relay Connection",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Keeps wireless adapter connection active"
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val contentIntent =
            PendingIntent.getActivity(
                this,
                0,
                Intent(this, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        return NotificationCompat
            .Builder(this, NOTIFICATION_CHANNEL_ID)
            .setContentTitle("Relay")
            .setContentText("Wireless adapter active")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setOngoing(true)
            .setSilent(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(contentIntent)
            .build()
    }

    private fun startForegroundMode() {
        synchronized(foregroundLock) {
            if (isForeground) return
            try {
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    buildNotification(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
                )
                isForeground = true
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start foreground: ${e.message}")
            }
        }
    }

    private fun stopForegroundMode() {
        synchronized(foregroundLock) {
            if (!isForeground) return
            try {
                stopForeground(STOP_FOREGROUND_REMOVE)
                isForeground = false
            } catch (e: Exception) {
                Log.e(TAG, "Failed to stop foreground: ${e.message}")
            }
        }
    }

    companion object {
        private const val NOTIFICATION_CHANNEL_ID = "relay_connection"
        private const val NOTIFICATION_ID = 1001
        private const val ACTION_START_FOREGROUND = "com.relay.drive.START_FGS"
        private const val ACTION_STOP_FOREGROUND = "com.relay.drive.STOP_FGS"

        @Volatile
        private var instance: RelayConnectionService? = null

        fun startConnectionForeground(context: Context) {
            try {
                val intent =
                    Intent(context, RelayConnectionService::class.java).apply {
                        action = ACTION_START_FOREGROUND
                    }
                context.startForegroundService(intent)
            } catch (e: Exception) {
                Log.w(TAG, "startConnectionForeground ignored: ${e.message}")
            }
        }

        fun stopConnectionForeground(context: Context) {
            val running = instance
            if (running != null) {
                running.stopForegroundMode()
                running.stopSelf()
            } else {
                try {
                    context.stopService(Intent(context, RelayConnectionService::class.java))
                } catch (_: Exception) {
                }
            }
        }
    }
}
