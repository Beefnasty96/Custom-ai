package app.contained.maps

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import app.contained.MainActivity

/** Keeps the app going while it fetches property records, which takes minutes for the largest counties. */
class LotsService : Service() {
    private val awake by lazy { getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "contained:lots") }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(CHANNEL, "Property lines", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val shown = Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.stat_sys_download).setContentTitle("Getting property lines").setContentIntent(open).setOngoing(true).build()
        try {
            startForeground(3, shown, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            if (!awake.isHeld) awake.acquire(3 * 3_600_000L)
        } catch (e: RuntimeException) {
            // The rest comes the next time the app is open.
            Log.w("Contained", "lots service", e)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    /** Android allows this kind of work for some hours a day. What is here is kept, and the rest comes later. */
    override fun onTimeout(startId: Int, fgsType: Int) = stopSelf()

    override fun onDestroy() { if (awake.isHeld) awake.release() }

    companion object {
        private const val CHANNEL = "lots"
        fun start(context: Context) {
            try { context.startService(Intent(context, LotsService::class.java)) } catch (e: IllegalStateException) { Log.w("Contained", "lots service", e) }
        }
        fun stop(context: Context) { context.stopService(Intent(context, LotsService::class.java)) }
    }
}
