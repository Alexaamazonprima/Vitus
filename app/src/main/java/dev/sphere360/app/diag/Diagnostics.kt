package dev.sphere360.app.diag

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.util.Log
import dev.sphere360.app.BuildConfig
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Records why something went wrong so it can be reported: uncaught Java exceptions are written to a file,
 * and on Android 11+ the system's own record of how our processes ended (native crash, out of memory,
 * killed, ...) is read back. Settings -> Diagnostics shows all of it with a copy button.
 */
object Diagnostics {
    private fun dir(ctx: Context) = File(ctx.filesDir, "diagnostics").apply { mkdirs() }
    private fun stamp(t: Long = System.currentTimeMillis()) =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(t))

    fun installCrashHandler(ctx: Context, processLabel: String) {
        val app = ctx.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            runCatching {
                File(dir(app), "crash_$processLabel.txt").writeText(
                    "${stamp()}  process=$processLabel  thread=${thread.name}\n" + Log.getStackTraceString(e)
                )
            }
            previous?.uncaughtException(thread, e)
        }
    }

    /** Short log of stitching runs (last ~40 lines). */
    fun log(ctx: Context, line: String) {
        runCatching {
            val f = File(dir(ctx), "stitch_log.txt")
            val old = if (f.exists()) f.readLines().takeLast(40) else emptyList()
            f.writeText((old + "${stamp()}  $line").joinToString("\n"))
        }
    }

    private fun reasonName(r: Int) = when (r) {
        1 -> "exited by itself"
        2 -> "killed by a signal"
        3 -> "killed: low memory"
        4 -> "crashed (Java exception)"
        5 -> "crashed (native code)"
        6 -> "not responding (ANR)"
        7 -> "failed to start"
        8 -> "permission changed"
        9 -> "killed: excessive resource use"
        10 -> "stopped by the user"
        11 -> "stopped by the user (force stop)"
        12 -> "a dependency died"
        13 -> "killed by the system (other)"
        14 -> "frozen/killed by the system"
        15, 16 -> "app updated or changed"
        else -> "unknown ($r)"
    }

    /** Human description of the newest abnormal end of the stitching process after [sinceMillis], if any. */
    fun lastStitchProblem(ctx: Context, sinceMillis: Long): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val am = ctx.getSystemService(ActivityManager::class.java)!!
        val infos = runCatching { am.getHistoricalProcessExitReasons(ctx.packageName, 0, 10) }.getOrNull() ?: return null
        val info = infos.firstOrNull { it.processName.endsWith(":stitch") && it.timestamp >= sinceMillis } ?: return null
        val normal = info.reason == ApplicationExitInfo.REASON_EXIT_SELF || info.reason == ApplicationExitInfo.REASON_USER_REQUESTED
        if (normal) return null
        return "The stitching process ${reasonName(info.reason)}" +
            (info.description?.let { " – $it" } ?: "") +
            " (memory used: ${info.pss / 1024} MB)"
    }

    fun report(ctx: Context): String = buildString {
        append("Sphere 360 ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})\n")
        append("${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE}), Android ${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT}\n")
        val am = ctx.getSystemService(ActivityManager::class.java)!!
        val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        append("RAM total ${mi.totalMem / 1_000_000} MB, free ${mi.availMem / 1_000_000} MB\n\n")

        dir(ctx).listFiles()?.filter { it.name.startsWith("crash_") }?.sortedByDescending { it.lastModified() }?.forEach {
            append("== ${it.name} ==\n").append(it.readText().take(6000)).append("\n\n")
        }
        File(dir(ctx), "stitch_log.txt").takeIf { it.exists() }?.let {
            append("== stitch log ==\n").append(it.readText()).append("\n\n")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            append("== how the app's processes ended (newest first) ==\n")
            val infos = runCatching { am.getHistoricalProcessExitReasons(ctx.packageName, 0, 8) }.getOrDefault(emptyList())
            for (i in infos) {
                append("${stamp(i.timestamp)}  ${i.processName}  ${reasonName(i.reason)}")
                i.description?.let { append("  – ").append(it) }
                append("  pss=${i.pss / 1024}MB rss=${i.rss / 1024}MB\n")
                if (i.reason == ApplicationExitInfo.REASON_CRASH_NATIVE || i.reason == ApplicationExitInfo.REASON_ANR) {
                    val trace = runCatching { i.traceInputStream?.bufferedReader()?.use { r -> r.readText().take(4000) } }.getOrNull()
                    if (trace != null) append(trace).append("\n")
                }
            }
        }
    }

    fun clear(ctx: Context) {
        dir(ctx).listFiles()?.forEach { it.delete() }
    }
}
