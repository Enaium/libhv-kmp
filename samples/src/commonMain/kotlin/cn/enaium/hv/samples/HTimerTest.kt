/*
 * Copyright (c) 2026 Enaium
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */

package cn.enaium.hv.samples

import cn.enaium.hv.HvLoop
import cn.enaium.hv.HvTimer

/**
 * Port of libhv `examples/htimer_test.c`.
 *
 * Covers `htimer_add` (one-shot which adds another timer from its callback),
 * `htimer_del` (cancelling a repeating timer), `htimer_reset` (resetting a
 * pending timer to fire immediately: modelled as cancel + 1ms reschedule,
 * because [HvTimer] exposes `cancel()` rather than libhv's reset) and
 * `hloop_stop` from the quit timer. The hourly cron timer is omitted because
 * the binding does not expose cron timers yet.
 *
 * Upstream waits 60s before quitting; the default here is 12s so every
 * non-cron timer runs, and [quitMs] lets callers shorten it (used by `all`).
 */
object HTimerTest {
    fun run(log: (String) -> Unit = ::println, quitMs: Int = 12_000) {
        require(quitMs > 0) { "quitMs must be greater than 0" }
        HvLoop().use { loop ->
            fun ts(): Long = loop.nowMs() / 1000

            fun onTimer() {
                log("time=${ts()}s on_timer")
            }

            // htimer_add(loop, on_timer_add, 1000, 1) which adds another timer.
            fun onTimerAdd() {
                log("time=${ts()}s on_timer_add")
                loop.setTimeout(1000) { onTimer() }
            }
            loop.setTimeout(1000) { onTimerAdd() }

            // htimer_add(loop, on_timer_del, 1000, 10); deletes itself on tick 10.
            var delTicks = 0
            var delTimer: HvTimer? = null
            delTimer = loop.setInterval(1000) {
                delTicks++
                log("time=${ts()}s on_timer_del")
                if (delTicks >= 10) delTimer?.cancel()
            }

            // reseted = htimer_add(loop, on_timer, 5000, 1)
            var reseted: HvTimer? = loop.setTimeout(5000) { onTimer() }

            // reset = htimer_add(loop, on_timer_reset, 1000, 5)
            // with userdata pointing at `reseted`.
            var resetTicks = 0
            var resetTimer: HvTimer? = null
            resetTimer = loop.setInterval(1000) {
                resetTicks++
                log("time=${ts()}s on_timer_reset")
                reseted?.cancel()
                // Schedule a fresh one-shot; clear the reference when it fires
                // so a later cancel() never targets a stale timer pointer.
                reseted = loop.setTimeout(1) {
                    reseted = null
                    onTimer()
                }
                if (resetTicks >= 5) resetTimer?.cancel()
            }

            // htimer_add(loop, on_timer_quit, 60000, 1)
            loop.setTimeout(quitMs) {
                log("time=${ts()}s on_timer_quit")
                loop.stop()
            }

            log("time=${ts()}s begin")
            loop.run()
            log("time=${ts()}s stop")
        }
    }
}
