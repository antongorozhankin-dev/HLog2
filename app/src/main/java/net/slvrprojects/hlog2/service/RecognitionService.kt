package net.slvrprojects.hlog2.service

import android.annotation.SuppressLint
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
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import net.slvrprojects.hlog2.Hlog2Application
import net.slvrprojects.hlog2.R
import net.slvrprojects.hlog2.core.RecognitionCore
import net.slvrprojects.hlog2.ui.MainActivity

/**
 * Keeps the process alive while the QSO recognition screen is listening.
 * All recognition logic itself lives in the injected [RecognitionCore].
 */
class RecognitionService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val core: RecognitionCore
        get() = (application as Hlog2Application).container.recognitionCore
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Log.d(TAG, "RecognitionService: onCreate")
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        Log.d(TAG, "RecognitionService: onStartCommand action=$action startId=$startId")
        when (action) {
            ACTION_STOP -> stopRecognition()
            else -> startRecognition()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        Log.d(TAG, "RecognitionService: onDestroy")
        core.requestStop()
        releaseWakeLock()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startRecognition() {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else {
            0
        }
        Log.d(TAG, "RecognitionService: startForeground")
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(),
            type,
        )
        acquireWakeLock()
        serviceScope.launch {
            if (!core.start()) {
                Log.e(TAG, "RecognitionService: RecognitionCore.start failed")
                releaseWakeLock()
                ServiceCompat.stopForeground(this@RecognitionService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun stopRecognition() {
        Log.d(TAG, "RecognitionService: stopRecognition")
        serviceScope.launch {
            core.stop()
            releaseWakeLock()
            ServiceCompat.stopForeground(this@RecognitionService, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun buildNotification() = NotificationCompat.Builder(this, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_mic)
        .setContentTitle(getString(R.string.recognition_notification_title))
        .setContentText(getString(R.string.recognition_notification_text))
        .setOngoing(true)
        .setSilent(true)
        .setCategory(NotificationCompat.CATEGORY_SERVICE)
        .setPriority(NotificationCompat.PRIORITY_LOW)
        .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
        .setContentIntent(
            PendingIntent.getActivity(
                this,
                0,
                Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            ),
        )
        .addAction(
            R.drawable.ic_stop,
            getString(R.string.action_stop),
            PendingIntent.getService(
                this,
                1,
                Intent(this, RecognitionService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            ),
        )
        .build()

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.recognition_notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.recognition_notification_channel_desc)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = powerManager
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "hlog2:recognition")
            .apply {
                setReferenceCounted(false)
                acquire()
            }
        Log.d(TAG, "RecognitionService: wake lock acquired")
    }

    private fun releaseWakeLock() {
        wakeLock?.let { lock -> if (lock.isHeld) lock.release() }
        wakeLock = null
    }

    companion object {
        private const val TAG = "Hlog2"
        private const val CHANNEL_ID = "recognition"
        private const val NOTIFICATION_ID = 2
        private const val ACTION_START = "net.slvrprojects.hlog2.RECOGNITION_START"
        private const val ACTION_STOP = "net.slvrprojects.hlog2.RECOGNITION_STOP"

        fun start(context: Context) {
            Log.d(TAG, "RecognitionService.start() from ${context.javaClass.simpleName}")
            ContextCompat.startForegroundService(
                context,
                Intent(context, RecognitionService::class.java).setAction(ACTION_START),
            )
        }

        fun stop(context: Context) {
            Log.d(TAG, "RecognitionService.stop() from ${context.javaClass.simpleName}")
            context.startService(
                Intent(context, RecognitionService::class.java).setAction(ACTION_STOP),
            )
        }
    }
}
