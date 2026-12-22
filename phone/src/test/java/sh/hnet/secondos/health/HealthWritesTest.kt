package sh.hnet.secondos.health

import org.junit.Assert.assertEquals
import org.junit.Test
import sh.hnet.secondos.protocol.wire.HealthHeart
import sh.hnet.secondos.protocol.wire.HealthResting
import sh.hnet.secondos.protocol.wire.HealthSegment
import sh.hnet.secondos.protocol.wire.HealthSegments
import java.time.LocalDate
import java.time.ZoneId

class HealthWritesTest {
    /** 20 Dec 2026, 12:00 UTC, in minutes since 1970: on a quarter of the clock. */
    private val noon = 29_962_800L
    private val now = (noon + 61) * 60_000

    @Test fun quartersThatAreOverAreWrittenAndTaken() {
        val plan = HealthWrites.quarters(listOf(HealthSegment(noon, 120, 96_000), HealthSegment(noon + 15, 300, 240_000), HealthSegment(noon + 45, 40, 0)), now)
        assertEquals(listOf(QuarterWrite(noon, 120, 96_000), QuarterWrite(noon + 15, 300, 240_000), QuarterWrite(noon + 45, 40, 0)), plan.writes)
        assertEquals(3, plan.taken)
        // A quarter of an hour each, named by its first minute
        val write = plan.writes[0]
        assertEquals(noon * 60_000, write.startMs)
        assertEquals(15 * 60_000L, write.endMs - write.startMs)
        assertEquals("steps-$noon", write.stepsId)
        assertEquals("distance-$noon", write.distanceId)
        assertEquals("energy-$noon", write.energyId)
    }

    @Test fun theEnergyOfAQuarterGoesWithIt() {
        // Calories, as the watch sends them; none from a watch that doesn't count them
        val plan = HealthWrites.quarters(listOf(HealthSegment(noon, 120, 96_000, 3_408), HealthSegment(noon + 15, 300, 240_000)), now)
        assertEquals(listOf(QuarterWrite(noon, 120, 96_000, 3_408), QuarterWrite(noon + 15, 300, 240_000, 0)), plan.writes)
        // Less than none, or more than Health Connect takes in one record: not a quarter anyone walked
        val unsound = HealthWrites.quarters(listOf(HealthSegment(noon, 120, 96_000, -1), HealthSegment(noon + 15, 120, 96_000, 1_000_000_001), HealthSegment(noon + 30, 120, 96_000, 1_000_000_000)), now)
        assertEquals(listOf(QuarterWrite(noon + 30, 120, 96_000, 1_000_000_000)), unsound.writes)
        assertEquals(3, unsound.taken)
    }

    @Test fun aQuarterFromTheFutureWaitsWithWhatFollowsIt() {
        // The watch's clock is ahead: its last quarter isn't over by the phone's time
        val plan = HealthWrites.quarters(listOf(HealthSegment(noon, 120, 96_000), HealthSegment(noon + 60, 10, 8_000), HealthSegment(noon + 15, 30, 24_000)), now)
        assertEquals(listOf(QuarterWrite(noon, 120, 96_000)), plan.writes)
        assertEquals(1, plan.taken)
        // Over to the minute is over
        assertEquals(1, HealthWrites.quarters(listOf(HealthSegment(noon + 45, 10, 8_000)), (noon + 60) * 60_000).taken)
        assertEquals(0, HealthWrites.quarters(listOf(HealthSegment(noon + 45, 10, 8_000)), (noon + 60) * 60_000 - 1).taken)
    }

