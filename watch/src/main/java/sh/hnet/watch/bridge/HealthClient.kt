package sh.hnet.watch.bridge

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.core.net.toUri
import sh.hnet.secondos.protocol.wire.HealthHeart
import sh.hnet.secondos.protocol.wire.HealthResting
import sh.hnet.secondos.protocol.wire.HealthSegment
import sh.hnet.secondos.protocol.wire.HealthSegments
import java.security.MessageDigest

/**
 * What the watch measured, from the health app (`sh.hnet.watch.health`) through its provider, behind the signature
 * permission `sh.hnet.watch.permission.HEALTH` (health LOGIKA §29). The health app keeps the data and knows what
 * the phone has taken of them; the bridge carries them across – the steps by the quarter of an hour – and tells it
 * which ones arrived. The provider's contract, `call` only:
 *
 * - `pending` (`limit`, `phone` and `kinds` in the extras): the closed quarters that phone hasn't taken, or took
 *   with other sums – `quarters` (each by its first minute, minutes since 1970 UTC), `steps_of`, `distances` and
 *   `energies` (calories) side by side; for a phone that takes the heart rate its measurements, `heart_at` (seconds
 *   since 1970) and `heart_bpm`, and the days' resting rates as they are now, `resting_days` (days since 1970) and
 *   `resting_of`; `more` when there are others beyond the limit, which is for each of the three;
 * - `taken` (the same arrays but `heart_bpm`, `phone` and `kinds`): the phone has written those down, as they were
 *   sent; null when that wasn't recorded.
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

    /**
     * What the phone with [phoneKey], which writes down [kinds], is to get now, as the message [token], the oldest
     * first and [HealthSegments.MAX] of each kind of thing at most; null when the health app can't be asked (an image
     * without it, the watch not unlocked yet).
     */
    fun pending(phoneKey: ByteArray, kinds: Int, token: Int): HealthSegments? = try {
        val extras = Bundle().apply {
            putInt("limit", HealthSegments.MAX)
            putString("phone", name(phoneKey))
            putInt("kinds", kinds)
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
        if (bundle == null || quarters == null || steps == null || distances == null || energies == null ||
            steps.size != quarters.size || distances.size != quarters.size || energies.size != quarters.size ||
            heart == null || beats == null || beats.size != heart.size || restingDays == null || resting == null || resting.size != restingDays.size
        ) {
            null
        } else {
            HealthSegments(
                token,
                quarters.indices.take(HealthSegments.MAX).map { HealthSegment(quarters[it], steps[it], distances[it], energies[it]) },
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

    private fun name(phoneKey: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(phoneKey).joinToString("") { "%02x".format(it) }

    private companion object {
        const val TAG = "Bridge"
    }
}
