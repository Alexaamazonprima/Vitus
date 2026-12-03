package dev.sphere360.app.processing

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat

/**
 * The stitcher runs in its own process (":stitch") so that a crash or an out-of-memory kill there can never
 * take the app down. This carries its progress back to the UI process: the service broadcasts every update
 * (plus a heartbeat every 2 s), the UI process receives them into [ProcessingBus].
 */
object StatusChannel {
    private const val ACTION_STATUS = "dev.sphere360.app.STITCH_STATUS"
    private const val ACTION_FINISHED = "dev.sphere360.app.STITCH_FINISHED"

    // ---- service (":stitch" process) side
    fun publish(ctx: Context, s: ProcessingBus.Status) {
        val i = Intent(ACTION_STATUS).setPackage(ctx.packageName)
            .putExtra("session", s.sessionId)
            .putExtra("phase", s.phase.name)
            .putExtra("fraction", s.fraction)
            .putExtra("stage", s.stage)
            .putExtra("panoId", s.panoId)
            .putExtra("error", s.error)
            .putExtra("queued", s.queued)
        runCatching { ctx.sendBroadcast(i) }
    }

    fun publishFinished(ctx: Context, panoId: String) {
        runCatching { ctx.sendBroadcast(Intent(ACTION_FINISHED).setPackage(ctx.packageName).putExtra("panoId", panoId)) }
    }

    // ---- UI process side
    fun registerReceiver(ctx: Context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                when (i.action) {
                    ACTION_STATUS -> {
                        val phase = runCatching { ProcessingBus.Phase.valueOf(i.getStringExtra("phase") ?: "") }.getOrNull() ?: return
                        ProcessingBus.update(
                            ProcessingBus.Status(
                                sessionId = i.getStringExtra("session") ?: return,
                                phase = phase,
                                fraction = i.getFloatExtra("fraction", 0f),
                                stage = i.getStringExtra("stage") ?: "",
                                panoId = i.getStringExtra("panoId"),
                                error = i.getStringExtra("error"),
                                queued = i.getIntExtra("queued", 0),
                            )
                        )
                    }
                    ACTION_FINISHED -> i.getStringExtra("panoId")?.let { ProcessingBus.emitFinished(it) }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(ACTION_STATUS)
            addAction(ACTION_FINISHED)
        }
        ContextCompat.registerReceiver(ctx.applicationContext, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }
}
