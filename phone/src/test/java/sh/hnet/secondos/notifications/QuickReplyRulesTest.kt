package sh.hnet.secondos.notifications

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QuickReplyRulesTest {
    @Test fun theListSurvivesStoring() {
        val replies = listOf("OK", "Za chwilę oddzwonię", "On my way")
        assertEquals(replies, QuickReplyRules.decode(QuickReplyRules.encode(replies)))
        assertEquals(emptyList<String>(), QuickReplyRules.decode(QuickReplyRules.encode(emptyList())))
    }

    @Test fun aReplyIsOneLine() {
        assertEquals("a b", QuickReplyRules.clean("  a\nb "))
        assertEquals(listOf("a b", "c"), QuickReplyRules.decode(QuickReplyRules.encode(listOf("a\nb", " ", "c"))))
    }

    @Test fun aDuplicateIsFoundWhateverItsCase() {
        val replies = listOf("OK", "Dziękuję")
        assertTrue(QuickReplyRules.duplicate(replies, " ok "))
        assertTrue(QuickReplyRules.duplicate(replies, "DZIĘKUJĘ"))
        assertFalse(QuickReplyRules.duplicate(replies, "Nie"))
        // The one being edited isn't its own duplicate
        assertFalse(QuickReplyRules.duplicate(replies, "ok", except = 0))
        assertTrue(QuickReplyRules.duplicate(replies, "ok", except = 1))
    }
}
