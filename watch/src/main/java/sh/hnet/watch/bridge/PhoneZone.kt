package sh.hnet.watch.bridge

import sh.hnet.secondos.protocol.wire.TimeResponse
import java.time.DateTimeException
import java.time.Instant
import java.time.ZoneId
import java.util.TimeZone

/**
 * The watch's zone for the phone's (LOGIKA-1 §6). The phone's zone data may be years newer than the watch's: a zone may
 * have come since, or its rules changed. So the phone also says how far from UTC it is now and when that changes next,
 * and the watch shows the phone's time either way.
 *
 * Only a zone the watch knows may reach Android: an unknown one ends the system's own process (`AlarmManager.setTimeZone`
 * throws in it), again with every connection (review).
 */
internal object PhoneZone {
    /**
     * The phone's own zone, if it is right here now; otherwise one that has the same time as the phone, best also the
     * same next change, [current] before others, then of the same part of the world. Null: no zone here has that time.
     */
    fun of(phone: TimeResponse, current: String, known: Set<String> = TimeZone.getAvailableIDs().toSet()): String? {
        fun hasTime(id: String) = TimeZone.getTimeZone(id).getOffset(phone.utcMillis) == phone.offsetMillis
        if (phone.zoneId in known && hasTime(phone.zoneId)) return phone.zoneId
        val region = phone.zoneId.substringBefore('/')
        return known.filter(::hasTime).minWithOrNull(
            compareBy({ !changesWith(it, phone) }, { it != current }, { it.substringBefore('/') != region }, { '/' !in it }, { it }),
        )
    }

    private fun changesWith(id: String, phone: TimeResponse): Boolean {
        val next = try {
            ZoneId.of(id).rules.nextTransition(Instant.ofEpochMilli(phone.utcMillis))
        } catch (_: DateTimeException) {
            return false
        }
        return next?.instant?.toEpochMilli() == phone.nextTransitionUtcMillis && next?.offsetAfter?.totalSeconds?.times(1000) == phone.nextOffsetMillis
    }
}
