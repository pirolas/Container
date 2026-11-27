package studio.mpcperformance.engine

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
import androidx.core.app.ServiceCompat
import studio.mpcperformance.ui.MainActivity

/**
 * Foreground service held while recording: keeps the process at foreground priority (camera and network
 * keep running if the screen turns off) and shows the ongoing-recording notification.
 */
class RecordingService : Service() {
    private var wake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Registrazione", NotificationManager.IMPORTANCE_LOW))
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle("MPC Performance Studio")
            .setContentText("Registrazione in corso")
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
        val mic = intent?.getBooleanExtra(EXTRA_MIC, false) == true
        val type = if (android.os.Build.VERSION.SDK_INT >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or (if (mic) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0) else 0
        runCatching { ServiceCompat.startForeground(this, 1, n, type) }
        if (wake == null) {
            wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mpcstudio:rec").apply { acquire(6 * 3600 * 1000L) }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        wake?.let { if (it.isHeld) it.release() }
        wake = null
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "rec"
        private const val EXTRA_MIC = "mic"
        fun start(ctx: Context, mic: Boolean) {
            ctx.startForegroundService(Intent(ctx, RecordingService::class.java).putExtra(EXTRA_MIC, mic))
        }
        fun stop(ctx: Context) { ctx.stopService(Intent(ctx, RecordingService::class.java)) }
    }
}
