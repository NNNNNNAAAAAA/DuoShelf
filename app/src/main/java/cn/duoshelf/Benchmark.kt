package cn.duoshelf

import java.util.concurrent.atomic.AtomicLong
import kotlin.math.min

data class Trial(val plan: Plan, val bytes: Long, val nanos: Long) {
    val rate: Double get() = bytes * 1_000.0 / nanos.coerceAtLeast(1)
}

/** Fixed region, same source and same pool for every setting. No local disk writes. */
class Benchmark(
    private val sources: List<Reader>,
    private val control: Control,
    private val clock: () -> Long = System::nanoTime
) {
    private val ceiling = sources.minOf { it.maxRead }
    private val stamp = sources.first().stamp()

    companion object {
        val widths = listOf(1, 2, 4, 6, 8)
        // Prefer the lighter setting if its throughput is within 3% of the maximum.
        fun choose(results: List<Trial>): Trial {
            val threshold = results.maxOf { it.rate } * 0.97
            return results.filter { it.rate >= threshold }
                .minWith(compareBy<Trial> { it.plan.workers }.thenBy { it.plan.request })
        }
    }

    private fun measure(plan: Plan, start: Long, bytes: Long, onBytes: (Int) -> Unit): Trial {
        val cursor = AtomicLong(start)
        val end = start + bytes
        val began = clock()
        parallel(plan.workers, control) { worker, running ->
            val source = sources[worker % sources.size]
            val buffer = ByteArray(plan.request)
            while (running()) {
                val offset = cursor.getAndAdd(buffer.size.toLong())
                if (offset >= end) break
                val count = minOf(end - offset, buffer.size.toLong()).toInt()
                source.fill(offset, buffer, count, control)
                onBytes(count)
            }
        }
        return Trial(plan, bytes, clock() - began)
    }

    fun run(
        limit: Long = 64L * MIB,
        onStart: (Plan, Long, Long) -> Unit = { _, _, _ -> },
        onBytes: (Int) -> Unit = {},
        onResult: (Trial) -> Unit = {}
    ): List<Trial> {
        require(stamp.size > 0 && limit > 0) { msg(R.string.empty_speed_test) }
        if (sources.any { it.stamp() != stamp }) throw SourceChanged()
        val size = min(limit, stamp.size)
        val start = ((stamp.size - size) / 2 / KIB) * KIB
        val samples = mutableListOf<Trial>()
        fun test(plan: Plan) {
            val bounded = plan.bounded(ceiling)
            if (samples.any { it.plan == bounded }) return
            control.check()
            onStart(bounded, start, size)
            val trial = measure(bounded, start, size, onBytes)
            samples += trial
            onResult(trial)
        }
        measure(Plan(4, 256 * KIB).bounded(ceiling), start, min(size, 4L * MIB)) {}
        widths.forEach { test(Plan(it, 512 * KIB)) }
        val bestWidth = choose(samples).plan.workers
        listOf(128, 256, 1024, 2048).forEach { test(Plan(bestWidth, it * KIB)) }
        if (sources.first().stamp() != stamp) throw SourceChanged()
        return samples
    }
}
