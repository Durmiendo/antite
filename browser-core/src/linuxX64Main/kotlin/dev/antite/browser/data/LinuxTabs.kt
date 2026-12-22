@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.antite.browser.data

import dev.antite.tabs.TabResult
import dev.antite.tabs.tabs_call
import dev.antite.tabs.tabs_free
import kotlinx.cinterop.*

fun linuxRedbTabs(path: String): RedbTabs {
    require(path.startsWith('/') && '\u0000' !in path)
    return RedbTabs { request ->
        memScoped {
            val result = alloc<TabResult>()
            request.usePinned {
                check(tabs_call(path, it.addressOf(0).reinterpret(), request.size.convert(), result.ptr) == 0) {
                    "tab database operation failed"
                }
            }
            try {
                check(result.size <= Int.MAX_VALUE.toULong())
                if (result.size == 0uL) ByteArray(0) else result.data!!.readBytes(result.size.toInt())
            } finally {
                tabs_free(result.ptr)
            }
        }
    }
}
