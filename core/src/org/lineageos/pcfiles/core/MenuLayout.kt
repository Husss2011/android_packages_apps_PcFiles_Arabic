package org.lineageos.pcfiles.core

/** A row of a menu as drawn: an item, or the one divider between two groups. */
sealed interface MenuRow<out T> {
    data class Item<T>(val value: T) : MenuRow<T>

    data object Divider : MenuRow<Nothing>
}

/**
 * Menus are built as groups of items (open, clipboard, edit, share and organize, delete, properties), and an item
 * that does not apply is null. The rows keep the items that apply and put exactly one divider between two groups that
 * still have items: a hidden item never leaves a divider behind, and a group left empty leaves none, so dividers never
 * stack up or open and close the menu.
 */
object MenuLayout {
    fun <T : Any> rowsOf(groups: List<List<T?>>): List<MenuRow<T>> =
        groups.map { it.filterNotNull() }
            .filter { it.isNotEmpty() }
            .flatMapIndexed { index, items ->
                val divider: List<MenuRow<T>> = listOfNotNull(MenuRow.Divider.takeIf { index > 0 })
                divider + items.map { item -> MenuRow.Item(item) }
            }
}
