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

    @Test fun aKindOfDataNeedsAllItsPermissions() {
        assertEquals(HealthKinds.ALL, HealthConnect.kinds { true })
        assertEquals(0, HealthConnect.kinds { false })
        // Steps travel with their distance: one of the two permissions isn't enough
        assertEquals(HealthKinds.ENERGY or HealthKinds.HEART, HealthConnect.kinds { it != distance })
        assertEquals(HealthKinds.STEPS or HealthKinds.HEART, HealthConnect.kinds { it != energy })
        // … and the heart rate with the resting one
        assertEquals(HealthKinds.STEPS or HealthKinds.ENERGY, HealthConnect.kinds { it != resting })
        assertArrayEquals(arrayOf(steps, distance, energy, heart, resting), HealthConnect.permissions())
        assertArrayEquals(arrayOf(heart, resting), HealthConnect.permissions(HealthKinds.HEART))
        assertArrayEquals(arrayOf(energy), HealthConnect.permissions(HealthKinds.ENERGY))
        // Only to write: nothing the app could ask for reads
        assertTrue(HealthConnect.permissions().none { ".READ_" in it })
    }

    @Test fun writingIsOnWithAnyKindPermitted() {
        val all = HealthForwarding(available = true, wanted = true, kinds = HealthKinds.ALL, asked = HealthKinds.ALL, lastWritten = 0)
        assertTrue(all.on)
        assertFalse(all.partlyPermitted || all.nothingPermitted)
        // The steps go on while the energy's permission is missing: a problem to show, not "off"
        val some = all.copy(kinds = HealthKinds.STEPS)
        assertTrue(some.on && some.partlyPermitted && !some.nothingPermitted)
        val none = all.copy(kinds = 0)
        assertTrue(!none.on && none.nothingPermitted && !none.partlyPermitted)
        // Turned off, or no Health Connect: nothing is missing
        assertFalse(none.copy(wanted = false).nothingPermitted || some.copy(wanted = false).partlyPermitted)
        assertFalse(all.copy(available = false).on)
    }

    @Test fun thePageAsksOnceForWhatWasNeverAskedFor() {
        // An update brought the energy and the heart rate: writing is on, their permissions were never asked for
        val updated = HealthForwarding(available = true, wanted = true, kinds = HealthKinds.STEPS, asked = HealthKinds.STEPS, lastWritten = 0)
        assertEquals(HealthKinds.ENERGY or HealthKinds.HEART, updated.toAsk)
        // … or the heart rate alone
        assertEquals(HealthKinds.HEART, updated.copy(kinds = HealthKinds.STEPS or HealthKinds.ENERGY, asked = HealthKinds.STEPS or HealthKinds.ENERGY).toAsk)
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
