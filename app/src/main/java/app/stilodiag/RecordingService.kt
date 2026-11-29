package app.stilodiag

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat

/** Keeps the phone awake and the app alive while recording with the screen off. The work itself is in Controller. */
class RecordingService : Service() {
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startInForeground()
        val controller = (application as VehicleApp).controller
        if (intent?.action == ACTION_STOP) controller.stopRecording()
        if (controller.state.value.recording == null) {
            stopSelf() // stopped from the notification, or ended before the service got going
            return START_NOT_STICKY
        }
        if (wake == null) {
            wake = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "VehicleDiag:recording").apply { acquire(6 * 3600_000L) }
            @Suppress("DEPRECATION") // the replacement mode only works with the screen on
            wifi = applicationContext.getSystemService(WifiManager::class.java)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "VehicleDiag:recording").apply { acquire() }
        }
        return START_NOT_STICKY
    }

    private fun startInForeground() {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("rec", tr("Snimanje"), NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(
            this, 1, Intent(this, RecordingService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE
        )
        val n = NotificationCompat.Builder(this, "rec")
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(tr("VehicleDiag snima podatke"))
            .setContentText(tr("Radi i kad je ekran ugašen"))
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(0, tr("Zaustavi"), stop)
            .build()
        ServiceCompat.startForeground(this, 1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
    }

    override fun onDestroy() {
        wake?.let { if (it.isHeld) it.release() }
        wifi?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    private companion object {
        const val ACTION_STOP = "stop"
    }
}
