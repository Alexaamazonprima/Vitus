package dev.sphere360.app.processing

import android.content.Context
import android.os.SystemClock
import dev.sphere360.app.data.SessionStore
import dev.sphere360.app.diag.Diagnostics
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** UI-process view of the stitching service (fed by [StatusChannel] broadcasts from the ":stitch" process). */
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
    /** Emits the id of every panorama that finished while the UI process is alive. */
    val finished: SharedFlow<String> = _finished.asSharedFlow()

    @Volatile private var lastUpdate = 0L
    @Volatile private var startedAt = 0L

    fun update(s: Status) {
        lastUpdate = SystemClock.elapsedRealtime()
        _status.value = s
    }

    fun emitFinished(panoId: String) { _finished.tryEmit(panoId) }

    /** Called by the UI right after asking the service to stitch, before its first heartbeat arrives. */
    fun markQueued(sessionId: String) {
        startedAt = System.currentTimeMillis()
        update(Status(sessionId, Phase.QUEUED, stage = "Starting…"))
    }

    fun clearIfDone() {
        val s = _status.value ?: return
        if (s.phase == Phase.DONE || s.phase == Phase.FAILED || s.phase == Phase.CANCELLED) _status.value = null
    }

    /**
     * If the stitching process goes silent (it sends a heartbeat every 2 s), it died: report why
     * (native crash, out of memory, ...) instead of showing a progress bar forever.
     */
    fun startWatchdog(ctx: Context) {
        val app = ctx.applicationContext
        CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
            while (true) {
                delay(3000)
                val s = _status.value ?: continue
                if (s.phase != Phase.QUEUED && s.phase != Phase.RUNNING) continue
                val silentMs = SystemClock.elapsedRealtime() - lastUpdate
                if (silentMs < 20_000) continue
                val why = Diagnostics.lastStitchProblem(app, startedAt - 60_000)
                    ?: "The stitching process stopped unexpectedly."
                Diagnostics.log(app, "watchdog: ${s.sessionId} silent for ${silentMs / 1000}s – $why")
                runCatching { SessionStore.setStatus(app, s.sessionId, SessionStore.STATUS_FAILED, error = why) }
                update(s.copy(phase = Phase.FAILED, error = why))
            }
        }
    }
}
