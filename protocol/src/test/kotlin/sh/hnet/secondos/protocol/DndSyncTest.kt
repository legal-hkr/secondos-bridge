package sh.hnet.secondos.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import sh.hnet.secondos.protocol.sync.DndSync
import sh.hnet.secondos.protocol.wire.DndState

class DndSyncTest {
    private class Fake(var on: Boolean = false, var clock: Long = 100) : DndSync.Device {
        /** A schedule holds Do Not Disturb on: turning it off does nothing. */
        var held = false

        /** Asked for and not applied yet: Android applies a moment later, then says so. */
        var asked: Boolean? = null
        override var last: Boolean? = null
        override var changedAt = 0L
        override fun current() = on
        override fun set(on: Boolean) {
            asked = on
        }
        override fun now() = clock

        /** Android applies what was asked; true when the state changed (its broadcast follows). */
        fun apply(): Boolean {
            val to = asked ?: return false
            asked = null
            if (held && !to || to == on) return false
            on = to
            return true
        }
    }

    /** Two devices and the messages between them, delivered until none is left. */
    private class Pair(val phone: Fake = Fake(), val watch: Fake = Fake()) {
        val phoneSync = DndSync(phone, remoteWinsTies = false)
        val watchSync = DndSync(watch, remoteWinsTies = true)
        private val toWatch = ArrayDeque<DndState>()
        private val toPhone = ArrayDeque<DndState>()
        private val phoneSend: (DndState) -> Unit = { toWatch += it }
        private val watchSend: (DndState) -> Unit = { toPhone += it }
        var messages = 0

        fun connect() {
            phoneSync.onSessionUp(phoneSend)
            watchSync.onSessionUp(watchSend)
            deliver()
        }

        fun disconnect() {
            phoneSync.onSessionDown(phoneSend)
            watchSync.onSessionDown(watchSend)
        }

        fun deliver() {
            while (toWatch.isNotEmpty() || toPhone.isNotEmpty()) {
                messages++
                assertTrue("The two keep answering each other", messages < 20)
                toWatch.removeFirstOrNull()?.let(watchSync::onRemote)
                toPhone.removeFirstOrNull()?.let(phoneSync::onRemote)
                if (watch.apply()) watchSync.onLocalChanged()
                if (phone.apply()) phoneSync.onLocalChanged()
            }
        }
    }

    @Test fun aChangeOnEitherSideReachesTheOther() {
        val pair = Pair()
        pair.connect()
        pair.phone.on = true
        pair.phone.clock = 200
        pair.phoneSync.onLocalChanged()
        pair.deliver()
        assertTrue(pair.watch.on)
        pair.watch.on = false
        pair.watch.clock = 300
        pair.watchSync.onLocalChanged()
        pair.deliver()
        assertEquals(false, pair.phone.on)
    }

    @Test fun theNewerChangeMadeApartWins() {
        val pair = Pair()
        pair.connect()
        pair.disconnect()
        // The phone first, the watch later: the watch's stays
        pair.phone.on = true
        pair.phone.clock = 200
        pair.phoneSync.onLocalChanged()
        pair.phone.on = false
        pair.phone.clock = 250
        pair.phoneSync.onLocalChanged()
        pair.watch.on = true
        pair.watch.clock = 300
        pair.watchSync.onLocalChanged()
        pair.connect()
        assertTrue(pair.phone.on)
        assertTrue(pair.watch.on)
    }

    @Test fun atFirstMeetingThePhoneLeads() {
        // Neither has seen a change yet: the same (unknown) moment, and the watch yields
        val pair = Pair(phone = Fake(on = true), watch = Fake(on = false))
        pair.connect()
        assertTrue(pair.watch.on)
        assertTrue(pair.phone.on)
    }

    @Test fun aTakenStateIsNotSentBack() {
        val pair = Pair()
        pair.connect()
        val before = pair.messages
        pair.phone.on = true
        pair.phone.clock = 200
        pair.phoneSync.onLocalChanged()
        pair.deliver()
        // The device's own broadcast after taking it
        pair.watchSync.onLocalChanged()
        pair.deliver()
        assertEquals(1, pair.messages - before)
    }

    @Test fun aScheduleThatHoldsTheStateIsLeftAlone() {
        val pair = Pair(phone = Fake(on = true), watch = Fake(on = true))
        pair.connect()
        pair.watch.held = true
        pair.phone.on = false
        pair.phone.clock = 200
        pair.phoneSync.onLocalChanged()
        pair.deliver()
        // The watch stays on, and doesn't turn the phone back on
        assertTrue(pair.watch.on)
        assertEquals(false, pair.phone.on)
        pair.watchSync.onLocalChanged()
        pair.deliver()
        assertEquals(false, pair.phone.on)
    }

    @Test fun aChangeJustMadeBeatsAClockThatRunsAhead() {
        // The watch's clock is a minute ahead of the phone's
        val pair = Pair(phone = Fake(clock = 1_000), watch = Fake(clock = 61_000))
        pair.connect()
        pair.watch.on = true
        pair.watchSync.onLocalChanged()
        pair.deliver()
        assertTrue(pair.phone.on)
        // A moment later, on the phone, whose clock says it is earlier
        pair.phone.on = false
        pair.phone.clock = 2_000
        pair.phoneSync.onLocalChanged()
        pair.deliver()
        assertEquals(false, pair.watch.on)
        assertEquals(false, pair.phone.on)
    }

    @Test fun aSessionThatIsNotTheOneUpEndsNothing() {
        val pair = Pair()
        pair.connect()
        pair.phoneSync.onSessionDown { }
        pair.phone.on = true
        pair.phone.clock = 200
        pair.phoneSync.onLocalChanged()
        pair.deliver()
        assertTrue(pair.watch.on)
    }
}
