package app.contained

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log

/** Keeps the phone from pausing the app during long work, such as watching a video, when the screen goes off. */
class WorkService : Service() {
    private var awake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "Work in progress", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val shown = Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(intent?.getStringExtra(TITLE) ?: "Working").setContentIntent(open).setOngoing(true).build()
        try {
            if (Build.VERSION.SDK_INT >= 34) startForeground(1, shown, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE) else startForeground(1, shown)
        } catch (e: IllegalStateException) {
            Log.w("Contained", "work service", e)
            stopSelf()
            return START_NOT_STICKY
        }
        if (awake == null) awake = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "contained:work").apply { acquire(6 * 60 * 60 * 1000L) }
        return START_NOT_STICKY
    }

    override fun onDestroy() { awake?.takeIf { it.isHeld }?.release() }

    companion object {
        private const val CHANNEL = "work"
        private const val TITLE = "title"

        fun start(context: Context, title: String) {
            // Android refuses this when the app isn't on screen. The work still runs, just without the protection.
            // startForegroundService would crash the app if the work ended before the service was up.
            try { context.startService(Intent(context, WorkService::class.java).putExtra(TITLE, title)) }
            catch (e: IllegalStateException) { Log.w("Contained", "work service", e) }
        }

        fun stop(context: Context) { context.stopService(Intent(context, WorkService::class.java)) }
    }
}
