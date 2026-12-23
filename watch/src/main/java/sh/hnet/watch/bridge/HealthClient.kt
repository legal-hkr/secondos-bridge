package sh.hnet.watch.bridge

import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.core.net.toUri
import sh.hnet.secondos.protocol.wire.HealthHeart
import sh.hnet.secondos.protocol.wire.HealthKinds
import sh.hnet.secondos.protocol.wire.HealthPart
import sh.hnet.secondos.protocol.wire.HealthResting
import sh.hnet.secondos.protocol.wire.HealthSegment
import sh.hnet.secondos.protocol.wire.HealthSegments
import sh.hnet.secondos.protocol.wire.WorkoutBeats
import sh.hnet.secondos.protocol.wire.WorkoutData
import sh.hnet.secondos.protocol.wire.WorkoutPlace
import sh.hnet.secondos.protocol.wire.WorkoutRoute
import sh.hnet.secondos.protocol.wire.WorkoutStretch
import java.io.IOException
import java.security.MessageDigest

/**
 * What the watch measured, from the health app (`sh.hnet.watch.health`) through its provider, behind the signature
 * permission `sh.hnet.watch.permission.HEALTH` (health LOGIKA §29). The health app keeps the data and knows what
 * the phone has taken of them; the bridge carries them across – the steps by the quarter of an hour – and tells it
 * which ones arrived. The provider's contract, by `call`:
 *
 * - `pending` (`limit`, `phone` and `kinds` in the extras): the closed quarters that phone hasn't taken, or took
 *   with other sums – `quarters` (each by its first minute, minutes since 1970 UTC), `steps_of`, `distances` and
 *   `energies` (calories) side by side; for a phone that takes the heart rate its measurements, `heart_at` (seconds
 *   since 1970) and `heart_bpm`, and the days' resting rates as they are now, `resting_days` (days since 1970) and
 *   `resting_of`; `more` when there are others beyond the limit, which is for each of the three. With `in_parts`, for a
 *   phone that knows of workouts, also the quarters without steps, and those a workout began or ended in in parts:
 *   `parts_of` says how many each quarter has, and `part_from`, `part_until`, `part_steps`, `part_distances` and
 *   `part_energies` are all of them one after another;
 * - `taken` (the same arrays but `heart_bpm` and the parts', `phone` and `kinds`): the phone has written those down, as
 *   they were sent; null when that wasn't recorded;
 * - `workout` (`phone`, `kinds`; `except`: ids to pass over): the first workout that phone hasn't got, or not with everything it takes – `id`,
 *   `kind`, `start`, `end`, `pause_from` and `pause_until`, `set_from` and `set_until`, `distance`, `climbed`, `floors`;
 *   an empty bundle: there is none. Its heart rate and its route are rows, by [query][android.content.ContentResolver.query];
 * - `workout_taken` (`id`, `phone`, `kinds`, `with`): the phone has written that workout down.
 *
 * `phone` names the phone without telling its key – the key's digest, written out: the health app keeps what each
 * phone has taken, and a phone paired later starts with nothing taken (it gets everything kept, owner's D117).
 * `kinds` are the kinds of data that phone writes down ([sh.hnet.secondos.protocol.wire.HealthKinds], the same bits
 * in the health app): one that begins to take a kind gets what is kept of it.
 *
 * Nothing of what it carries is ever logged. Used on the bridge's options thread.
 */
class HealthClient(private val context: Context) {
    private val uri: Uri = "content://sh.hnet.watch.health.data/".toUri()

    /** Tells of a workout that is over; its rows are under it. */
    val workouts: Uri = "content://sh.hnet.watch.health.workouts/".toUri()

