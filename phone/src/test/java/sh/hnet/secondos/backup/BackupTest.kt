package sh.hnet.secondos.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import sh.hnet.secondos.protocol.wire.OptionKeys
import sh.hnet.secondos.protocol.wire.OptionValue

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

    // ---- The watch's settings ----

    private val watch = WatchBackupFile(
        appVersion = "0.1.0", appVersionCode = 1, createdAt = "2026-12-19T12:00:00Z", watchSystem = "0.1",
        options = listOf(
            WatchBackupOption("display_brightness", number = 7),
            WatchBackupOption("display_brightness_auto", bool = false),
            WatchBackupOption("display_timeout", number = 30_000),
            WatchBackupOption("language", string = "pl-PL"),
            WatchBackupOption("wrist_raise", bool = true),
        ),
    )

    private fun now(vararg changed: OptionValue): List<OptionValue> {
        val base = listOf(
            OptionValue("display_brightness_auto", boolValue = true),
            OptionValue("display_brightness", numberValue = 7, numberChoices = (1L..10L).toList()),
            OptionValue("display_timeout", numberValue = 15_000, numberChoices = listOf(10_000, 15_000, 30_000, 60_000)),
            OptionValue("language", stringValue = "en-US", stringChoices = listOf("en-US", "pl-PL")),
            OptionValue("wrist_raise", boolValue = true),
            OptionValue("about_serial", stringValue = "S", writable = false),
            OptionValue("always_on", boolValue = false, available = false),
        )
        return base.map { option -> changed.firstOrNull { it.key == option.key } ?: option }
    }

    @Test fun aWatchBackupIsToldFromTheApps() {
        assertEquals(BackupCheck.Watch(watch), Backup.check(Backup.encode(watch)))
        assertEquals(BackupCheck.Newer(2), Backup.check(Backup.encode(watch.copy(formatVersion = 2))))
        assertEquals(BackupCheck.Valid(backup), Backup.check(Backup.encode(backup)))
    }

    @Test fun aWatchBackupKeepsWhatThePhoneCanChange() {
        val kept = WatchBackup.snapshot(now())
        assertEquals(listOf("display_brightness_auto", "display_brightness", "display_timeout", "language", "wrist_raise"), kept.map { it.key })
        assertEquals(WatchBackupOption("display_timeout", number = 15_000), kept[2])
    }

    @Test fun aRestoreSendsOnlyWhatDiffersTheModeBeforeTheLevel() {
        val plan = WatchBackup.plan(watch, now())
        // The level is the same number, but of the other mode: sent after the mode
        assertEquals(listOf("display_brightness_auto", "display_brightness", "display_timeout", "language"), plan.changes.map { it.key })
        assertEquals(5, plan.wanted.size)
        assertTrue(plan.left.isEmpty())
        // The same mode, the same level: neither is sent
        assertEquals(listOf("display_timeout", "language"), WatchBackup.plan(watch, now(OptionValue("display_brightness_auto", boolValue = false))).changes.map { it.key })
    }

    @Test fun whatTheWatchDoesNotTakeIsLeft() {
        val file = watch.copy(
            options = listOf(
                WatchBackupOption("display_timeout", number = 120_000),
                WatchBackupOption("language", string = "de-DE"),
                WatchBackupOption("about_serial", string = "X"),
                WatchBackupOption("always_on", bool = true),
                WatchBackupOption("not_here", bool = true),
                WatchBackupOption("wrist_raise", number = 1),
                WatchBackupOption("Bad Key", bool = true),
                WatchBackupOption("wrist_raise", bool = false),
            ),
        )
        val plan = WatchBackup.plan(file, now())
        assertTrue(plan.changes.isEmpty())
        assertTrue(plan.wanted.isEmpty())
        // The key that isn't one, the second "wrist_raise" and what the watch only tells aren't even counted
        assertEquals(listOf("display_timeout", "language", "always_on", "not_here", "wrist_raise"), plan.left)
    }

    @Test fun whatTheWatchDidNotTakeIsFoundAfterwards() {
        val plan = WatchBackup.plan(watch, now())
        val after = now(OptionValue("display_brightness_auto", boolValue = false), OptionValue("language", stringValue = "pl-PL", stringChoices = listOf("en-US", "pl-PL")))
        assertEquals(listOf("display_timeout"), WatchBackup.missing(plan.wanted, after))
    }

    @Test fun theLevelIsRestoredOnlyIntoItsOwnMode() {
        fun file(vararg options: WatchBackupOption) = watch.copy(options = options.toList())
        val level = WatchBackupOption("display_brightness", number = 3)
        // Automatic in the backup, manual on the watch: the mode, then the level
        val toAutomatic = WatchBackup.plan(file(level, WatchBackupOption("display_brightness_auto", bool = true)), now(OptionValue("display_brightness_auto", boolValue = false)))
        assertEquals(listOf("display_brightness_auto", "display_brightness"), toAutomatic.changes.map { it.key })
        // The same mode: only the level, which differs
        assertEquals(listOf("display_brightness"), WatchBackup.plan(file(level, WatchBackupOption("display_brightness_auto", bool = true)), now()).changes.map { it.key })
        // No mode in the backup: the level could mean either thing
        val alone = WatchBackup.plan(file(level), now())
        assertTrue(alone.changes.isEmpty())
        assertEquals(listOf("display_brightness"), alone.left)
        // A mode this watch doesn't take: the level isn't restored either
        val noMode = WatchBackup.plan(file(WatchBackupOption("display_brightness_auto", bool = false), level), now().filter { it.key != "display_brightness_auto" })
        assertTrue(noMode.changes.isEmpty())
        assertEquals(listOf("display_brightness_auto", "display_brightness"), noMode.left)
        // The mode alone
        assertEquals(listOf("display_brightness_auto"), WatchBackup.plan(file(WatchBackupOption("display_brightness_auto", bool = false)), now()).changes.map { it.key })
    }

    @Test fun textsAreTakenAsTheWatchWouldKeepThem() {
        val current = listOf(
            OptionValue("time_format", stringValue = "24", stringChoices = listOf("", "24", "12")),
            OptionValue("watch_name", stringValue = "Summit"),
            OptionValue("free_text", stringValue = "a"),
        )
        fun plan(vararg options: WatchBackupOption) = WatchBackup.plan(watch.copy(options = options.toList()), current)
        // The empty text is a value: the time format of the language
        assertEquals(listOf("time_format"), plan(WatchBackupOption("time_format", string = "")).changes.map { it.key })
        // A name as the watch's own page takes it
        assertEquals("Zegarek Henryka", plan(WatchBackupOption("watch_name", string = "Zegarek Henryka")).changes.single().stringValue)
        assertEquals(listOf("watch_name"), plan(WatchBackupOption("watch_name", string = " padded ")).left)
        assertEquals(listOf("watch_name"), plan(WatchBackupOption("watch_name", string = "")).left)
        assertEquals(listOf("watch_name"), plan(WatchBackupOption("watch_name", string = "x".repeat(WatchBackup.MAX_NAME + 1))).left)
        assertEquals(listOf("watch_name"), plan(WatchBackupOption("watch_name", string = "two\nlines")).left)
        // Without choices any text the link carries; a longer one isn't cut into another
        assertEquals(1, plan(WatchBackupOption("free_text", string = "x".repeat(200))).changes.size)
        assertEquals(listOf("free_text"), plan(WatchBackupOption("free_text", string = "x".repeat(201))).left)
    }

    @Test fun aValueTheWatchHasNowIsNotRefusedForBeingOffItsList() {
        // Set elsewhere (adb) to what the watch's list doesn't offer: a backup of it restores to the same watch whole
        val current = listOf(OptionValue("display_timeout", numberValue = 120_000, numberChoices = listOf(10_000, 15_000, 30_000, 60_000)))
        val plan = WatchBackup.plan(watch.copy(options = listOf(WatchBackupOption("display_timeout", number = 120_000))), current)
        assertTrue(plan.changes.isEmpty())
        assertTrue(plan.left.isEmpty())
        assertEquals(1, plan.wanted.size)
    }

    @Test fun whatIsNotASettingIsNeitherKeptNorRestored() {
        val current = listOf(
            OptionValue("battery_saver", boolValue = false),
            OptionValue("battery_saver_auto", numberValue = 0, numberChoices = listOf(0, 5, 10)),
            // A watch that forgot to say this is only told
            OptionValue("about_serial", stringValue = "S"),
            OptionValue("no_value"),
            OptionValue("wrist_raise", boolValue = true),
        )
        assertEquals(listOf("battery_saver_auto", "wrist_raise"), WatchBackup.snapshot(current).map { it.key })
        val plan = WatchBackup.plan(watch.copy(options = listOf(WatchBackupOption("battery_saver", bool = true), WatchBackupOption("about_serial", string = "X"))), current)
        assertTrue(plan.changes.isEmpty())
        assertTrue(plan.wanted.isEmpty())
        assertTrue(plan.left.isEmpty())
    }

    @Test fun everyKeyOfTheLinkCanBeKept() {
        // What a backup writes it must read back: the keys' form is checked on both sides
        val keys = listOf(
            OptionKeys.BUTTON_TOP, OptionKeys.BUTTON_BOTTOM, OptionKeys.WRIST_RAISE, OptionKeys.TAP_TO_WAKE, OptionKeys.MEDIA_AUTO_SHOW, OptionKeys.BRIGHTNESS_AUTO, OptionKeys.BRIGHTNESS, OptionKeys.TIMEOUT,
            OptionKeys.FONT_SIZE, OptionKeys.VIBRATION_NOTIFICATIONS, OptionKeys.VIBRATION_TOUCH, OptionKeys.BATTERY_SAVER_AUTO, OptionKeys.BATTERY_SAVER_OFF_CHARGED,
            OptionKeys.LOCATION, OptionKeys.LANGUAGE, OptionKeys.TIME_FORMAT, OptionKeys.WATCH_NAME, OptionKeys.FROM_PHONE_NOTIFICATIONS, OptionKeys.FROM_PHONE_MEDIA,
            OptionKeys.FROM_PHONE_TIME,
        )
        assertEquals(keys, WatchBackup.snapshot(keys.map { OptionValue(it, boolValue = true) }).map { it.key })
    }

    @Test fun aWatchFileThatIsNotOneIsNotOurs() {
        fun file(rest: String) = """{"format":"sh.hnet.secondos.watch","formatVersion":1,$rest}"""
        assertTrue(Backup.check(file(""""appVersion":"0.1.0","appVersionCode":1,"createdAt":"x","options":{}""")) is BackupCheck.NotOurs)
        assertTrue(Backup.check(file(""""appVersion":"0.1.0","appVersionCode":1,"createdAt":"x","options":[{"bool":true}]""")) is BackupCheck.NotOurs)
        assertTrue(Backup.check(file(""""createdAt":"x","options":[]""")) is BackupCheck.NotOurs)
        // No options at all: a file of ours, with nothing to restore
        val empty = (Backup.check(file(""""appVersion":"0.1.0","appVersionCode":1,"createdAt":"x"""")) as BackupCheck.Watch).backup
        val plan = WatchBackup.plan(empty, now())
        assertTrue(plan.wanted.isEmpty() && plan.left.isEmpty())
    }

    @Test fun noMoreOptionsThanAWatchCouldHave() {
        val many = watch.copy(options = (0 until 500).map { WatchBackupOption("option_$it", bool = true) })
        assertEquals(200, WatchBackup.plan(many, now()).left.size)
    }

    @Test fun aBackupSaysWhichWatchItIsOf() {
        val mine = "0123456789abcdef"
        val file = watch.copy(watchId = mine, watchName = "Summit", watchModel = "Montblanc Summit 3")
        assertEquals(BackupCheck.Watch(file), Backup.check(Backup.encode(file)))
        // Told apart only when both say which they are
        assertTrue(WatchBackup.ofAnother(file, "fedcba9876543210"))
        assertTrue(!WatchBackup.ofAnother(file, mine))
        assertTrue(!WatchBackup.ofAnother(file, null))
        assertTrue(!WatchBackup.ofAnother(watch, mine))
        // An identifier is what a watch writes: anything else is none
        assertNull(WatchBackup.id("SERIAL123"))
        assertNull(WatchBackup.id("../../etc"))
        assertNull(WatchBackup.id("abc"))
        assertTrue(!WatchBackup.ofAnother(file.copy(watchId = "Not An Id"), mine))
        assertEquals("secondos_watch_01234567_backup_20261219_142005.json", WatchBackup.fileName(mine, "20261219_142005"))
        assertEquals("secondos_watch_backup_20261219_142005.json", WatchBackup.fileName(null, "20261219_142005"))
        assertEquals("secondos_watch_backup_20261219_142005.json", WatchBackup.fileName("../x", "20261219_142005"))
    }

    @Test fun aButtonsAppIsKeptAndTheWatchSaysWhetherItTakesIt() {
        // The choices are a list the watch sends apart: the plan takes any app, and the watch refuses one it doesn't have
        val current = listOf(OptionValue("button_top", stringValue = "", choicesHash = "ab"), OptionValue("button_bottom", stringValue = "a.b/.C", choicesHash = "ab"))
        assertEquals(listOf(WatchBackupOption("button_top", string = ""), WatchBackupOption("button_bottom", string = "a.b/.C")), WatchBackup.snapshot(current))
        val plan = WatchBackup.plan(watch.copy(options = listOf(WatchBackupOption("button_top", string = "x.y/.Z"), WatchBackupOption("button_bottom", string = ""))), current)
        assertEquals(listOf("button_top", "button_bottom"), plan.changes.map { it.key })
        // The watch didn't have the app: its button stays as it was, and is named as not restored
        assertEquals(listOf("button_top"), WatchBackup.missing(plan.wanted, listOf(OptionValue("button_top", stringValue = ""), OptionValue("button_bottom", stringValue = ""))))
    }
}
