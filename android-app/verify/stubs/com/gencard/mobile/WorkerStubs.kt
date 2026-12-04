package com.gencard.mobile.work

import android.content.Context
import android.net.Uri
import java.io.File

// ── App worker stubs (compile-check only) ────────────────────────────────
// CreateJobWorker stays a stub (not part of the DKR compile set); the real
// ReadJobWorker / CardsJobWorker / ModelDownloadWorker are compiled.

object CreateJobWorker {
    const val UNIQUE_NAME = "job-create"
    fun enqueue(
        ctx: Context,
        kind: String,
        fromUri: Boolean,
        uri: Uri?,
        contentFile: File?,
        width: Int,
        png: Boolean,
        pdf: Boolean
    ) {}
}

// The real CardsJobWorker is excluded from the local compile set (it pulls in
// CardSpec's android.text StaticLayout stack); MainActivity only calls these:
object CardsJobWorker {
    const val UNIQUE_NAME = "job-cards"
    fun enqueue(ctx: Context, uri: Uri, topic: String, count: Int) {}
}
