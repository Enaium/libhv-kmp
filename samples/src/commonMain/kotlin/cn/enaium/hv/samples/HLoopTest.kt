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
 * Port of libhv `examples/hloop_test.c`.
 *
 * Covers posted custom events (`hloop_post_event` with userdata 0..9) and
 * timers with userdata (`htimer_add` for userdata 1..3, three repeats each).
 * Upstream's idle events/priorities, cron timers, signal handlers, stdin
 * watching and network logger are not exposed by the binding yet; the loop
 * stops on a quit timer instead of Ctrl-C or typing `quit`.
 */
object HLoopTest {
    fun run(log: (String) -> Unit = ::println, quitMs: Int = 4_000) {
        require(quitMs > 0) { "quitMs must be greater than 0" }
        HvLoop().use { loop ->
            // test custom_events: 10 posted events with userdata 0..9.
            for (i in 0 until 10) {
                loop.post { log("on_custom_events userdata=$i") }
            }

            // test timer timeout: timers with userdata 1..3, 3 repeats each.
            for (i in 1..3) {
                var fired = 0
                var timer: HvTimer? = null
                timer = loop.setInterval(i * 1000) {
                    fired++
                    log("on_timer userdata=$i time=${loop.nowMs() / 1000}s")
                    if (fired >= 3) timer?.cancel()
                }
            }

            loop.setTimeout(quitMs) {
                log("on_timer_quit")
                loop.stop()
            }
            loop.run()
        }
    }
}
