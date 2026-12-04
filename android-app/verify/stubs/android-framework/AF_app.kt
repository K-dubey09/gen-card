package android.app

import android.content.Context
import android.content.Intent
import android.os.Bundle

// Framework stubs (compile-check only, NOT shipped).
open class Activity : Context() {
    open fun onCreate(savedInstanceState: Bundle?) {}
    open fun onStart() {}
    open fun onResume() {}
    open fun onPause() {}
    open fun onStop() {}
    open fun onDestroy() {}
    open fun onTrimMemory(level: Int) {}
    open fun onLowMemory() {}
    open fun setContentView(view: android.view.View) {}
    open fun setContentView(layoutResID: Int) {}
    open fun <T : android.view.View> findViewById(id: Int): T? = null
    open fun onBackPressed() {}
    open fun finish() {}
    open fun getIntent(): Intent = Intent()
    open fun isFinishing(): Boolean = false
}

open class Application : Context() {
    open fun onCreate() {}
    open fun onTrimMemory(level: Int) {}
    open fun onLowMemory() {}
}

class Notification

class NotificationChannel(id: String, name: CharSequence, importance: Int) {
    var description: CharSequence? = null
}

class NotificationManager {
    companion object {
        const val IMPORTANCE_LOW = 2
        const val IMPORTANCE_DEFAULT = 3
        const val IMPORTANCE_HIGH = 4
    }

    fun createNotificationChannel(channel: NotificationChannel) {}
    fun notify(id: Int, notification: Notification) {}
    fun cancel(id: Int) {}
}

class PendingIntent private constructor() {
    companion object {
        const val FLAG_IMMUTABLE = 0x4000000
        const val FLAG_UPDATE_CURRENT = 0x8000000
        fun getActivity(ctx: Context, requestCode: Int, intent: Intent, flags: Int): PendingIntent =
            PendingIntent()
    }
}
