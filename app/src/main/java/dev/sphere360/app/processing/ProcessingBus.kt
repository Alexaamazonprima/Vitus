package dev.sphere360.app.processing

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/** Process-wide channel between the stitching service and the UI. */
object ProcessingBus {
    enum class Phase { QUEUED, RUNNING, DONE, FAILED, CANCELLED }

    data class Status(
        val sessionId: String,
        val phase: Phase,
        val fraction: Float = 0f,
        val stage: String = "",
        val panoId: String? = null,
        val error: String? = null,
        val queued: Int = 0,
    )

    private val _status = MutableStateFlow<Status?>(null)
    val status: StateFlow<Status?> = _status.asStateFlow()

    private val _finished = MutableSharedFlow<String>(extraBufferCapacity = 8)
    /** Emits the id of every panorama that finished while the process is alive. */
    val finished: SharedFlow<String> = _finished.asSharedFlow()

    fun update(s: Status) { _status.value = s }
    fun emitFinished(panoId: String) { _finished.tryEmit(panoId) }
    fun clearIfDone() {
        val s = _status.value ?: return
        if (s.phase == Phase.DONE || s.phase == Phase.FAILED || s.phase == Phase.CANCELLED) _status.value = null
    }
}
