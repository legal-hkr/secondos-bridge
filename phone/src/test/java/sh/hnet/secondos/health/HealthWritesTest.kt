package sh.hnet.secondos.health

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import sh.hnet.secondos.protocol.wire.HealthHeart
import sh.hnet.secondos.protocol.wire.HealthPart
import sh.hnet.secondos.protocol.wire.HealthResting
import sh.hnet.secondos.protocol.wire.HealthSegment
import sh.hnet.secondos.protocol.wire.HealthSegments
import sh.hnet.secondos.protocol.wire.WorkoutBeats
import sh.hnet.secondos.protocol.wire.WorkoutData
import sh.hnet.secondos.protocol.wire.WorkoutPlace
import sh.hnet.secondos.protocol.wire.WorkoutRoute
import sh.hnet.secondos.protocol.wire.WorkoutStretch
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
        assertEquals(listOf(Counted("steps-$noon", write.startMs, write.endMs, 120)), write.ofSteps)
        assertEquals(listOf(Counted("distance-$noon", write.startMs, write.endMs, 96_000)), write.ofDistance)
        // None of what there is none of
        assertEquals(emptyList<Counted>(), write.ofEnergy)
    }

    @Test fun aQuarterAWorkoutBeganInIsWrittenInItsParts() {
        val before = HealthPart(0, 300_000, 20, 16_000, 568)
        val after = HealthPart(300_000, 900_000, 100, 80_000, 2_840)
        val write = HealthWrites.quarters(listOf(HealthSegment(noon, 120, 96_000, 3_408, listOf(before, after))), now).writes.single()
        val start = noon * 60_000
        // The first has the whole quarter's name: it takes the place of what was written whole
        assertEquals(listOf(Counted("steps-$noon", start, start + 300_000, 20), Counted("steps-$noon-2", start + 300_000, start + 900_000, 100)), write.ofSteps)
        assertEquals(listOf(Counted("distance-$noon", start, start + 300_000, 16_000), Counted("distance-$noon-2", start + 300_000, start + 900_000, 80_000)), write.ofDistance)
        assertEquals(listOf(Counted("energy-$noon", start, start + 300_000, 568), Counted("energy-$noon-2", start + 300_000, start + 900_000, 2_840)), write.ofEnergy)
        // A part with none of something is no record of it, and the name is the first one's that has any
        val ride = HealthWrites.quarters(listOf(HealthSegment(noon, 20, 16_000, 60_568, listOf(HealthPart(0, 600_000, 0, 0, 60_000), HealthPart(600_000, 900_000, 20, 16_000, 568)))), now).writes.single()
        assertEquals(listOf(Counted("steps-$noon", start + 600_000, start + 900_000, 20)), ride.ofSteps)
        assertEquals(listOf("energy-$noon", "energy-$noon-2"), ride.ofEnergy.map { it.id })
    }

    @Test fun partsThatArentTheQuartersAreNotTaken() {
        fun written(vararg parts: HealthPart) = HealthWrites.quarters(listOf(HealthSegment(noon, 120, 96_000, 3_408, parts.toList())), now).writes.single().parts.size
        val before = HealthPart(0, 300_000, 20, 16_000, 568)
        val after = HealthPart(300_000, 900_000, 100, 80_000, 2_840)
        assertEquals(2, written(before, after))
        // Over each other, out of order, past the quarter's end, turned round, too few steps, too much energy: the quarter goes whole
        assertEquals(0, written(before, after.copy(from = 299_999)))
        assertEquals(0, written(after, before))
        assertEquals(0, written(before, after.copy(until = 900_001)))
        assertEquals(0, written(before.copy(from = 300_000, until = 0), after))
        assertEquals(0, written(before, after.copy(steps = 99)))
        assertEquals(0, written(before, after.copy(energy = 2_841)))
        // What was walked beside a bicycle is in no part: less of a way is right, more isn't
        assertEquals(2, written(before.copy(distance = 0), after))
        assertEquals(0, written(before.copy(distance = 16_001), after))
    }

    @Test fun aQuarterOfNothingButEnergyIsWritten() {
        // A ride: no step in it
        val plan = HealthWrites.quarters(listOf(HealthSegment(noon, 0, 0, 105_000)), now)
        assertEquals(1, plan.taken)
        assertEquals(emptyList<Counted>(), plan.writes.single().ofSteps + plan.writes.single().ofDistance)
        assertEquals(listOf(105_000L), plan.writes.single().ofEnergy.map { it.amount })
    }

    /** An hour's workout that ended a minute ago. */
    private val hour = WorkoutData(kind = "bike", start = now - 61 * 60_000, end = now - 60_000)

    @Test fun aWorkoutIsWrittenOnceItIsOver() {
        val plan = HealthWrites.workout(hour.copy(distance = 21_000_000, climbed = 6100, floors = 2), now)
        val write = plan.write!!
        assertTrue(plan.taken)
        assertEquals("workout-${hour.start}", write.id)
        assertEquals(listOf(21_000_000L, 6100L, 2L), listOf(write.distance, write.climbed, write.floors.toLong()))
        // Over a moment from now, by the phone's clock: it waits
        val early = HealthWrites.workout(hour, hour.end - 1)
        assertTrue(early.write == null && !early.taken)
        // Written under a clock that was wrong, or no workout at all: nothing to write, nor to wait for
        for (none in listOf(hour.copy(start = 60_000, end = 120_000), hour.copy(end = hour.start), WorkoutData())) {
            val nothing = HealthWrites.workout(none, now)
            assertTrue(nothing.write == null && nothing.taken)
        }
        // However old: a watch keeps its workouts
        assertTrue(HealthWrites.workout(hour.copy(start = hour.start - 200L * 24 * 3600_000, end = hour.end - 200L * 24 * 3600_000), now).write != null)
    }

    @Test fun pausesAndSetsFollowEachOther() {
        val pauses = listOf(WorkoutStretch(600_000, 660_000), WorkoutStretch(3_000_000, 3_600_000))
        val sets = listOf(WorkoutStretch(0, 40_000), WorkoutStretch(100_000, 160_000), WorkoutStretch(650_000, 700_000), WorkoutStretch(2_000_000, 1_999_000), WorkoutStretch(3_600_000, 3_700_000))
        // The third began in a pause, the fourth ends before it began, the last is after the end: Health Connect would refuse all of it
        assertEquals(
            listOf(PartOfWorkout(0, 40_000, false), PartOfWorkout(100_000, 160_000, false), PartOfWorkout(600_000, 660_000, true), PartOfWorkout(3_000_000, 3_600_000, true)),
            HealthWrites.workout(hour.copy(kind = "strength", pauses = pauses, sets = sets), now).write!!.parts,
        )
        // Nothing else has sets
        assertEquals(2, HealthWrites.workout(hour.copy(pauses = pauses, sets = sets), now).write!!.parts.size)
    }

    @Test fun aWorkoutsHeartRateIsWrittenByTheQuarter() {
        val beats = listOf(0L to 90, 1000L to 91, 1000L to 92, 2000L to 0, 899_999L to 120, 900_000L to 121, 3_600_000L to 130, 3_600_001L to 131)
        val write = HealthWrites.workout(hour.copy(heart = WorkoutBeats.of(beats)), now).write!!
        assertEquals(mapOf(0L to listOf(0L to 90, 1000L to 91, 899_999L to 120), 1L to listOf(900_000L to 121), 4L to listOf(3_600_000L to 130)), write.heart)
        assertEquals("workout-${hour.start}-heart-1", write.heartId(1))
    }

    @Test fun aRouteTooLongForHealthConnectIsThinnedOut() {
        fun place(at: Long, latitude: Double = 52.0) = WorkoutPlace(at, latitude, 21.0, 110.0, 4.0)
        val short = hour.copy(route = WorkoutRoute.of(listOf(place(0), place(1000), place(1000), place(2000, 90.5), place(3000), place(3_600_001))))
        assertEquals(listOf(0L, 1000L, 3000L), HealthWrites.workout(short, now).write!!.route.map { it.at })
        val seconds = 8 * 3600
        val long = hour.copy(start = hour.end - seconds * 1000L, route = WorkoutRoute.of(List(seconds) { place(it * 1000L) }))
        val route = HealthWrites.workout(long, now).write!!.route
        assertEquals(HealthWrites.MAX_PLACES, route.size)
        // From its beginning to its end, evenly
        assertEquals(listOf(0L, (seconds - 1) * 1000L), listOf(route.first().at, route.last().at))
        assertTrue(route.zipWithNext { a, b -> b.at - a.at }.all { it in 1000..2000 })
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
                // Not on a quarter of the clock, neither steps nor energy, fewer than none, more than anyone walks, a distance below nothing, before 1970
                HealthSegment(noon + 1, 10, 8_000),
                HealthSegment(noon, 0, 8_000),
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
