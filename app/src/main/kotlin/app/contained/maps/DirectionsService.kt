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
import android.util.Log
import app.contained.ContainedApp
import app.contained.MainActivity

/** Lets the app keep reading the GPS and speaking the turns with the screen off or another app in front. */
class DirectionsService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) { (application as ContainedApp).maps.end(); return START_NOT_STICKY }
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(CHANNEL, "Directions", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, DirectionsService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        val shown = Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.ic_dialog_map).setContentTitle("Giving directions")
            .setContentIntent(open).setOngoing(true).addAction(Notification.Action.Builder(null, "Stop", stop).build()).build()
        try { startForeground(2, shown, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION) } catch (e: RuntimeException) {
            // Directions still work while the app is on screen.
            Log.w("Contained", "directions service", e)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    companion object {
        private const val CHANNEL = "directions"
        private const val STOP = "stop"

        fun start(context: Context) {
            try { context.startService(Intent(context, DirectionsService::class.java)) } catch (e: IllegalStateException) { Log.w("Contained", "directions service", e) }
        }

        fun stop(context: Context) { context.stopService(Intent(context, DirectionsService::class.java)) }
    }
}
