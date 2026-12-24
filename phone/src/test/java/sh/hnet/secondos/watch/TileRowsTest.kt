package sh.hnet.secondos.watch

import org.junit.Assert.assertEquals
import org.junit.Test
import sh.hnet.secondos.ui.watch.TileRows

class TileRowsTest {
    private val all = listOf("day", "player", "sleep", "timer")
    private val rows = TileRows.rows(listOf("timer", "day"), all)

    private fun moved(rows: List<String>, from: String, to: String) = TileRows.moved(rows, TileRows.of(from), if (to == TileRows.BORDER) to else TileRows.of(to))

    @Test fun theVisibleInTheirOrderThenTheOthersAsTheyAreCalled() {
        assertEquals(listOf("timer", "day"), TileRows.visible(rows))
        assertEquals(listOf("player", "sleep"), TileRows.hidden(rows))
        assertEquals(TileRows.of(listOf("timer", "day"), listOf("player", "sleep")), rows)
        assertEquals(all, TileRows.hidden(TileRows.rows(emptyList(), all)))
        assertEquals(all, TileRows.visible(TileRows.rows(all, all)))
        // Each once, and none this page has nothing to show for
        assertEquals(listOf("day"), TileRows.visible(TileRows.rows(listOf("day", "new", "day"), all)))
    }

    @Test fun aRowsPlaceSaysWhetherItIsSeen() {
        // Down past the border, and up again to where it is dropped
        val hidden = moved(rows, "timer", TileRows.BORDER)
        assertEquals(listOf("day"), TileRows.visible(hidden))
        assertEquals(listOf("timer", "player", "sleep"), TileRows.hidden(hidden))
        assertEquals(listOf("sleep", "day"), TileRows.visible(moved(hidden, "sleep", "day")))
        // The last one too
        assertEquals(emptyList<String>(), TileRows.visible(moved(hidden, "day", TileRows.BORDER)))
        assertEquals(listOf("day", "timer"), TileRows.visible(moved(rows, "timer", "day")))
        assertEquals(rows, moved(rows, "gone", "day"))
    }

    @Test fun aHiddenTileStaysWhereItWasDropped() {
        val dropped = TileRows.of(listOf("timer"), listOf("sleep", "day", "player"))
        assertEquals(dropped, TileRows.rows(listOf("timer"), all, dropped))
        // One hidden on the watch and one just installed come after them, one taken from the watch is gone
        assertEquals(listOf("sleep", "player", "new", "timer"), TileRows.hidden(TileRows.rows(emptyList(), listOf("new", "player", "sleep", "timer"), dropped)))
    }

    @Test fun theWatchIsToldTheWholeOrder() {
        assertEquals(listOf("timer", "day"), TileRows.order(rows, listOf("timer", "day")))
        assertEquals(emptyList<String>(), TileRows.order(TileRows.rows(emptyList(), all), listOf("day")))
        // One without a row isn't hidden by a change of the others
        assertEquals(listOf("timer", "day", "new"), TileRows.order(rows, listOf("timer", "new", "day")))
    }

    @Test fun noTileIsTakenForTheBorder() {
        val odd = listOf(TileRows.BORDER, "tile ", "")
        assertEquals(odd, TileRows.visible(TileRows.rows(odd, odd)))
        assertEquals(odd, TileRows.hidden(TileRows.rows(emptyList(), odd)))
    }
}
