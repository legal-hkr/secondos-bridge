package sh.hnet.secondos.health

import sh.hnet.secondos.protocol.wire.HealthSegment
import sh.hnet.secondos.protocol.wire.HealthSegments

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

/**
 * What the phone does with the quarters the watch sent (health LOGIKA §29). Pure Kotlin, so it is unit-tested.
 */
object HealthWrites {
    /** [writes] go to Health Connect; once they are there, the watch is told that the first [taken] segments are taken. */
    data class Plan(val writes: List<QuarterWrite>, val taken: Int)

    /**
     * The segments in their order, until one that can't be written yet: a quarter that isn't over by the phone's own
     * time ([nowMs]; the watch's clock is ahead) – Health Connect takes nothing from the future, and what follows it
     * waits on the watch with it. A segment that can't be a quarter of steps at all – not on a quarter of the clock,
     * no steps, more than anyone walks or spends, sent twice, or older than a watch keeps its steps ([KEPT_MS]: written under a
     * clock that was wrong, and Health Connect would keep it for good) – is passed over and counted as taken: it would
     * otherwise come again for ever. No more than [HealthSegments.MAX] are looked at.
     */
    fun plan(segments: List<HealthSegment>, nowMs: Long): Plan {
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

    /** Health Connect's own bounds for one record of steps, of distance and of active energy (a million steps, a million metres, a million kilocalories). */
    private const val MAX_STEPS = 1_000_000
    private const val MAX_DISTANCE_MM = 1_000_000_000L
    private const val MAX_ENERGY_CAL = 1_000_000_000L

    /** A watch keeps its minutes for 30 days; a day more for two clocks that differ. */
    private const val KEPT_MS = 31 * 24 * 60 * 60_000L

    /** Minutes since 1970 up to the year 6000 or so: times a calendar can hold. */
    private const val MAX_START = Int.MAX_VALUE.toLong()
}