    /**
     * What the phone with [phoneKey], which writes down [kinds], is to get now, as the message [token], the oldest
     * first and [HealthSegments.MAX] of each kind of thing at most; [inParts]: it knows of workouts. Null when the
     * health app can't be asked (an image without it, the watch not unlocked yet).
     */
    fun pending(phoneKey: ByteArray, kinds: Int, inParts: Boolean, token: Int): HealthSegments? = try {
        val extras = Bundle().apply {
            putInt("limit", HealthSegments.MAX)
            putString("phone", name(phoneKey))
            putInt("kinds", kinds)
            putBoolean("in_parts", inParts)
        }
        val bundle = context.contentResolver.call(uri, "pending", null, extras)
        val quarters = bundle?.getLongArray("quarters")
        val steps = bundle?.getIntArray("steps_of")
        val distances = bundle?.getLongArray("distances")
        val energies = bundle?.getLongArray("energies")
        val heart = bundle?.getLongArray("heart_at")
        val beats = bundle?.getIntArray("heart_bpm")
        val restingDays = bundle?.getLongArray("resting_days")
        val resting = bundle?.getIntArray("resting_of")
        val parts = bundle?.let(::parts)
        if (bundle == null || quarters == null || steps == null || distances == null || energies == null ||
            steps.size != quarters.size || distances.size != quarters.size || energies.size != quarters.size ||
            heart == null || beats == null || beats.size != heart.size || restingDays == null || resting == null || resting.size != restingDays.size ||
            parts == null || parts.size != quarters.size
        ) {
            null
        } else {
            HealthSegments(
                token,
                quarters.indices.take(HealthSegments.MAX).map { HealthSegment(quarters[it], steps[it], distances[it], energies[it], parts[it]) },
                bundle.getBoolean("more"),
                heart.indices.take(HealthSegments.MAX).map { HealthHeart(heart[it], beats[it]) },
                restingDays.indices.take(HealthSegments.MAX).map { HealthResting(restingDays[it], resting[it]) },
            )
        }
    } catch (e: Exception) {
        Log.i(TAG, "Health not read: ${e.javaClass.simpleName}")
        null
    }

    /** The phone with [phoneKey] has written [kinds] of what is in [sent] down. False when the health app didn't record that: it is still the phone's to get. */
    fun taken(sent: HealthSegments, phoneKey: ByteArray, kinds: Int): Boolean = try {
        val segments = sent.segments
        val extras = Bundle().apply {
            putLongArray("quarters", LongArray(segments.size) { segments[it].start })
            putIntArray("steps_of", IntArray(segments.size) { segments[it].steps })
            putLongArray("distances", LongArray(segments.size) { segments[it].distance })
            putLongArray("energies", LongArray(segments.size) { segments[it].energy })
            putIntArray("parts_of", IntArray(segments.size) { segments[it].parts.size })
            putLongArray("heart_at", LongArray(sent.heart.size) { sent.heart[it].at })
            putLongArray("resting_days", LongArray(sent.resting.size) { sent.resting[it].day })
            putIntArray("resting_of", IntArray(sent.resting.size) { sent.resting[it].bpm })
            putString("phone", name(phoneKey))
            putInt("kinds", kinds)
        }
        context.contentResolver.call(uri, "taken", null, extras) != null
    } catch (e: Exception) {
        Log.i(TAG, "Health not told: ${e.javaClass.simpleName}")
        false
    }

    /** The parts of each quarter in [bundle]; null when they don't add up. */
    private fun parts(bundle: Bundle): List<List<HealthPart>>? {
        val counts = bundle.getIntArray("parts_of") ?: return null
        val from = bundle.getIntArray("part_from") ?: return null
        val until = bundle.getIntArray("part_until") ?: return null
        val steps = bundle.getIntArray("part_steps") ?: return null
        val distances = bundle.getLongArray("part_distances") ?: return null
        val energies = bundle.getLongArray("part_energies") ?: return null
        val all = counts.sum()
        if (counts.any { it < 0 } || listOf(from.size, until.size, steps.size, distances.size, energies.size).any { it != all }) return null
        var next = 0
        return counts.map { count -> List(count) { HealthPart(from[next], until[next], steps[next], distances[next], energies[next]).also { next++ } } }
    }

    /** A workout to send: which it is to the health app ([id]), and all of it that the phone takes; null when it couldn't be read. */
    class Workout(val id: Long, val data: WorkoutData?)

