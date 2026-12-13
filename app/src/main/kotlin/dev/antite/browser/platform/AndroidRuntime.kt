package dev.antite.browser.platform

import android.content.ComponentCallbacks2
import android.os.SystemClock
import android.util.Log
import android.view.View
import androidx.core.view.doOnPreDraw

internal object AndroidRuntime {
    fun traceFirstDraw(view: View) {
        view.doOnPreDraw { timing("activity.predraw") }
    }

    fun timing(point: String) {
        Log.i("AntiteTiming", "$point ${SystemClock.elapsedRealtimeNanos()}")
    }

    fun pause(milliseconds: Long) = SystemClock.sleep(milliseconds)

    fun memoryPressure(level: Int) = level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
        level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL || level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND
}
