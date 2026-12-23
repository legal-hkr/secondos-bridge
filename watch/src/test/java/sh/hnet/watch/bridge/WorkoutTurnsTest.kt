package sh.hnet.watch.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WorkoutTurnsTest {
    /** The workouts the phone hasn't got, the oldest first. */
    private val waiting = mutableListOf(1L, 2L, 3L)
    private val turns = WorkoutTurns()

    private fun next(): Long? = turns.next { passed -> waiting.firstOrNull { it !in passed } }

    @Test fun theyGoOneAfterAnother() {
        assertEquals(1L, next())
        waiting -= 1
        assertEquals(2L, next())
        waiting.clear()
        assertNull(next())
    }

    @Test fun oneThatWasntWrittenWaitsForTheNextRoundAndGoesLast() {
        turns.notTaken(checkNotNull(next()))
        // No other either: whatever kept the phone from writing it may still be so
        assertNull(next())
        turns.begin()
        assertEquals(2L, next())
        waiting -= 2
        assertEquals(3L, next())
        waiting -= 3
        assertEquals(1L, next())
        turns.notTaken(1)
        assertNull(next())
        turns.begin()
        assertEquals(1L, next())
    }

    @Test fun whenNoneIsWrittenEachHasItsTurn() {
        val tried = List(6) {
            turns.begin()
            checkNotNull(next()).also(turns::notTaken)
        }
        assertEquals(listOf(1L, 2L, 3L, 1L, 2L, 3L), tried)
    }

    @Test fun aNewWordOfThePhoneStartsAnew() {
        turns.notTaken(1)
        turns.startAnew()
        assertEquals(1L, next())
    }
}
