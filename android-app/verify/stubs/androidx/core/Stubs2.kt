package androidx.core.app

import android.app.Notification
import android.app.PendingIntent
import android.content.Context

// ── Minimal NotificationCompat stubs (compile-check only, NOT shipped) ───

object NotificationCompat {
    class Builder(private val ctx: Context, private val channel: String) {
        fun setSmallIcon(resId: Int): Builder = this
        fun setContentTitle(title: CharSequence?): Builder = this
        fun setContentText(text: CharSequence?): Builder = this
        fun setOngoing(ongoing: Boolean): Builder = this
        fun setOnlyAlertOnce(only: Boolean): Builder = this
        fun setContentIntent(pi: PendingIntent?): Builder = this
        fun setProgress(max: Int, progress: Int, indeterminate: Boolean): Builder = this
        fun build(): Notification = Notification()
    }
}
