package dev.antite.browser.engine

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal class UpdateState {
    private val current = MutableStateFlow<Int?>(null)
    val progress = current.asStateFlow()
    val busy get() = current.value != null

    fun begin() = current.compareAndSet(null, 0)
    fun report(percent: Int) { current.value = percent }
    fun finish() { current.value = null }
}
