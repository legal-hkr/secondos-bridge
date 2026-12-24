package sh.hnet.watch.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import sh.hnet.secondos.protocol.wire.TimeResponse
import java.time.Instant
import java.time.ZoneId
import java.util.TimeZone

class PhoneZoneTest {
    private val winter = Instant.parse("2026-01-15T12:00:00Z")
    private val all = TimeZone.getAvailableIDs().toSet()

    /** What the phone says of [zone] at [at], as `WatchLink.timeResponse` does; [rules] other than the zone's own: a phone with newer data. */
    private fun phone(zone: String, at: Instant = winter, rules: String = zone): TimeResponse {
        val r = ZoneId.of(rules).rules
        val next = r.nextTransition(at)
        return TimeResponse(
            utcMillis = at.toEpochMilli(),
            zoneId = zone,
            offsetMillis = r.getOffset(at).totalSeconds * 1000,
            nextTransitionUtcMillis = next?.instant?.toEpochMilli(),
            nextOffsetMillis = next?.offsetAfter?.totalSeconds?.times(1000),
        )
    }

    @Test fun aZoneTheWatchKnowsIsThePhones() {
        assertEquals("Europe/Warsaw", PhoneZone.of(phone("Europe/Warsaw"), "Europe/London"))
        // Also while the watch is in another one with the same time
        assertEquals("Europe/Warsaw", PhoneZone.of(phone("Europe/Warsaw"), "Europe/Berlin"))
    }

    @Test fun anUnknownZoneNeverReachesAndroid() {
        val zone = PhoneZone.of(phone("Europe/Kyiv"), "Europe/Warsaw", all - "Europe/Kyiv")
        // The same time and the same next change, of the same part of the world
        val rules = ZoneId.of(checkNotNull(zone)).rules
        assertEquals(ZoneId.of("Europe/Kyiv").rules.getOffset(winter), rules.getOffset(winter))
        assertEquals(ZoneId.of("Europe/Kyiv").rules.nextTransition(winter), rules.nextTransition(winter))
        assertEquals("Europe", zone.substringBefore('/'))
    }

    @Test fun theZoneChosenOnceStays() {
        val known = all - "Europe/Kyiv"
        assertEquals("Europe/Sofia", PhoneZone.of(phone("Europe/Kyiv"), "Europe/Sofia", known))
        // Only while it has the phone's time
        val chosen = PhoneZone.of(phone("Europe/Kyiv"), "Europe/Warsaw", known)
        assertEquals(chosen, PhoneZone.of(phone("Europe/Kyiv"), checkNotNull(chosen), known))
    }

    @Test fun aZoneWhoseRulesChangedGivesWayToOneWithThePhonesTime() {
        // A country that has left the summer time: the phone knows, the watch doesn't
        val summer = Instant.parse("2026-07-15T12:00:00Z")
        val phone = phone("America/New_York", summer, rules = "America/Panama")
        val zone = checkNotNull(PhoneZone.of(phone, "America/New_York"))
        assertEquals(phone.offsetMillis, TimeZone.getTimeZone(zone).getOffset(summer.toEpochMilli()))
        assertNull(ZoneId.of(zone).rules.nextTransition(summer))
        assertEquals("America", zone.substringBefore('/'))
        // In winter its own zone is right again
        assertEquals("America/New_York", PhoneZone.of(phone("America/New_York", rules = "America/Panama"), zone))
    }

    @Test fun anotherNextChangeIsBetterThanAnotherTime() {
        val odd = phone("Moon/Base", rules = "UTC").copy(offsetMillis = 3_600_000, nextTransitionUtcMillis = 1, nextOffsetMillis = 7)
        val zone = checkNotNull(PhoneZone.of(odd, "Europe/Warsaw"))
        assertEquals("Europe/Warsaw", zone)
    }

    @Test fun aTimeNoZoneHasIsLeftOut() {
        assertNull(PhoneZone.of(phone("Moon/Base", rules = "UTC").copy(offsetMillis = 1), "Europe/Warsaw"))
    }
}
