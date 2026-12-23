package sh.hnet.secondos.health

import sh.hnet.secondos.protocol.wire.HealthHeart
import sh.hnet.secondos.protocol.wire.HealthPart
import sh.hnet.secondos.protocol.wire.HealthResting
import sh.hnet.secondos.protocol.wire.HealthSegment
import sh.hnet.secondos.protocol.wire.HealthSegments
import sh.hnet.secondos.protocol.wire.WorkoutData
import sh.hnet.secondos.protocol.wire.WorkoutPlace
import java.time.LocalDate
import java.time.ZoneId

/** One record of a quarter: its name in Health Connect, from when until when (milliseconds since 1970), and how much. */
data class Counted(val id: String, val startMs: Long, val endMs: Long, val amount: Long)

/**
 * A quarter of an hour as it goes to Health Connect: its first minute (minutes since 1970, UTC), the steps, the way
 * they made in millimetres and the active energy spent on them in calories (0: none to write). In [parts] where a
 * workout began or ended in it: Health Connect counts of a record that lies partly in a workout the share of its
 * time, so each side of that moment is a record of its own.
 */
data class QuarterWrite(val start: Long, val steps: Long, val distance: Long, val energy: Long = 0, val parts: List<HealthPart> = emptyList()) {
    val startMs: Long get() = start * MINUTE_MS
    val endMs: Long get() = (start + HealthSegments.MINUTES) * MINUTE_MS

    /**
     * The records, their names the same each time the quarter comes: one sent again – steps were added to it late –
     * replaces what was written of it, because its version, the quarter's whole sum, is higher. The first part has
     * the whole quarter's name: it takes the place of what was written before the phone knew of parts.
     */
    val ofSteps: List<Counted> get() = records("steps", steps) { it.steps.toLong() }
    val ofDistance: List<Counted> get() = records("distance", distance) { it.distance }
    val ofEnergy: List<Counted> get() = records("energy", energy) { it.energy }

