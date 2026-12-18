package sh.hnet.secondos.notifications

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.text.Collator
import java.util.Locale

/** The notifications page's groups and its search (SPEC §4.9). */
class AppSectionsTest {

    private val collator = Collator.getInstance(Locale.forLanguageTag("pl"))
    private val now = 1_000_000_000_000L
    private val minute = 60_000L
    private val day = 24 * 60 * minute

    private fun app(label: String) = NotifyingApp("test.${Fold.fold(label).replace(' ', '.')}", label)

    private val apps = listOf("Zegar", "Łódź Transport", "aparat", "Kalendarz", "Signal", "Kalkulator", "Lupa", "Muzyka").map(::app)

    private fun sections(recent: Map<String, Long>) = AppSections.of(apps, recent.mapKeys { app(it.key).packageName }, now, collator)

    private fun List<AppRow>.labels() = map { it.app.label }

    @Test
    fun `recent apps come first, newest first, each app once`() {
        val sections = sections(mapOf("Signal" to now - 12 * minute, "Kalendarz" to now - 60 * minute, "Muzyka" to now - 5 * minute))
        assertEquals(listOf("Muzyka", "Signal", "Kalendarz"), sections.recent.labels())
        assertEquals(now - 12 * minute, sections.recent[1].lastPosted)
        assertEquals(listOf("aparat", "Kalkulator", "Lupa", "Łódź Transport", "Zegar"), sections.all.labels())
        assertTrue(sections.all.all { it.lastPosted == null })
    }

    @Test
    fun `the rest is in Polish order whatever the case`() {
        assertEquals(listOf("aparat", "Kalendarz", "Kalkulator", "Lupa", "Łódź Transport", "Muzyka", "Signal", "Zegar"), sections(emptyMap()).all.labels())
    }

    @Test
    fun `an entry older than seven days is not recent`() {
        val sections = sections(mapOf("Signal" to now - 7 * day, "Zegar" to now - 7 * day + 1))
        assertEquals(listOf("Zegar"), sections.recent.labels())
        assertTrue("Signal" in sections.all.labels())
        assertNull(sections.all.first { it.app.label == "Signal" }.lastPosted)
    }

    @Test
    fun `an app listed twice appears once, a recent package that is not installed never`() {
        val sections = AppSections.of(apps + app("Signal"), mapOf("test.gone" to now), now, collator)
        assertEquals(apps.size, sections.all.size)
        assertTrue(sections.recent.isEmpty())
    }

    @Test
    fun `search matches anywhere, ignoring case and diacritics`() {
        val sections = sections(mapOf("Kalendarz" to now - 60 * minute))
        assertEquals(listOf("Kalendarz", "Kalkulator"), sections.search("kal").labels())
        assertEquals(now - 60 * minute, sections.search("kal").first().lastPosted)
        assertEquals(listOf("Łódź Transport"), sections.search("LODZ").labels())
        assertEquals(listOf("Łódź Transport"), sections.search("  łódź   trans ").labels())
        assertEquals(listOf("Kalkulator", "Lupa", "Muzyka"), sections.search("u").labels())
        assertTrue(sections.search("xyz").isEmpty())
    }

    @Test
    fun `an empty query finds everything, the recent ones first`() {
        val sections = sections(mapOf("Zegar" to now))
        assertEquals("Zegar", sections.search(" ").first().app.label)
        assertEquals(apps.size, sections.search("").size)
    }

    @Test
    fun `nothing installed is empty`() {
        assertTrue(AppSections.of(emptyList(), mapOf("test.signal" to now), now, collator).isEmpty)
        assertFalse(sections(emptyMap()).isEmpty)
    }
}
