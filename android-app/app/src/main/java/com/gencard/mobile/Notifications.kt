package com.gencard.mobile

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat

/** Notification channels + helpers for background jobs. */
object Notifications {
    const val CH_JOBS = "jobs"
    const val CH_MODELS = "models"

    const val ID_MODEL_DL = 1001
    const val ID_CREATE = 1002
    const val ID_READ = 1003
    const val ID_CARDS = 1004

    fun ensureChannels(ctx: Context) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CH_JOBS, "Conversion jobs", NotificationManager.IMPORTANCE_LOW)
                .apply { description = "Progress of HTML/JSON → image/PDF and PDF/OCR jobs" }
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_MODELS, "Model downloads", NotificationManager.IMPORTANCE_LOW)
                .apply { description = "One-time OCR language pack downloads into local storage" }
        )
    }

    /** Builds (without posting) a progress notification — for ForegroundInfo. */
    fun buildProgress(ctx: Context, channel: String, title: String, text: String): android.app.Notification =
        base(ctx, channel, title, text)
            .setProgress(100, 0, true)
            .build()

    fun progress(
        ctx: Context,
        channel: String,
        id: Int,
        title: String,
        text: String
    ) {
        val n = buildProgress(ctx, channel, title, text)
        notifySafely(ctx, id, n)
    }

    fun percent(
        ctx: Context,
        channel: String,
        id: Int,
        title: String,
        text: String,
        pct: Int
    ) {
        val n = base(ctx, channel, title, text)
            .setProgress(100, pct.coerceIn(0, 100), false)
            .build()
        notifySafely(ctx, id, n)
    }

    fun done(ctx: Context, id: Int, title: String, text: String) {
        val n = base(ctx, CH_JOBS, title, text)
            .setOngoing(false)
            .setProgress(0, 0, false)
            .build()
        notifySafely(ctx, id, n)
    }

    private fun base(ctx: Context, channel: String, title: String, text: String): NotificationCompat.Builder {
        val pi = PendingIntent.getActivity(
            ctx, 0,
            Intent(ctx, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(ctx, channel)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pi)
    }

    private fun notifySafely(ctx: Context, id: Int, n: android.app.Notification) {
        try {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(id, n)
        } catch (_: SecurityException) {
            // POST_NOTIFICATIONS not granted — jobs still run, just silently.
        }
    }
}
