package dev.antite.browser

import android.content.Intent
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.atomic.AtomicReference

internal object TabTiming {
    private val delay = AtomicReference<String?>()

    fun configure(intent: Intent?) {
        if (BuildConfig.TAB_TIMING) delay.set(intent?.getStringExtra("tabTimingDelay"))
    }

    fun pause(point: String) {
        if (!BuildConfig.TAB_TIMING) return
        val requested = delay.get()
        if (requested == point && delay.compareAndSet(requested, null)) SystemClock.sleep(1200)
    }

    fun mark(point: String) {
        if (BuildConfig.TAB_TIMING) Log.i("AntiteTiming", "$point ${SystemClock.elapsedRealtimeNanos()}")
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
