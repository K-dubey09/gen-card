package androidx.work

import android.app.Notification
import android.content.Context

// ── Minimal WorkManager API stubs (compile-check only, NOT shipped) ──────

class Data(val map: Map<String, Any?>) {
    fun getString(key: String): String? = map[key] as? String
    fun getInt(key: String, def: Int): Int = (map[key] as? Int) ?: def
    fun getBoolean(key: String, def: Boolean): Boolean = (map[key] as? Boolean) ?: def
    fun getLong(key: String, def: Long): Long = (map[key] as? Long) ?: def
}

fun workDataOf(vararg pairs: Pair<String, Any?>): Data = Data(mapOf(*pairs))

class WorkerParameters

open class CoroutineWorker(
    appContext: Context,
    params: WorkerParameters
) {
    val applicationContext: Context = appContext
    val isStopped: Boolean = false
    val inputData: Data = Data(emptyMap())
    suspend fun setForeground(info: ForegroundInfo) {}
    suspend fun setProgress(data: Data) {}
    open suspend fun getForegroundInfo(): ForegroundInfo = ForegroundInfo(0, null)
    open suspend fun doWork(): Result = Result.success()
    enum class Result {
        SUCCESS, FAILURE, RETRY;
        companion object {
            fun success(data: Data? = null): Result = SUCCESS
            fun failure(): Result = FAILURE
            fun retry(): Result = RETRY
        }
    }
}

class ForegroundInfo(val id: Int, val notification: Notification?, val type: Int = 0)

enum class ExistingWorkPolicy { REPLACE, KEEP, APPEND, APPEND_OR_REPLACE }

class OneTimeWorkRequest {
    class Builder<T> {
        fun addTag(tag: String): Builder<T> = this
        fun setInputData(data: Data): Builder<T> = this
        fun build(): OneTimeWorkRequest = OneTimeWorkRequest()
    }
}

class OneTimeWorkRequestBuilder<T> {
    fun addTag(tag: String): OneTimeWorkRequestBuilder<T> = this
    fun setInputData(data: Data): OneTimeWorkRequestBuilder<T> = this
    fun build(): OneTimeWorkRequest = OneTimeWorkRequest()
}

class WorkInfo(
    val id: String,
    val state: State,
    val tags: Set<String> = emptySet(),
    val progress: Data = Data(emptyMap()),
    val outputData: Data = Data(emptyMap())
) {
    enum class State {
        ENQUEUED, RUNNING, SUCCEEDED, FAILED, BLOCKED, CANCELLED;
        val isFinished: Boolean get() = this in setOf(SUCCEEDED, FAILED, CANCELLED)
    }
}

class ListenableFuture<T> {
    fun get(): T = throw IllegalStateException("stub")
}

class WorkManager private constructor() {
    companion object {
        fun getInstance(ctx: Context): WorkManager = WorkManager()
    }
    fun <T : OneTimeWorkRequest> enqueueUniqueWork(name: String, policy: ExistingWorkPolicy, request: T) {}
    fun cancelUniqueWork(name: String) {}
    fun getWorkInfosForUniqueWork(name: String): ListenableFuture<List<WorkInfo>> = ListenableFuture()
    fun getWorkInfosByTag(tag: String): ListenableFuture<List<WorkInfo>> = ListenableFuture()
    fun getWorkInfosForUniqueWorkLiveData(name: String): androidx.lifecycle.LiveData<List<WorkInfo>> =
        androidx.lifecycle.LiveData()
    fun getWorkInfosByTagLiveData(tag: String): androidx.lifecycle.LiveData<List<WorkInfo>> =
        androidx.lifecycle.LiveData()
}