    @Test fun whatCannotBeAQuarterOfStepsIsPassedOver() {
        val plan = HealthWrites.quarters(
            listOf(
                // Not on a quarter of the clock, no steps, fewer than none, more than anyone walks, a distance below nothing, before 1970
                HealthSegment(noon + 1, 10, 8_000),
                HealthSegment(noon, 0, 0),
                HealthSegment(noon, -5, 8_000),
                HealthSegment(noon, 1_000_001, 8_000),
                HealthSegment(noon, 10, -1),
                HealthSegment(-15, 10, 8_000),
                HealthSegment(noon, 10, 8_000),
                // The same quarter once more: the first stands
                HealthSegment(noon, 12, 9_600),
            ),
            now,
        )
        assertEquals(listOf(QuarterWrite(noon, 10, 8_000)), plan.writes)
        // All of them are taken: none would ever come differently
        assertEquals(8, plan.taken)
    }

    @Test fun whatIsOlderThanAWatchKeepsIsPassedOver() {
        // Steps written while the watch's clock was years behind: taken, so that they don't come again, and not written
        val day = 24 * 60L
        val plan = HealthWrites.quarters(listOf(HealthSegment(noon - 3000 * day, 10, 8_000), HealthSegment(noon - 32 * day, 10, 8_000), HealthSegment(noon - 30 * day, 10, 8_000), HealthSegment(noon, 10, 8_000)), now)
        assertEquals(listOf(QuarterWrite(noon - 30 * day, 10, 8_000), QuarterWrite(noon, 10, 8_000)), plan.writes)
        assertEquals(4, plan.taken)
    }

    @Test fun noMoreThanAMessageHoldsIsLookedAt() {
        val many = List(HealthSegments.MAX + 5) { HealthSegment(noon - 15L * (HealthSegments.MAX + 5 - it), 10, 8_000) }
        val plan = HealthWrites.quarters(many, now)
        assertEquals(HealthSegments.MAX, plan.writes.size)
        assertEquals(HealthSegments.MAX, plan.taken)
        assertEquals(HealthWrites.Plan<QuarterWrite>(emptyList(), 0), HealthWrites.quarters(emptyList(), now))
    }

    @Test fun aMeasurementOfTheHeartRateIsWrittenOnceAndAtItsTime() {
        val at = noon * 60
        // The same one twice, no pulse, more than any heart does, older than a watch keeps, then one still to come
        val month = 32 * 24 * 60 * 60L
        val plan = HealthWrites.heart(
            listOf(HealthHeart(at - month, 60), HealthHeart(at, 74), HealthHeart(at, 75), HealthHeart(at + 5, 0), HealthHeart(at + 6, 301), HealthHeart(at + 60, 81), HealthHeart(at + 61 * 60, 90), HealthHeart(at + 70, 70)),
            now,
        )
        assertEquals(listOf(HeartWrite(at, 74), HeartWrite(at + 60, 81)), plan.writes)
        assertEquals(6, plan.taken)
        assertEquals(noon * 60_000, plan.writes[0].startMs)
        assertEquals(1000L, plan.writes[0].endMs - plan.writes[0].startMs)
        assertEquals("heart-$at", plan.writes[0].id)
        assertEquals(HealthWrites.Plan<HeartWrite>(emptyList(), 0), HealthWrites.heart(emptyList(), now))
    }

    @Test fun aDaysRestingHeartRateIsWrittenAtTheDaysBeginning() {
        val warsaw = ZoneId.of("Europe/Warsaw")
        val today = LocalDate.parse("2026-12-20").toEpochDay()
        val plan = HealthWrites.resting(listOf(HealthResting(today - 40, 60), HealthResting(today - 1, 58), HealthResting(today, 0), HealthResting(today, 57), HealthResting(today + 1, 56)), now, warsaw)
        assertEquals(listOf(today - 1 to 58L, today to 57L), plan.writes.map { it.day to it.bpm })
        assertEquals(4, plan.taken)
        // Midnight in Warsaw is 23:00 of the day before in UTC
        assertEquals((noon - 13 * 60) * 60_000, plan.writes[1].atMs)
        assertEquals("resting-$today", plan.writes[1].id)
        // Where the day hasn't begun yet it waits
        assertEquals(0, HealthWrites.resting(listOf(HealthResting(today, 57)), (noon - 6 * 60) * 60_000, ZoneId.of("America/Los_Angeles")).taken)
    }
}
