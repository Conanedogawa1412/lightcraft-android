package ai.storyteller.lightcraft.engine

import ai.storyteller.lightcraft.core.CpuRoles
import ai.storyteller.lightcraft.core.cpuRoles
import ai.storyteller.lightcraft.core.pinThread
import ai.storyteller.lightcraft.core.startComputePool
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.PerformanceHintManager
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher

/**
 * The work spread over the phone's chip (on a Pixel 9 Pro's Tensor G4: 4 efficient A520 cores, 3
 * A720 and an X4, a Mali-G715 GPU), each part doing what it does best, none waiting on another:
 *
 * - the main thread: gestures and the interface only (no image work, no wait on the GPU or the disk);
 * - [render], a thread of its own at the display's priority, paced by its own Choreographer: at each
 *   frame of the screen it takes the latest settings, hands the GPU its work and presents; the
 *   performance hint session ([hints], ADPF) tells the system how long each frame took against 8 ms;
 * - the GPU (Vulkan, wgpu): the view, the comparison, masks, red eye, effects, the export;
 * - the fast cores: the engine's compute pool (raw decoding and demosaicing, what the GPU can't do), in tiles;
 * - the efficient cores ([efficient]): grid thumbnails and readying the photos either side ahead.
 *
 * When the phone warms up, the drafts of a drag get smaller ([draftFactor]), never the full render.
 */
class ChipWork(context: Context) {
    /** The cores by role, and the engine's compute threads (once its pool has started). */
    var roles: CpuRoles? = null
        private set

    init {
        // the engine's compute pool on the fast cores, before any image work
        runCatching { startComputePool() }
        roles = runCatching { cpuRoles() }.getOrNull()
    }

    private val renderThread = HandlerThread("lc-render", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }

    /** The render thread's id (0 until it has run once). */
    @Volatile
    var renderTid = 0
        private set

    /** The editor's view renders: the render thread, one at a time; its Choreographer paces the drafts. */
    val render: CoroutineDispatcher = Handler(renderThread.looper).also { h -> h.post { renderTid = Process.myTid() } }.asCoroutineDispatcher("lc-render")

    private val smallTids = mutableListOf<Int>()
    private val smallCount = AtomicInteger()

    /** Background work kept on the efficient cores (two threads, background priority). */
    val efficient: CoroutineDispatcher = Executors.newFixedThreadPool(2) { r ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            val tid = Process.myTid()
            synchronized(smallTids) { smallTids += tid }
            runCatching { pinThread(tid, true) }
            r.run()
        }, "lc-small-${smallCount.incrementAndGet()}")
    }.asCoroutineDispatcher()

    // ---- ADPF: a performance hint session for the render thread and the compute threads ----

    private val hintManager = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) context.getSystemService(PerformanceHintManager::class.java) else null
    private var hintSession: Any? = null

    /** What the performance hint session is doing, for the render timings. */
    var hintState: String = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) "Android < 12" else "…"
        private set

    /** Threads in the hint session. */
    var hintThreads = 0
        private set

    /** A frame's work took [nanos] on the render thread (its render and its present): told to the system. Main thread. */
    fun frameDone(nanos: Long) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val session = hintSession as? PerformanceHintManager.Session ?: openHints() ?: return
        runCatching { session.reportActualWorkDuration(nanos.coerceAtLeast(1)) }
    }

    private fun openHints(): PerformanceHintManager.Session? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || hintSession != null) return null
        val manager = hintManager
        if (manager == null || manager.preferredUpdateRateNanos < 0) {
            hintState = "unsupported"
            hintSession = Unit
            return null
        }
        roles = runCatching { cpuRoles() }.getOrNull() ?: roles
        val tids = (listOf(renderTid.takeIf { it != 0 } ?: Process.myTid()) + (roles?.computeThreads ?: emptyList())).distinct().toIntArray()
        val session = runCatching { manager.createHintSession(tids, FRAME_TARGET_NANOS) }.getOrNull()
        hintSession = session ?: Unit
        hintThreads = if (session != null) tids.size else 0
        hintState = if (session != null) "on" else "refused"
        return session
    }

    // ---- Heat ----

    private val power = context.getSystemService(PowerManager::class.java)

    /** The system's thermal status (PowerManager.THERMAL_STATUS_*). */
    @Volatile
    var thermalStatus: Int = power?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE
        private set

    init {
        runCatching { power?.addThermalStatusListener(context.mainExecutor) { thermalStatus = it } }
    }

    private var headroom = Float.NaN
    private var headroomAt = 0L

    /** The thermal headroom 10 s ahead (1: throttling; NaN: unknown), asked at most every 2 s (more often it is refused). */
    fun thermalHeadroom(): Float {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return Float.NaN
        val now = SystemClock.elapsedRealtime()
        if (now - headroomAt >= 2000) {
            headroomAt = now
            headroom = runCatching { power?.getThermalHeadroom(10) ?: Float.NaN }.getOrDefault(Float.NaN)
        }
        return headroom
    }

    /** The share of the draft's pixel budget the heat leaves: smaller drafts while the phone is warm, never a smaller full render. */
    fun draftFactor(): Float {
        val status = thermalStatus
        val room = thermalHeadroom()
        return when {
            status >= PowerManager.THERMAL_STATUS_SEVERE -> 0.35f
            status >= PowerManager.THERMAL_STATUS_MODERATE -> 0.6f
            !room.isNaN() && room >= 0.95f -> 0.6f
            status >= PowerManager.THERMAL_STATUS_LIGHT || (!room.isNaN() && room >= 0.85f) -> 0.8f
            else -> 1f
        }
    }

    // ---- What runs where, for the render timings ----

    /** The core thread [tid] of this process last ran on (-1: unknown). */
    fun lastCore(tid: Int): Int = runCatching {
        val stat = File("/proc/self/task/$tid/stat").readText()
        // fields after the name's closing parenthesis: state is field 3, the processor field 39
        stat.substringAfterLast(')').trim().split(' ')[39 - 3].toInt()
    }.getOrDefault(-1)

    /** The efficient threads' ids. */
    fun efficientTids(): List<Int> = synchronized(smallTids) { smallTids.toList() }

    companion object {
        /** A frame's work, as asked of the system: 8 ms (120 Hz). */
        const val FRAME_TARGET_NANOS = 8_000_000L

        /** Cores as a short list: `4-7`, `0,2`. */
        fun cores(list: List<UInt>): String {
            if (list.isEmpty()) return "—"
            val sorted = list.map { it.toInt() }.sorted()
            return if (sorted.last() - sorted.first() == sorted.size - 1 && sorted.size > 1) "${sorted.first()}-${sorted.last()}" else sorted.joinToString(",")
        }
    }
}
