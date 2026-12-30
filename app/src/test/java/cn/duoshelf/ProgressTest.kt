package cn.duoshelf

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class ProgressTest : LocalizedTest() {
    @Test fun stallSpeedAndResumedAverage() {
        var time = 0L
        val meter = Meter(Plan()) { time }
        meter.begin(Progress(Phase.COPYING, 400_000_000, done = 200_000_000, plan = Plan()))
        meter.add(50_000_000)
        time = 500_000_000
        val frame = meter.view()
        assertEquals(250_000_000L, frame.done)
        assertEquals(100.0, frame.rate, 0.001)
        assertEquals(100.0, frame.average, 0.001)
        assertEquals("2 秒", eta(frame.total - frame.done, frame.rate))
        time += 1_000_000_000L
        assertEquals(0.0, meter.view().rate, 0.001)
        assertEquals("计算中", eta(1, meter.view().rate))
    }

    @Test fun retriesLimitedAndSkipsSourceAndLocalErrors() {
        val waited = mutableListOf<Int>()
        var attempts = 0
        assertThrows(IOException::class.java) {
            withRetries(Control(), { _, seconds -> waited += seconds }, {}) {
                attempts++
                throw IOException()
            }
        }
        assertEquals(4, attempts)
        assertEquals(listOf(1, 2, 4), waited)
        for (error in listOf(SourceChanged(), LocalFailure("full"), IllegalArgumentException())) {
            assertSame(error, assertThrows(Exception::class.java) {
                withRetries(Control(), { _, _ -> fail() }, {}) { throw error }
            })
        }
    }

    @Test fun interruptedRetryAndSuccessfulReconnect() {
        val control = Control()
        assertThrows(Stopped::class.java) {
            withRetries(control, { _, _ -> control.stop(Stop.CANCEL) }, { fail() }) { throw IOException() }
        }
        val answer = withRetries(Control(), { _, _ -> }, {}) { index ->
            if (index < 2) throw ReadFailure(IOException())
            17
        }
        assertEquals(17, answer)
    }
}
