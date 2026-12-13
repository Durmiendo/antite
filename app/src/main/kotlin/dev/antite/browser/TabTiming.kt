package dev.antite.browser

import dev.antite.browser.platform.AndroidRuntime
import java.util.concurrent.atomic.AtomicReference

internal object TabTiming {
    private val delay = AtomicReference<String?>()

    fun configure(request: String?) {
        if (BuildConfig.TAB_TIMING) delay.set(request)
    }

    fun pause(point: String) {
        if (!BuildConfig.TAB_TIMING) return
        val requested = delay.get()
        if (requested == point && delay.compareAndSet(requested, null)) AndroidRuntime.pause(1200)
    }

    fun mark(point: String) {
        if (BuildConfig.TAB_TIMING) AndroidRuntime.timing(point)
    }

    inline fun <T> stage(point: String, work: () -> T): T {
        if (!BuildConfig.TAB_TIMING) return work()
        mark("$point.begin")
        try {
            pause(point)
            return work()
        } finally {
            mark("$point.end")
        }
    }
}