    /** The first workout but for [except] that the phone with [phoneKey], which writes down [kinds], hasn't got, or not with all of them; null when there is none, or nobody to ask. */
    fun workout(phoneKey: ByteArray, kinds: Int, except: Set<Long>): Workout? = try {
        val extras = Bundle().apply {
            putString("phone", name(phoneKey))
            putInt("kinds", kinds)
            putLongArray("except", except.toLongArray())
        }
        context.contentResolver.call(uri, "workout", null, extras)?.takeIf { it.containsKey("id") }?.let { Workout(it.getLong("id"), read(it, kinds)) }
    } catch (e: Exception) {
        Log.i(TAG, "Workouts not asked for: ${e.javaClass.simpleName}")
        null
    }

    /** All of the workout the health app told of in [bundle]. */
    private fun read(bundle: Bundle, kinds: Int): WorkoutData? = try {
        val id = bundle.getLong("id")
        val start = bundle.getLong("start")
        val end = bundle.getLong("end")
        fun stretches(from: String, until: String): List<WorkoutStretch> {
            val begins = bundle.getLongArray(from) ?: LongArray(0)
            val ends = bundle.getLongArray(until) ?: LongArray(0)
            return begins.zip(ends) { begin, over -> WorkoutStretch(begin - start, over - start) }
        }
        WorkoutData(
            kind = bundle.getString("kind").orEmpty(),
            start = start,
            end = end,
            pauses = stretches("pause_from", "pause_until"),
            sets = stretches("set_from", "set_until"),
            distance = bundle.getLong("distance"),
            climbed = bundle.getLong("climbed"),
            floors = bundle.getInt("floors"),
            heart = if (kinds and HealthKinds.HEART != 0) WorkoutBeats.of(rows(id, "heart", start, end) { at -> at to getInt(getColumnIndexOrThrow("bpm")) }) else WorkoutBeats(),
            route = if (kinds and HealthKinds.ROUTES != 0) WorkoutRoute.of(rows(id, "route", start, end) { at -> place(at) }) else WorkoutRoute(),
        )
    } catch (e: Exception) {
        Log.i(TAG, "Workout not read: ${e.javaClass.simpleName}")
        null
    }

    private fun Cursor.place(at: Long): WorkoutPlace {
        val altitude = getColumnIndexOrThrow("altitude")
        return WorkoutPlace(
            at,
            getDouble(getColumnIndexOrThrow("latitude")),
            getDouble(getColumnIndexOrThrow("longitude")),
            if (isNull(altitude)) null else getDouble(altitude),
            getDouble(getColumnIndexOrThrow("accuracy")),
        )
    }

    /** The rows [of] the workout [id], those between its [start] and its [end], each [read] with its time from the start. */
    private fun <T> rows(id: Long, of: String, start: Long, end: Long, read: Cursor.(Long) -> T): List<T> {
        val address = workouts.buildUpon().appendPath(id.toString()).appendPath(of).build()
        // None at all is another thing than nobody to ask: a workout would go without its route, and stay without it
        val cursor = context.contentResolver.query(address, null, null, null, null) ?: throw IOException("No answer")
        return cursor.use {
            val at = it.getColumnIndexOrThrow("at")
            buildList {
                while (it.moveToNext()) {
                    val time = it.getLong(at)
                    if (time in start..end) add(it.read(time - start))
                }
            }
        }
    }

    /** The phone with [phoneKey] has written the workout [id] down, with [with] of the [kinds] it takes. False when the health app didn't record that. */
    fun workoutTaken(id: Long, with: Int, phoneKey: ByteArray, kinds: Int): Boolean = try {
        val extras = Bundle().apply {
            putLong("id", id)
            putInt("with", with)
            putString("phone", name(phoneKey))
            putInt("kinds", kinds)
        }
        context.contentResolver.call(uri, "workout_taken", null, extras) != null
    } catch (e: Exception) {
        Log.i(TAG, "Workout not told: ${e.javaClass.simpleName}")
        false
    }

    private fun name(phoneKey: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(phoneKey).joinToString("") { "%02x".format(it) }

    private companion object {
        const val TAG = "Bridge"
    }
}
