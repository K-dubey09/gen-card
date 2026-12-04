package com.gencard.mobile.chat

import com.gencard.mobile.CardSanitizer
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * In-process bus between the chat worker (producer, inside WorkManager) and
 * the chat UI (consumer, MainActivity) — carries the LIVE token stream so
 * replies appear word-by-word without any per-token database write.
 *
 * Durability model: the worker ALSO persists a snapshot of the in-flight
 * reply about once per second (segments + partial text), so a process death
 * loses at most one second of stream. This bus is the fast path; ChatStore
 * is the durable one.
 *
 * Cancellation: the UI's Stop button flips [cancelRequested]; the worker's
 * streaming loop checks it every batch and finishes the turn cooperatively —
 * partial prose + completed cards stay, the SLM session is cancelled at the
 * native layer, and the user can immediately ask a new question.
 */
object ChatStreamBus {

    sealed class Ev {
        abstract val convId: String
        abstract val msgId: Long

        /** Stage label for the in-progress bubble ("Streaming…"). */
        data class Stage(
            override val convId: String,
            override val msgId: Long,
            val stage: String
        ) : Ev()

        /** Plain prose delta — append to the streaming text view. */
        data class Token(
            override val convId: String,
            override val msgId: Long,
            val delta: String
        ) : Ev()

        /** A card/poster tag started → placeholder chip in the bubble. */
        data class TagOpen(
            override val convId: String,
            override val msgId: Long,
            val tagId: Int,
            val kind: String
        ) : Ev()

        /** Chunking progress on a placeholder (chars buffered so far). */
        data class TagChunk(
            override val convId: String,
            override val msgId: Long,
            val tagId: Int,
            val kind: String,
            val chars: Int
        ) : Ev()

        /**
         * Tag body complete. [card] is set for card tags (render natively
         * right away), [spec] for poster tags (render to PNG in parallel),
         * [failedBody] for bodies that could not be parsed (shown as text —
         * content is never dropped).
         */
        data class TagDone(
            override val convId: String,
            override val msgId: Long,
            val tagId: Int,
            val kind: String,
            val card: CardSanitizer.Card?,
            val spec: ChatTags.PosterSpec?,
            val failedBody: String?
        ) : Ev()

        /** Poster PNG ready on disk → replace the placeholder with the image. */
        data class TagImage(
            override val convId: String,
            override val msgId: Long,
            val tagId: Int,
            val path: String
        ) : Ev()

        /** Turn finished (normally or via Stop) → final reload. */
        data class Finished(
            override val convId: String,
            override val msgId: Long,
            val cancelled: Boolean
        ) : Ev()
    }

    /** Live events, delivered to whichever chat screen is open. */
    val events = MutableSharedFlow<Ev>(replay = 0, extraBufferCapacity = 4096)

    /** convId currently generating a streaming reply, or null. */
    val generatingConv = MutableStateFlow<String?>(null)

    @Volatile private var cancelRequested = false

    /** UI: block the answer in between. Takes effect within ~200 ms. */
    fun requestCancel() { cancelRequested = true }

    /** Worker: cooperative cancel check (called after every token batch). */
    fun cancelRequested(): Boolean = cancelRequested

    /** Worker: start of a turn. */
    fun beginTurn(convId: String) {
        cancelRequested = false
        generatingConv.value = convId
    }

    /** Worker: end of the turn (success, cancel or crash). */
    fun endTurn() {
        cancelRequested = false
        generatingConv.value = null
    }

    fun publish(e: Ev) {
        events.tryEmit(e)
    }
}
