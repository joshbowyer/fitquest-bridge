package com.fitquest.bridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.text.format.DateUtils
import androidx.core.app.NotificationCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Foreground service that hosts the FitFileObserver. Started by
 * the SettingsActivity after a successful login (or directly on
 * BOOT_COMPLETED via a BroadcastReceiver — TODO if we want auto-
 * start). Runs until the user explicitly signs out.
 *
 * The notification shows:
 *  - whether the watcher is currently active
 *  - the last upload timestamp
 *  - the most recent error, if any
 *
 * Tapping the notification opens the SettingsActivity.
 */
class BridgeService : Service() {

    private lateinit var observer: FitFileObserver
    private lateinit var settings: Settings

    override fun onCreate() {
        super.onCreate()
        settings = Settings.get(this)
        observer = FitFileObserver(this, settings, BridgeApi(settings))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // startForeground() requires a valid notification + channel.
        // We build the initial idle-state notification, then start
        // the observer. The observer calls back into
        // updateNotificationProgress(0, 0) to keep this fresh; the
        // ticker refreshes every 60s.
        startForeground(NOTIF_ID, buildNotification("Watching for new FITs…", 0, 0))
        observer.start()
        startNotifTicker()
        return START_STICKY
    }

    /**
     * Hook for [FitFileObserver] to surface upload progress in
     * the notification. Called at the start of every batch
     * (current=1, total=N), after every successful upload
     * (current++), and when the batch ends (current=0, total=0).
     */
    fun onUploadProgress(current: Int, total: Int) {
        updateNotificationProgress(current, total)
    }

    override fun onDestroy() {
        observer.stop()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private val tickerHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val tickerRunnable = object : Runnable {
        override fun run() {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            // Re-derive the subtext on every tick so we surface
            // "permission revoked" / "no files found" states that
            // happen while the app is backgrounded. A user who
            // flips the All-files-access toggle off in system
            // Settings while the bridge is in the background
            // would otherwise see the same "✓ granted" forever
            // — the bridge's onResume check is the only way
            // it knew, and that only fires when the user opens
            // the app.
            val sub = if (!settings.hasStoragePermission()) {
                "✗ Storage permission missing — open FitQuestBridge and grant it"
            } else if ((settings.lastErrorMessage ?: "").isNotEmpty()) {
                "⚠ ${settings.lastErrorMessage}"
            } else {
                "Watching for new FITs…"
            }
            nm.notify(NOTIF_ID, buildNotification(sub))
            tickerHandler.postDelayed(this, 60_000L)
        }
    }
    private fun startNotifTicker() {
        tickerHandler.removeCallbacks(tickerRunnable)
        tickerHandler.postDelayed(tickerRunnable, 5_000L)
    }

    private fun buildNotification(sub: String, progressCurrent: Int = 0, progressTotal: Int = 0): Notification {
        ensureChannel()
        val tapIntent = Intent(this, SettingsActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val tapPi = PendingIntent.getActivity(this, 0, tapIntent, flags)

        val lastUpload = settings.lastUploadAt
        val lastError = settings.lastErrorMessage
        val formattedLastUpload = if (lastUpload > 0) {
            val rel = DateUtils.getRelativeTimeSpanString(
                lastUpload,
                System.currentTimeMillis(),
                DateUtils.MINUTE_IN_MILLIS,
            )
            "Last upload: $rel"
        } else "No uploads yet"

        // Compose the content text. When progressTotal > 0, we're
        // mid-batch and the progress bar drives the "X of Y" copy.
        // Otherwise we're idle and the last-upload timestamp is
        // the most useful thing to surface.
        val contentText = when {
            progressTotal > 0 -> "Uploading $progressCurrent of $progressTotal files…"
            lastError != null -> "⚠ $lastError · $formattedLastUpload"
            else -> formattedLastUpload
        }

        val b = NotificationCompat.Builder(this, CHANNEL_ID)
            // Neutral sync glyph (Material) for the persistent
            // "watching" notification. We previously used the
            // system upload arrow which implied an active upload
            // is always in progress — misleading when the watcher
            // is idle 99% of the time. The icon stays the same
            // for the lifetime of the notification; we don't
            // bother swapping to an upload glyph during the
            // brief upload window because it would only flash
            // for a second or two.
            .setSmallIcon(R.drawable.ic_sync)
            .setContentTitle("FitQuestBridge")
            .setContentText(contentText)
            .setSubText(sub)
            .setOngoing(true)
            .setContentIntent(tapPi)
            .setPriority(NotificationCompat.PRIORITY_LOW)
        if (progressTotal > 0) {
            b.setProgress(progressTotal, progressCurrent, false)
        }
        return b.build()
    }

    /**
     * Show a progress bar in the notification. Called by the
     * observer before each batch of uploads and after each
     * successful POST. progressTotal is 0 to revert to the
     * idle "watching" state.
     */
    private fun updateNotificationProgress(current: Int, total: Int) {
        val sub = if (!settings.hasStoragePermission()) {
            "✗ Storage permission missing — open FitQuestBridge and grant it"
        } else if ((settings.lastErrorMessage ?: "").isNotEmpty()) {
            "⚠ ${settings.lastErrorMessage}"
        } else if (total > 0) {
            "Watching for new FITs…"
        } else {
            "Watching for new FITs…"
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(sub, current, total))
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val ch = NotificationChannel(
            CHANNEL_ID,
            "FitQuest upload watcher",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Persistent notification while the bridge is uploading FIT files"
            setShowBadge(false)
        }
        nm.createNotificationChannel(ch)
    }

    companion object {
        const val CHANNEL_ID = "fitquest_bridge_uploads"
        const val NOTIF_ID = 5821

        fun start(context: Context) {
            val intent = Intent(context, BridgeService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, BridgeService::class.java))
        }
    }
}