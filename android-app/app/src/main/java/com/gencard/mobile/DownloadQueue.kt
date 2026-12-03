package com.gencard.mobile

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Global serial gate for model downloads.
 *
 * Requirement: only ONE model download may run at a time; everything else
 * waits in a FIFO queue and shows "Queued (waiting)" in the UI until its
 * turn. WorkManager alone cannot guarantee this (each unique work runs in
 * its own worker, so several would run in parallel — which is also what
 * used to trip HuggingFace's per-client rate limit and kill the
 * MiniLM / Qwen2.5 downloads).
 *
 * Every [com.gencard.mobile.work.ModelDownloadWorker] wraps its network
 * work in [withTurn]; while waiting it stays in [waiting] so the UI can
 * show the queue position.
 */
object DownloadQueue {

    private val lock = Mutex()
    private val waiting = CopyOnWriteArrayList<String>()

    @Volatile
    private var running: String? = null

    /** How many downloads are ahead of [code] in the queue (0 = next in line). */
    fun aheadOf(code: String): Int = waiting.indexOf(code).coerceAtLeast(0)

    /** The code currently downloading, if any (for UI status lines). */
    fun runningCode(): String? = running

    /** Snapshot of codes waiting for their turn, in FIFO order. */
    fun waitingCodes(): List<String> = waiting.toList()

    /**
     * Runs [block] holding the single download slot.
     *
     * While the code waits for its turn, [onWaiting] is invoked roughly
     * every 1.2 s with the current queue position (0 = next in line), so
     * the UI can show "Queued — position N".
     *
     * Cancellation-safe: if the coroutine is cancelled while waiting on
     * the lock, the lock is never held and the code simply leaves the
     * waiting list; if cancelled inside [block], the finally releases the
     * lock for the next queued download.
     */
    suspend fun <T> withTurn(
        code: String,
        onWaiting: suspend (ahead: Int) -> Unit = {},
        block: suspend () -> T
    ): T {
        waiting.addIfAbsent(code)
        try {
            while (true) {
                // Poll the lock with a 1.2 s timeout so we can report the
                // queue position while waiting. withTimeoutOrNull keeps this
                // safe: an outer cancellation propagates, an inner timeout
                // just returns null.
                val acquired = withTimeoutOrNull(1_200L) { lock.lock(); true } ?: false
                if (acquired) break
                onWaiting(aheadOf(code))
            }
            try {
                waiting.remove(code)
                running = code
                return block()
            } finally {
                if (running == code) running = null
                lock.unlock()
            }
        } finally {
            waiting.remove(code)
        }
    }
}
