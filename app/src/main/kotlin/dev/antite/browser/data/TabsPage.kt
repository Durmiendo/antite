package dev.antite.browser.data

sealed interface TabsPage {
    val key: String

    data object Unsorted : TabsPage {
        override val key = "unsorted"
    }

    data object All : TabsPage {
        override val key = "all"
    }

    data object Incognito : TabsPage {
        override val key = "incognito"
    }

    data class Of(val id: CategoryId) : TabsPage {
        override val key get() = "c:${id.value}"
    }

    fun shows(incognito: Boolean, category: CategoryId?, locked: Boolean): Boolean {
        if (locked) return false
        return when (this) {
            Unsorted -> !incognito && category == null
            All -> !incognito
            Incognito -> incognito
            is Of -> !incognito && category == id
        }
    }

    fun acceptsDrop(incognito: Boolean, category: CategoryId?): Boolean {
        if (incognito) return false
        return when (this) {
            Unsorted -> category != null
            is Of -> category != id
            All, Incognito -> false
        }
    }

    companion object {
        fun ordered(categories: List<CategoryId>, showAll: Boolean): List<TabsPage> = buildList {
            add(Unsorted)
            if (showAll) add(All)
            categories.forEach { add(Of(it)) }
            add(Incognito)
        }

        fun forTab(incognito: Boolean, category: CategoryId?): TabsPage =
            if (incognito) Incognito else category?.let(::Of) ?: Unsorted
    }
}

val TabsPage.category: CategoryId? get() = (this as? TabsPage.Of)?.id