    private fun records(name: String, whole: Long, of: (HealthPart) -> Long): List<Counted> = when {
        whole == 0L -> emptyList()
        parts.isEmpty() -> listOf(Counted("$name-$start", startMs, endMs, whole))
        else -> parts.filter { of(it) > 0 }.mapIndexed { index, part ->
            Counted(if (index == 0) "$name-$start" else "$name-$start-${index + 1}", startMs + part.from, startMs + part.until, of(part))
        }
    }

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

/** A stretch of a workout that Health Connect is told of, in milliseconds from its start: a pause, or a set of a strength training. */
data class PartOfWorkout(val from: Long, val until: Long, val pause: Boolean)

/**
 * A workout as it goes to Health Connect: its kind as the watch names it, when it was (milliseconds since 1970), its
 * pauses and sets, the way of one that carries and the climb in millimetres, the floors (0: none to write), the heart
 * rate and the route, each with its time from the start.
 */
class WorkoutWrite(
    val kind: String,
    val startMs: Long,
    val endMs: Long,
    val parts: List<PartOfWorkout>,
    val distance: Long,
    val climbed: Long,
    val floors: Int,
    /** A reading a second, a quarter of an hour of them to a record, by the number of that quarter. */
    val heart: Map<Long, List<Pair<Long, Int>>>,
    val route: List<WorkoutPlace>,
) {
    /** The records' names, the same whenever the workout comes: it comes again when there is more of it to write, and takes the place of what there was. */
    val id: String get() = "workout-$startMs"
    val distanceId: String get() = "$id-distance"
    val climbId: String get() = "$id-climb"
    val floorsId: String get() = "$id-floors"
    fun heartId(quarter: Long): String = "$id-heart-$quarter"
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
     * waits on the watch with it. A segment that can't be a quarter of anything at all – not on a quarter of the clock,
     * neither steps nor energy, more than anyone walks or spends, sent twice, or older than a watch keeps its steps ([KEPT_MS]: written under a
     * clock that was wrong, and Health Connect would keep it for good) – is passed over and counted as taken: it would
     * otherwise come again for ever. No more than [HealthSegments.MAX] are looked at.
     */
    fun quarters(segments: List<HealthSegment>, nowMs: Long): Plan<QuarterWrite> {
        val writes = ArrayList<QuarterWrite>()
        val seen = HashSet<Long>()
        var taken = 0
        for (segment in segments.take(HealthSegments.MAX)) {
            val sound = segment.start in 0..MAX_START && segment.start % HealthSegments.MINUTES == 0L &&
                segment.steps in 0..MAX_STEPS && segment.distance in 0..MAX_DISTANCE_MM && segment.energy in 0..MAX_ENERGY_CAL &&
                (segment.steps > 0 || segment.energy > 0)
            if (sound) {
                val write = QuarterWrite(segment.start, segment.steps.toLong(), segment.distance, segment.energy, parts(segment))
                if (write.endMs > nowMs) break
                if (write.startMs >= nowMs - KEPT_MS && seen.add(segment.start)) writes += write
            }
            taken++
        }
        return Plan(writes, taken)
    }

    /** The parts of [segment], if they are parts of it: one after another within the quarter, and together what it has. Otherwise none, and it is written whole. */
    private fun parts(segment: HealthSegment): List<HealthPart> {
        val parts = segment.parts
        var at = 0
        for (part in parts) {
            if (part.from < at || part.until <= part.from || part.steps < 0 || part.distance < 0 || part.energy < 0) return emptyList()
            at = part.until
        }
        val whole = at <= HealthSegments.MINUTES * 60_000 && parts.sumOf { it.steps.toLong() } == segment.steps.toLong() &&
            parts.sumOf { it.energy } == segment.energy && parts.sumOf { it.distance } <= segment.distance
        return if (whole) parts else emptyList()
    }

    /** What to do with a workout: [write] it, if there is anything to; [taken]: the watch may count it as taken then. */
    class WorkoutPlan(val write: WorkoutWrite?, val taken: Boolean)

    /**
     * A workout by the same rules: one from the future waits; one that can't be a workout – before there were any
     * ([FIRST_MS]: a clock that was wrong), over before it began – is taken and not written. Its age is no matter: a
     * watch keeps its workouts until they are deleted. Of what it holds, what can't be is left out. A route longer
     * than Health Connect takes ([MAX_PLACES]) is thinned out evenly; the watch keeps all of it.
     */
    fun workout(data: WorkoutData, nowMs: Long): WorkoutPlan {
        if (data.start < FIRST_MS || data.end <= data.start) return WorkoutPlan(null, taken = true)
        if (data.end > nowMs) return WorkoutPlan(null, taken = false)
        val length = data.end - data.start
        var over = 0L
        val stretches = data.pauses.map { PartOfWorkout(it.from, it.until, pause = true) } +
            // Sets are a strength training's alone: Health Connect takes them in no other
            if (data.kind == STRENGTH) data.sets.map { PartOfWorkout(it.from, it.until, pause = false) } else emptyList()
        val parts = stretches.sortedBy { it.from }.filter { part ->
            (part.from >= over && part.until > part.from && part.until <= length).also { if (it) over = part.until }
        }
        var last = -1L
        val heart = data.heart.readings().filter { (at, bpm) -> (at in last + 1..length && bpm in 1..MAX_BPM).also { if (it) last = at } }
        last = -1L
        val route = data.route.places().filter { place ->
            (place.at in last + 1..length && place.latitude in -90.0..90.0 && place.longitude in -180.0..180.0 && place.accuracy >= 0).also { if (it) last = place.at }
        }
        return WorkoutPlan(
            WorkoutWrite(
                data.kind, data.start, data.end, parts,
                distance = data.distance.takeIf { it in 0..MAX_DISTANCE_MM } ?: 0,
                climbed = data.climbed.takeIf { it in 0..MAX_CLIMB_MM } ?: 0,
                floors = data.floors.takeIf { it in 0..MAX_FLOORS } ?: 0,
                heart = heart.groupBy { (at, _) -> at / (HealthSegments.MINUTES * 60_000) },
                route = if (route.size <= MAX_PLACES) route else List(MAX_PLACES) { route[(it.toLong() * (route.size - 1) / (MAX_PLACES - 1)).toInt()] },
            ),
            taken = true,
        )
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

    /** … a climb (a million metres), and the floors of a workout. */
    private const val MAX_CLIMB_MM = 1_000_000_000L
    private const val MAX_FLOORS = 1_000_000

    /** The kind the watch gives a strength training. */
    const val STRENGTH = "strength"

    /** A record in Health Connect may have a million bytes, a position of a route has 48 of them: some five and a half hours, one a second. */
    const val MAX_PLACES = 20_000

    /** 1 January 2026, UTC: no watch had a workout to tell of before. */
    private const val FIRST_MS = 1_767_225_600_000L

    /** A watch keeps its minutes for 30 days; a day more for two clocks that differ. */
    private const val KEPT_MS = 31 * 24 * 60 * 60_000L

    /** Minutes since 1970 up to the year 6000 or so: times a calendar can hold. */
    private const val MAX_START = Int.MAX_VALUE.toLong()
}
