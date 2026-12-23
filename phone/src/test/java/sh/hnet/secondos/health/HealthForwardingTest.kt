package sh.hnet.secondos.health

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import sh.hnet.secondos.protocol.wire.HealthKinds

class HealthForwardingTest {
    private val steps = "android.permission.health.WRITE_STEPS"
    private val distance = "android.permission.health.WRITE_DISTANCE"
    private val energy = "android.permission.health.WRITE_ACTIVE_CALORIES_BURNED"
    private val heart = "android.permission.health.WRITE_HEART_RATE"
    private val resting = "android.permission.health.WRITE_RESTING_HEART_RATE"
    private val exercise = "android.permission.health.WRITE_EXERCISE"
    private val climb = "android.permission.health.WRITE_ELEVATION_GAINED"
    private val floors = "android.permission.health.WRITE_FLOORS_CLIMBED"
    private val route = "android.permission.health.WRITE_EXERCISE_ROUTE"
    private val all = HealthKinds.ALL

    @Test fun aKindOfDataNeedsAllItsPermissions() {
        assertEquals(HealthKinds.ALL, HealthConnect.kinds { true })
        assertEquals(0, HealthConnect.kinds { false })
        // Steps travel with their distance: one of the two permissions isn't enough
        assertEquals(all - HealthKinds.STEPS, HealthConnect.kinds { it != distance })
        assertEquals(all - HealthKinds.ENERGY, HealthConnect.kinds { it != energy })
        // … and the heart rate with the resting one
        assertEquals(all - HealthKinds.HEART, HealthConnect.kinds { it != resting })
        // … and a workout with its climb; its route may be refused, and the workout goes without
        assertEquals(all - HealthKinds.WORKOUTS, HealthConnect.kinds { it != floors })
        assertEquals(all - HealthKinds.ROUTES, HealthConnect.kinds { it != route })
        assertArrayEquals(arrayOf(steps, distance, energy, heart, resting, exercise, climb, floors, route), HealthConnect.permissions())
        assertArrayEquals(arrayOf(heart, resting), HealthConnect.permissions(HealthKinds.HEART))
        assertArrayEquals(arrayOf(energy), HealthConnect.permissions(HealthKinds.ENERGY))
        // Only to write: nothing the app could ask for reads
        assertTrue(HealthConnect.permissions().none { ".READ_" in it })
    }

    @Test fun writingIsOnWithAnyKindPermitted() {
        val every = HealthForwarding(available = true, wanted = true, kinds = HealthKinds.ALL, asked = HealthKinds.ALL, lastWritten = 0)
        assertTrue(every.on)
        assertFalse(every.partlyPermitted || every.nothingPermitted)
        // The steps go on while the energy's permission is missing: a problem to show, not "off"
        val some = every.copy(kinds = HealthKinds.STEPS)
        assertTrue(some.on && some.partlyPermitted && !some.nothingPermitted)
        val none = every.copy(kinds = 0)
        assertTrue(!none.on && none.nothingPermitted && !none.partlyPermitted)
        // Turned off, or no Health Connect: nothing is missing
        assertFalse(none.copy(wanted = false).nothingPermitted || some.copy(wanted = false).partlyPermitted)
        assertFalse(every.copy(available = false).on)
    }

    @Test fun thePageAsksOnceForWhatWasNeverAskedFor() {
        // An update brought the energy and the heart rate: writing is on, their permissions were never asked for
        val updated = HealthForwarding(available = true, wanted = true, kinds = HealthKinds.STEPS, asked = HealthKinds.STEPS, lastWritten = 0)
        assertEquals(all - HealthKinds.STEPS, updated.toAsk)
        // … or the workouts alone
        assertEquals(HealthKinds.WORKOUTS or HealthKinds.ROUTES, updated.copy(kinds = 7, asked = 7).toAsk)
        // Asked and refused: not again by itself
        assertEquals(0, updated.copy(asked = HealthKinds.ALL).toAsk)
        // A backup from another phone: on, nothing permitted, nothing asked for here
        assertEquals(HealthKinds.ALL, updated.copy(kinds = 0, asked = 0).toAsk)
        // Not while writing is off, where there is no Health Connect, or when nothing is missing
        assertEquals(0, updated.copy(wanted = false).toAsk)
        assertEquals(0, updated.copy(available = false).toAsk)
        assertEquals(0, updated.copy(kinds = HealthKinds.ALL).toAsk)
    }
}
