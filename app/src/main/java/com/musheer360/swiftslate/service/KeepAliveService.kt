package com.musheer360.swiftslate.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.musheer360.swiftslate.MainActivity
import com.musheer360.swiftslate.R

/**
 * Foreground service that exists only to keep the accessibility service's process alive.
 *
 * A recents swipe is two-stage in AOSP: ActivityTaskSupervisor.killTaskProcessesIfPossible()
 * spares processes with a foreground service, and even a listed process is killed immediately
 * only when it is background with no receivers and no started services
 * (ActivityManagerService.killProcessesForRemovedTask). An accessibility-only process is usually
 * not background, so the swipe tends to defer the kill rather than skip it. This service makes
 * it skip stage one. Same trick as Termux, same limits.
 *
 * START_STICKY on purpose: unlike a terminal session, a dead keep-alive has nothing to preserve,
 * so let the system restart it.
 */
class KeepAliveService : Service() {

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    /**
     * startForeground() is deliberately here and guarded: it is what throws
     * ForegroundServiceStartNotAllowedException or SecurityException on a background restart,
     * and an uncaught throw would take the shared accessibility process down with it.
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Notification Stop action. The service is already running when this exists, so there is
        // no startForegroundService() deadline to miss on this path.
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            startForeground(NOTIFICATION_ID, buildNotification())
        } catch (e: Exception) {
            Log.w(TAG, "Foreground start failed", e)
            stopSelf()
            return START_NOT_STICKY
        }
        // Handles a sticky restart after the user turned the accessibility service off.
        if (!isAccessibilityEnabled(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        @Suppress("DEPRECATION")
        stopForeground(true)
        super.onDestroy()
    }

    private fun buildNotification(): android.app.Notification {
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, KeepAliveService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.keep_alive_title))
            .setContentText(getString(R.string.keep_alive_text))
            .setContentIntent(openApp)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                getString(R.string.keep_alive_stop),
                stop
            )
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.keep_alive_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.keep_alive_channel_desc)
            }
        )
    }

    companion object {
        private const val CHANNEL_ID = "keep_alive"
        private const val NOTIFICATION_ID = 1001
        private const val TAG = "KeepAliveService"
        private const val ACTION_STOP = "com.musheer360.swiftslate.action.STOP_KEEP_ALIVE"

        /**
         * Starts the service while the accessibility service is enabled and stops it when it is
         * not, so the notification cannot outlive the feature it protects.
         */
        fun sync(context: Context) {
            if (!isAccessibilityEnabled(context)) {
                stop(context)
                return
            }
            try {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, KeepAliveService::class.java)
                )
            } catch (_: Exception) {
                // Android 12+ denies foreground service starts from the background
                // (ForegroundServiceStartNotAllowedException). The accessibility process stays
                // alive regardless; MainActivity retries this the next time the UI is visible.
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, KeepAliveService::class.java))
        }

        private fun isAccessibilityEnabled(context: Context): Boolean {
            // Reads the user's setting directly instead of AccessibilityManager, so it also
            // works while the accessibility service is not bound (sticky restart, cold start).
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            val me = ComponentName(context, AssistantService::class.java)
            return enabled.split(':').any { ComponentName.unflattenFromString(it) == me }
        }
    }
}
