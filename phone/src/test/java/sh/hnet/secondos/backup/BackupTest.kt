package sh.hnet.secondos.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupTest {
    private val backup = BackupFile(
        appVersion = "0.1.0", appVersionCode = 1, createdAt = "2026-12-18T18:00:00Z",
        settings = BackupSettings(dndTogether = false), appsOff = listOf("a.b", "c.d"), quickReplies = listOf("OK", "Dziękuję"),
    )

    @Test fun aBackupReadsBackAsWritten() {
        assertEquals(BackupCheck.Valid(backup), Backup.check(Backup.encode(backup)))
    }

    @Test fun whatIsNotOursIsToldApart() {
        assertTrue(Backup.check("not json") is BackupCheck.NotOurs)
        assertTrue(Backup.check("[1]") is BackupCheck.NotOurs)
        assertTrue(Backup.check("""{"format":"sh.hnet.news.backup","formatVersion":1}""") is BackupCheck.NotOurs)
        assertTrue(Backup.check("""{"format":"sh.hnet.secondos.backup"}""") is BackupCheck.NotOurs)
        // A version that isn't a number of its own
        assertTrue(Backup.check("""{"format":"sh.hnet.secondos.backup","formatVersion":[1]}""") is BackupCheck.NotOurs)
        assertTrue(Backup.check("""{"format":"sh.hnet.secondos.backup","formatVersion":{}}""") is BackupCheck.NotOurs)
        assertTrue(Backup.check("""{"format":"sh.hnet.secondos.backup","formatVersion":0}""") is BackupCheck.NotOurs)
        assertTrue(Backup.check("""{"format":["sh.hnet.secondos.backup"],"formatVersion":1}""") is BackupCheck.NotOurs)
        // Ours, but without what every backup has
        assertTrue(Backup.check("""{"format":"sh.hnet.secondos.backup","formatVersion":1}""") is BackupCheck.NotOurs)
    }

    @Test fun aLaterFormatIsNotRead() {
        assertEquals(BackupCheck.Newer(2), Backup.check(Backup.encode(backup.copy(formatVersion = 2))))
    }

    @Test fun whatALaterVersionAddsIsSkippedAndWhatAnEarlierLacksIsAbsent() {
        val text = """{"format":"sh.hnet.secondos.backup","formatVersion":1,"appVersion":"0.1.0","appVersionCode":1,"createdAt":"x","later":{"a":1}}"""
        val read = (Backup.check(text) as BackupCheck.Valid).backup
        assertNull(read.settings.dndTogether)
        assertNull(read.quickReplies)
        assertEquals(emptyList<String>(), read.appsOff)
    }

    @Test fun onlyPackageNamesAreTakenAsApps() {
        val file = backup.copy(appsOff = listOf(" a.b ", "a.b", "", "no dots", "x.y_z9", "1.bad", "a".repeat(300) + ".b"))
        assertEquals(setOf("a.b", "x.y_z9"), Backup.appsOff(file))
    }
}
