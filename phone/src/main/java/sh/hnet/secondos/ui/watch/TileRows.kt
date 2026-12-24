package sh.hnet.secondos.ui.watch

/**
 * The rows of the page "Kafelki" that move (tiles SPEC §6.2): the visible tiles in their order, the border – the
 * header "Ukryte" –, the hidden ones. A row's place says all: above the border a tile is seen, in that order. Rows are
 * the list's own keys, texts. Pure, unit-tested.
 */
object TileRows {
    /** The border's key; no tile's can equal it ([of]). */
    const val BORDER = "border"
    private const val TILE = "tile "

    /** The row of the tile [id]. */
    fun of(id: String): String = TILE + id

    /** The tile a row is of. */
    fun tile(row: String): String = row.removePrefix(TILE)

    fun isTile(row: String): Boolean = row.startsWith(TILE)

    /** The tiles above the border. */
    fun visible(rows: List<String>): List<String> = rows.takeWhile { it != BORDER }.map(::tile)

    /** The tiles below it. */
    fun hidden(rows: List<String>): List<String> = rows.dropWhile { it != BORDER }.drop(1).map(::tile)

    /**
     * The rows for what the watch says: [visible] of [all] there are. The order of the hidden ones is only this page's –
     * the watch has none –, so those that were hidden [before] stay where they are and others come after them: a row
     * stays where it was dropped. At first they are as in [all], A–Z.
     */
    fun rows(visible: List<String>, all: List<String>, before: List<String> = emptyList()): List<String> {
        val shown = visible.filter { it in all }.distinct()
        val rest = all - shown.toSet()
        val stay = hidden(before).filter { it in rest }
        return shown.map(::of) + BORDER + (stay + (rest - stay.toSet())).map(::of)
    }

    /** [from] at [to]'s place, the others made room; as they were when either isn't there. */
    fun moved(rows: List<String>, from: String, to: String): List<String> {
        val a = rows.indexOf(from)
        val b = rows.indexOf(to)
        return if (a < 0 || b < 0) rows else rows.toMutableList().apply { add(b, removeAt(a)) }
    }

    /** [rows] with other visible and hidden tiles. */
    fun of(visible: List<String>, hidden: List<String>): List<String> = visible.map(::of) + BORDER + hidden.map(::of)

    /**
     * What the watch is told: its whole new order. A tile it has visible ([reported]) that has no row – installed a
     * moment ago, its name still on the way, or come while a row was held – stays visible, at the end.
     */
    fun order(rows: List<String>, reported: List<String>): List<String> = visible(rows) + reported.filter { of(it) !in rows }
}
