package com.ezhou.adbconnect.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.ezhou.adbconnect.MetricEvent
import com.ezhou.adbconnect.Metrics
import com.ezhou.adbconnect.NetworkGate
import com.ezhou.adbconnect.R
import com.ezhou.adbconnect.StayAwake
import com.ezhou.adbconnect.net.LanHttpServer

/** Also hardcoded in tools/, which has to find the phone before it can ask it anything. */
const val LISTEN_PORT = 47821

// The service notice is hidden by its channel, not by withholding POST_NOTIFICATIONS: One UI refuses
// ACQUIRE_CAUSES_WAKEUP from any app whose notifications are blocked ("Screen on NOT allowed for
// notification blocked apps"), so StayAwake's wake needs the permission granted. A channel created
// at IMPORTANCE_NONE starts out blocked; channel importance is frozen once created, so the hidden
// channel needs its own id and the visible legacy one is deleted.
private const val CHANNEL_ID = "adbconnect_service_hidden"
private const val LEGACY_CHANNEL_ID = "adbconnect_service"
private const val NOTIFICATION_ID = 1

/**
 * Keeps the listener alive. A foreground service because Android kills a background one's process on
 * a whim, and the point is that the socket still answers when wireless debugging has silently died
 * and nothing else can reach the phone.
 */
class AdbControlService : Service() {

    private lateinit var server: LanHttpServer

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForegroundNotification()
        Metrics.record(applicationContext, MetricEvent.SERVICE_START)
        server = LanHttpServer(
            port = LISTEN_PORT,
            onListenFailed = { Metrics.record(applicationContext, MetricEvent.SERVICE_BIND_FAILED) },
            handle = controlEndpoints(applicationContext),
        ).apply { start() }
        KeepAliveJob.schedule(applicationContext)
        StayAwake.reconcile(applicationContext)
        NetworkGate.register(applicationContext)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        server.stop()
        NetworkGate.unregister(applicationContext)
        super.onDestroy()
    }

    private fun startForegroundNotification() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.deleteNotificationChannel(LEGACY_CHANNEL_ID)
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_NONE,
            ),
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_channel_name))
            .setContentText("Listening on port $LISTEN_PORT")
            .setSmallIcon(R.drawable.ic_notification)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setOngoing(true)
            .build()
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
        )
    }
}
