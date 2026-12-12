package dev.antite.browser.ui

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import dev.antite.browser.Browser
import dev.antite.browser.data.CategoryId
import dev.antite.browser.data.Tab
import dev.antite.browser.l10n.T
import dev.antite.browser.selectNtpCategory
import kotlinx.coroutines.launch

@Composable
internal fun NewTabPager(b: Browser, tab: Tab, modifier: Modifier) {
    val categories = listOf<CategoryId?>(null) + b.categories.list.map { it.id }
    val index = categories.indexOf(tab.category).coerceAtLeast(0)
    val pages by rememberUpdatedState(categories)
    val scope = rememberCoroutineScope()
    val pager = rememberPagerState(index) { pages.size }
    LaunchedEffect(index) {
        if (pager.settledPage != index) pager.scrollToPage(index)
    }
    LaunchedEffect(pager, tab) {
        snapshotFlow { pager.settledPage }.collect { i ->
            val page = pages.getOrElse(i) { return@collect }
            if (page != tab.category) b.selectNtpCategory(tab, page) {
                scope.launch { pager.animateScrollToPage(pages.indexOf(tab.category).coerceAtLeast(0)) }
            }
        }
    }
    HorizontalPager(pager, modifier, key = { pages.getOrNull(it)?.value ?: "-" }) { i ->
        val category = pages.getOrElse(i) { return@HorizontalPager }
        if (category == tab.category && !b.categoryLocked(category)) {
            NewTabPage(b, tab, category, Modifier.fillMaxSize())
        } else {
            Header(b.categories.byId(category)?.name ?: T.tabsUnsorted)
        }
    }
}
