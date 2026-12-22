package sh.hnet.secondos.health

import sh.hnet.secondos.protocol.wire.HealthHeart
import sh.hnet.secondos.protocol.wire.HealthResting
import sh.hnet.secondos.protocol.wire.HealthSegment
import sh.hnet.secondos.protocol.wire.HealthSegments
import java.time.LocalDate
import java.time.ZoneId

/**
 * A quarter of an hour of steps as it goes to Health Connect: its first minute (minutes since 1970, UTC), the steps,
 * the way they made in millimetres and the active energy spent on them in calories (0: none to write).
 */
data class QuarterWrite(val start: Long, val steps: Long, val distance: Long, val energy: Long = 0) {
    val startMs: Long get() = start * MINUTE_MS
    val endMs: Long get() = (start + HealthSegments.MINUTES) * MINUTE_MS

    /**
     * The records' names in Health Connect, the same each time the quarter comes: a quarter sent again – steps were
     * added to it late – replaces what was written of it, because its version, the sum itself, is higher.
     */
    val stepsId: String get() = "steps-$start"
    val distanceId: String get() = "distance-$start"
    val energyId: String get() = "energy-$start"

    private companion object {
        const val MINUTE_MS = 60_000L
    }
}

/** A measurement of the heart rate as it goes to Health Connect: when (seconds since 1970, UTC) and the beats a minute. */
data class HeartWrite(val at: Long, val bpm: Long) {
    val startMs: Long get() = at * SECOND_MS

    /** Health Connect keeps the heart rate as stretches of time with values in them: a measurement is a second of one. */
    val endMs: Long get() = startMs + SECOND_MS

    /** The same name each time it comes: a measurement is written once, whatever else is sent again. */
    val id: String get() = "heart-$at"

    private companion object {
        const val SECOND_MS = 1000L
    }
}

/**
 * A day's resting heart rate as it goes to Health Connect: the day (days since 1970), the beats a minute, and the
 * moment it is written at – the day's first, by the phone's time zone: the value is of the whole day.
 */
data class RestingWrite(val day: Long, val bpm: Long, val atMs: Long) {
    /** One record a day: the day's value, sent again when it changed, replaces the one before. */
    val id: String get() = "resting-$day"
}

/** What of one message goes to Health Connect; [version]: of the days' resting heart rates, higher with every message. */
class HealthBatch(val quarters: List<QuarterWrite>, val heart: List<HeartWrite>, val resting: List<RestingWrite>, val version: Long) {
    val empty: Boolean get() = quarters.isEmpty() && heart.isEmpty() && resting.isEmpty()
}

/**
 * What the phone does with what the watch sent (health LOGIKA §29, §51). Pure Kotlin, so it is unit-tested.
 */
object HealthWrites {
    /** [writes] go to Health Connect; once they are there, the watch is told that the first [taken] of what it sent are taken. */
    data class Plan<T>(val writes: List<T>, val taken: Int)

    /**
     * The segments in their order, until one that can't be written yet: a quarter that isn't over by the phone's own
     * time ([nowMs]; the watch's clock is ahead) – Health Connect takes nothing from the future, and what follows it
     * waits on the watch with it. A segment that can't be a quarter of steps at all – not on a quarter of the clock,
     * no steps, more than anyone walks or spends, sent twice, or older than a watch keeps its steps ([KEPT_MS]: written under a
     * clock that was wrong, and Health Connect would keep it for good) – is passed over and counted as taken: it would
     * otherwise come again for ever. No more than [HealthSegments.MAX] are looked at.
     */
    fun quarters(segments: List<HealthSegment>, nowMs: Long): Plan<QuarterWrite> {
        val writes = ArrayList<QuarterWrite>()
        val seen = HashSet<Long>()
        var taken = 0
        for (segment in segments.take(HealthSegments.MAX)) {
            val sound = segment.start in 0..MAX_START && segment.start % HealthSegments.MINUTES == 0L &&
                segment.steps in 1..MAX_STEPS && segment.distance in 0..MAX_DISTANCE_MM && segment.energy in 0..MAX_ENERGY_CAL
            if (sound) {
                val write = QuarterWrite(segment.start, segment.steps.toLong(), segment.distance, segment.energy)
                if (write.endMs > nowMs) break
                if (write.startMs >= nowMs - KEPT_MS && seen.add(segment.start)) writes += write
            }
            taken++
        }
        return Plan(writes, taken)
    }

    /** The measurements of the heart rate by the same rules: one from the future waits, what can't be one is passed over. */
    fun heart(measurements: List<HealthHeart>, nowMs: Long): Plan<HeartWrite> {
        val writes = ArrayList<HeartWrite>()
        val seen = HashSet<Long>()
        var taken = 0
        for (measurement in measurements.take(HealthSegments.MAX)) {
            if (measurement.at in 0..MAX_START * 60 && measurement.bpm in 1..MAX_BPM) {
                val write = HeartWrite(measurement.at, measurement.bpm.toLong())
                if (write.endMs > nowMs) break
                if (write.startMs >= nowMs - KEPT_MS && seen.add(measurement.at)) writes += write
            }
            taken++
        }
        return Plan(writes, taken)
    }

    /**
     * The days' resting heart rates, by the same rules again. A day begins with the phone's own time zone, [zone]:
     * where it hasn't begun yet, the watch is further east than the phone, and the day waits.
     */
    fun resting(days: List<HealthResting>, nowMs: Long, zone: ZoneId): Plan<RestingWrite> {
        val writes = ArrayList<RestingWrite>()
        val seen = HashSet<Long>()
        var taken = 0
        for (day in days.take(HealthSegments.MAX)) {
            if (day.day in 0..MAX_START / (24 * 60) && day.bpm in 1..MAX_BPM) {
                val begins = LocalDate.ofEpochDay(day.day).atStartOfDay(zone).toInstant().toEpochMilli()
                if (begins > nowMs) break
                if (begins >= nowMs - KEPT_MS && seen.add(day.day)) writes += RestingWrite(day.day, day.bpm.toLong(), begins)
            }
            taken++
        }
        return Plan(writes, taken)
    }

    /** Health Connect's own bounds for one record of steps, of distance and of active energy (a million steps, a million metres, a million kilocalories). */
    private const val MAX_STEPS = 1_000_000
    private const val MAX_DISTANCE_MM = 1_000_000_000L
    private const val MAX_ENERGY_CAL = 1_000_000_000L

    /** And for a heart rate. */
    private const val MAX_BPM = 300

    /** A watch keeps its minutes for 30 days; a day more for two clocks that differ. */
    private const val KEPT_MS = 31 * 24 * 60 * 60_000L

    /** Minutes since 1970 up to the year 6000 or so: times a calendar can hold. */
    private const val MAX_START = Int.MAX_VALUE.toLong()
}
