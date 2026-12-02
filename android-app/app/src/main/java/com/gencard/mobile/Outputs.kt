package com.gencard.mobile

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File

/** Output folders + publishing finished files to the public Downloads collection. */
object Outputs {

    fun outputsDir(ctx: Context): File =
        File(ctx.getExternalFilesDir(null), "outputs")

    fun ensureDirs(ctx: Context) {
        outputsDir(ctx).mkdirs()
    }

    fun uniqueName(prefix: String, ext: String): String {
        val ts = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US)
            .format(java.util.Date())
        val safePrefix = prefix.replace(Regex("[^A-Za-z0-9._-]+"), "-").take(48)
        return "$safePrefix-$ts.$ext"
    }

    /**
     * Copy a finished file into the shared Downloads collection so users see
     * it in Files/Gallery apps (API 29+; on older devices the app-local
     * outputs folder is still browsable via any file manager).
     */
    fun publishToDownloads(ctx: Context, file: File, mime: String): Uri? {
        if (Build.VERSION.SDK_INT < 29) return null
        val resolver = ctx.contentResolver
        val cv = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/GenCard")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: return null
        return try {
            resolver.openOutputStream(uri)?.use { out ->
                file.inputStream().use { it.copyTo(out) }
            }
            val done = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            resolver.update(uri, done, null, null)
            uri
        } catch (e: Exception) {
            try { resolver.delete(uri, null, null) } catch (_: Exception) {}
            null
        }
    }
}
