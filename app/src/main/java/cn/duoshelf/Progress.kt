package cn.duoshelf

import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max

enum class Phase(private val titleId: Int, val terminal: Boolean = false) {
    OPENING(R.string.connecting),
    SCANNING(R.string.scanning),
    HOLDING(R.string.paused),
    REMOVING(R.string.moving),
    RETAINED(R.string.review_originals, true),
    CHECKPOINT(R.string.checking_resume),
    PROBING(R.string.testing_speed),
    COPYING(R.string.copying),
    VERIFYING(R.string.verifying_file),
    RETRYING(R.string.waiting_reconnect),
    PUBLISHING(R.string.saving_file),
    PAUSED(R.string.paused, true),
    CANCELLED(R.string.cancelled, true),
    FAILED(R.string.incomplete, true),
    TUNED(R.string.speed_test_finished, true),
    COMPLETE(R.string.transfer_finished, true);

    val title get() = msg(titleId)
}

data class Progress(
    val phase: Phase = Phase.OPENING,
    val total: Long = 0,
    val done: Long = 0,
    val rate: Double = 0.0,
    val average: Double = 0.0,
    val duration: Double = 0.0,
    val plan: Plan,
    val connections: Int = 0,
    val info: String = "",
    val hash: String = "",
    val filename: String = "",
    val trials: List<Trial> = emptyList(),
    val startOffset: Long = 0L,
    val retries: Int = 0,
    val ceiling: Int = 0,
    val detailCount: Int = 0
) {
    val fraction get() = if (total > 0) (done.toDouble() / total).coerceIn(0.0, 1.0)
        else if (phase == Phase.COMPLETE) 1.0 else 0.0
}

/** Caller polls independently of SMB reads, including while a socket is stalled. */
class Meter(initial: Plan, private val now: () -> Long = System::nanoTime) {
    private var frame = Progress(plan = initial)
    private var began = now()
    private var previous = began
    private var lastBytes = 0L
    private var recent = 0.0
    private val moved = AtomicLong()

    @Synchronized
    fun begin(value: Progress) {
        frame = value
        began = now()
        previous = began
        lastBytes = 0L
        moved.set(0)
        recent = 0.0
    }

    fun add(count: Int) { moved.addAndGet(count.toLong()) }
    fun set(bytes: Long) { moved.set(bytes) }

    @Synchronized
    fun view(): Progress {
        if (frame.phase !in listOf(Phase.PROBING, Phase.COPYING, Phase.CHECKPOINT, Phase.VERIFYING)) return frame
        val current = now()
        val bytes = moved.get()
        val dt = current - previous
        if (dt >= 450_000_000L) {
            val instant = (bytes - lastBytes) * 1_000.0 / dt
            recent = if (previous == began || instant == 0.0) instant else 0.45 * recent + 0.55 * instant
            previous = current
            lastBytes = bytes
        }
        val elapsed = max(1L, current - began)
        val copy = frame.phase == Phase.COPYING
        return frame.copy(done = frame.done + bytes, rate = recent,
            average = if (copy) bytes * 1_000.0 / elapsed else frame.average,
            duration = if (copy) elapsed * 1e-9 else frame.duration)
    }
}

internal fun <T> withRetries(
    control: Control,
    onRetry: (Int, Int) -> Unit,
    wait: (Long) -> Unit = { Thread.sleep(it) },
    operation: (Int) -> T
): T {
    var count = 0
    while (true) {
        control.check()
        try {
            return operation(count)
        } catch (e: Exception) {
            control.check()
            if (count >= 3 || !e.retryable()) throw e
            val seconds = 1 shl count
            onRetry(++count, seconds)
            repeat(seconds * 10) {
                control.check()
                wait(100)
            }
        }
    }
}
