package sh.hnet.secondos.backup

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import sh.hnet.secondos.protocol.wire.FaceLimits
import sh.hnet.secondos.protocol.wire.FacePhase
import sh.hnet.secondos.protocol.wire.FacesState
import sh.hnet.secondos.protocol.wire.KeptStyle
import sh.hnet.secondos.protocol.wire.KeptValue
import sh.hnet.secondos.protocol.wire.OptionKeys
import sh.hnet.secondos.protocol.wire.OptionValue
import sh.hnet.secondos.protocol.wire.WatchFace
import sh.hnet.secondos.protocol.wire.SetOption
import sh.hnet.secondos.protocol.wire.OptionList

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
        val file = backup.copy(appsOff = listOf(" a.b ", "a.b", "", "not a name", "android", "x.y_z9", "1.bad", "a".repeat(300) + ".b"))
        assertEquals(setOf("a.b", "android", "x.y_z9"), Backup.appsOff(file))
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
            // Automatic brightness: the watch tells its level and takes none
            OptionValue("display_brightness", numberValue = 7, numberChoices = (1L..10L).toList(), writable = false),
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
        // Not the level of a watch whose brightness is automatic: there is none to bring back
        assertEquals(listOf("display_brightness_auto", "display_timeout", "language", "wrist_raise"), kept.map { it.key })
        assertEquals(WatchBackupOption("display_timeout", number = 15_000), kept[1])
        val manual = WatchBackup.snapshot(now(OptionValue("display_brightness_auto", boolValue = false), OptionValue("display_brightness", numberValue = 7, numberChoices = (1L..10L).toList())))
        assertEquals(listOf("display_brightness_auto", "display_brightness", "display_timeout", "language", "wrist_raise"), manual.map { it.key })
    }

    @Test fun aRestoreSendsOnlyWhatDiffersTheModeBeforeTheLevel() {
        val plan = WatchBackup.plan(watch, now())
        // The level is the same number, but the watch's is automatic brightness's: sent after the mode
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

    @Test fun theLevelIsRestoredOnlyWithManualBrightness() {
        fun file(vararg options: WatchBackupOption) = watch.copy(options = options.toList())
        val level = WatchBackupOption("display_brightness", number = 3)
        val manualNow = arrayOf(OptionValue("display_brightness_auto", boolValue = false), OptionValue("display_brightness", numberValue = 7, numberChoices = (1L..10L).toList()))
        // Automatic in the backup, manual on the watch: the mode alone – a level beside it (an older backup's correction) isn't even counted
        val toAutomatic = WatchBackup.plan(file(level, WatchBackupOption("display_brightness_auto", bool = true)), now(*manualNow))
        assertEquals(listOf("display_brightness_auto"), toAutomatic.changes.map { it.key })
        assertEquals(1, toAutomatic.wanted.size)
        assertTrue(toAutomatic.left.isEmpty())
        // Automatic in both: nothing
        val automatic = WatchBackup.plan(file(level, WatchBackupOption("display_brightness_auto", bool = true)), now())
        assertTrue(automatic.changes.isEmpty())
        assertTrue(automatic.left.isEmpty())
        // Manual in the backup, automatic on the watch, which takes no level now: the mode, then the level
        val toManual = WatchBackup.plan(file(level, WatchBackupOption("display_brightness_auto", bool = false)), now())
        assertEquals(listOf("display_brightness_auto", "display_brightness"), toManual.changes.map { it.key })
        assertTrue(toManual.left.isEmpty())
        // Manual in both: only the level, which differs
        assertEquals(listOf("display_brightness"), WatchBackup.plan(file(level, WatchBackupOption("display_brightness_auto", bool = false)), now(*manualNow)).changes.map { it.key })
        // No mode in the backup: the level isn't restored
        val alone = WatchBackup.plan(file(level), now(*manualNow))
        assertTrue(alone.changes.isEmpty())
        assertEquals(listOf("display_brightness"), alone.left)
        // A mode this watch doesn't take: the level isn't restored either
        val noMode = WatchBackup.plan(file(WatchBackupOption("display_brightness_auto", bool = false), level), now(*manualNow).filter { it.key != "display_brightness_auto" })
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
            OptionKeys.TILES, OptionKeys.BUTTON_TOP, OptionKeys.BUTTON_BOTTOM, OptionKeys.WRIST_RAISE, OptionKeys.TAP_TO_WAKE, OptionKeys.MEDIA_AUTO_SHOW, OptionKeys.BRIGHTNESS_AUTO, OptionKeys.BRIGHTNESS, OptionKeys.TIMEOUT,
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

    @Test fun theTilesAreRestoredWithoutThoseTheWatchLacks() {
        val current = listOf(OptionValue("tiles", listValue = OptionList(listOf("player", "a.b/.Day")), choicesHash = "ab"), OptionValue("wrist_raise", boolValue = true))
        val kept = WatchBackup.snapshot(current)
        assertEquals(WatchBackupOption("tiles", list = listOf("player", "a.b/.Day")), kept.first())
        // In the file and back, none visible told from nothing said
        val none = watch.copy(options = listOf(WatchBackupOption("tiles", list = emptyList())))
        assertEquals(BackupCheck.Watch(none), Backup.check(Backup.encode(none)))
        assertEquals(kept, (Backup.check(Backup.encode(watch.copy(options = kept))) as BackupCheck.Watch).backup.options)

        val has = mapOf("tiles" to setOf("player", "a.b/.Day", "a.b/.Workout"))
        val file = watch.copy(options = listOf(WatchBackupOption("tiles", list = listOf("a.b/.Workout", "gone/.Tile", "player", "a.b/.Workout"))))
        assertEquals(listOf("tiles"), WatchBackup.lists(file, current).map { it.key })
        val plan = WatchBackup.plan(file, current, has)
        assertEquals(listOf(SetOption("tiles", listValue = OptionList(listOf("a.b/.Workout", "player")))), plan.changes)
        assertEquals(emptyList<String>(), plan.left)
        assertEquals(listOf("tiles"), WatchBackup.missing(plan.wanted, current))
        assertEquals(emptyList<String>(), WatchBackup.missing(plan.wanted, listOf(OptionValue("tiles", listValue = OptionList(listOf("a.b/.Workout", "player"))))))
        // All of them hidden is a value as any other, and as the watch has it nothing is sent
        assertEquals(listOf(SetOption("tiles", listValue = OptionList())), WatchBackup.plan(none, current, has).changes)
        assertEquals(emptyList<SetOption>(), WatchBackup.plan(watch.copy(options = kept), current, has).changes)
        // The watch didn't say which it has, has no tiles, or the file has something else there: left
        assertEquals(listOf("tiles"), WatchBackup.plan(file, current).left)
        assertEquals(listOf("tiles"), WatchBackup.plan(file, current.drop(1), has).left)
        assertEquals(listOf("tiles"), WatchBackup.plan(watch.copy(options = listOf(WatchBackupOption("tiles", string = "player"))), current, has).left)
        assertEquals(emptyList<OptionValue>(), WatchBackup.lists(watch, current))
    }

    private val watchFaces = FacesState(listOf(WatchFace("a", "A"), WatchFace("b", "B", visible = false), WatchFace("own", "SecondOS", system = true)), current = "a")

    @Test fun theFacesAreKeptWithoutTheirPictures() {
        val kept = WatchBackup.faces(watchFaces.copy(faces = watchFaces.faces.map { it.copy(pictureHash = "ab".repeat(32)) }))
        assertEquals(WatchBackupFaces("a", listOf(WatchBackupFace("a", "A", true), WatchBackupFace("b", "B", false), WatchBackupFace("own", "SecondOS", true))), kept)
        assertEquals(null, WatchBackup.faces(FacesState()))
        // In the file and back
        val file = watch.copy(faces = kept)
        assertEquals(kept, (Backup.check(Backup.encode(file)) as BackupCheck.Watch).backup.faces)
    }

    @Test fun restoringFacesSetsTheCurrentOneFirstThenShowsAndHides() {
        // The backup: b on the watch, a hidden. The watch: a on it, b hidden
        val backup = WatchBackupFaces("b", listOf(WatchBackupFace("a", "A", false), WatchBackupFace("b", "B", true), WatchBackupFace("own", "SecondOS", true)))
        val plan = WatchBackup.facesPlan(backup, watchFaces)
        assertEquals("b", plan.current)
        assertEquals(listOf("a" to false, "b" to true), plan.visible.map { it.id to it.visible })
        assertEquals(4, plan.wanted)
        assertEquals(emptyList<String>(), plan.left)
        // The watch as the backup wants it: nothing to send, all of it counted as had
        val same = WatchBackup.facesPlan(WatchBackup.faces(watchFaces), watchFaces)
        assertEquals(null, same.current)
        assertEquals(emptyList<WatchBackupFace>(), same.visible)
        assertEquals(4, same.wanted)
        assertEquals(emptyList<String>(), WatchBackup.facesMissing(same, watchFaces))
    }

    @Test fun aFaceTheWatchLacksIsPassedOverButTheCurrentOneIsLeft() {
        val backup = WatchBackupFaces("gone", listOf(WatchBackupFace("gone", "Gone", true), WatchBackupFace("b", "B", true)))
        val plan = WatchBackup.facesPlan(backup, watchFaces)
        assertEquals(null, plan.current)
        assertEquals(listOf("b"), plan.visible.map { it.id })
        assertEquals(listOf(WatchBackup.FACE_CURRENT), plan.left)
        assertEquals(1, plan.wanted)
    }

    @Test fun theFaceThatWillBeOnTheWatchIsNeverAskedToHide() {
        // The backup wants a hidden, and names a current face the watch lacks: a stays on the watch, and shown
        val plan = WatchBackup.facesPlan(WatchBackupFaces("gone", listOf(WatchBackupFace("a", "A", false))), watchFaces)
        assertEquals(emptyList<WatchBackupFace>(), plan.visible)
        assertEquals(0, plan.wanted)
        // A file that hides its own current face
        val odd = WatchBackup.facesPlan(WatchBackupFaces("b", listOf(WatchBackupFace("b", "B", false))), watchFaces)
        assertEquals("b", odd.current)
        assertEquals(emptyList<WatchBackupFace>(), odd.visible)
    }

    @Test fun whatTheWatchDidNotTakeOfTheFacesIsNamed() {
        val backup = WatchBackupFaces("b", listOf(WatchBackupFace("a", "A", false), WatchBackupFace("b", "B", true)))
        val plan = WatchBackup.facesPlan(backup, watchFaces)
        // The watch stayed as it was
        assertEquals(listOf("face_current", "faces_visible (A)", "faces_visible (B)"), WatchBackup.facesMissing(plan, watchFaces))
        val after = FacesState(listOf(WatchFace("a", "A", visible = false), WatchFace("b", "B"), WatchFace("own", "SecondOS")), current = "b")
        assertEquals(emptyList<String>(), WatchBackup.facesMissing(plan, after))
    }

    @Test fun aWatchThatSaysNothingOfItsFacesRestoresNone() {
        val backup = WatchBackupFaces("b", listOf(WatchBackupFace("a", "A", false)))
        val plan = WatchBackup.facesPlan(backup, null)
        assertEquals(0, plan.wanted)
        assertEquals(listOf("face_current", "faces_visible"), plan.left)
        // And a backup without faces asks nothing of any watch
        val none = WatchBackup.facesPlan(null, watchFaces)
        assertEquals(0, none.wanted)
        assertEquals(emptyList<String>(), none.left)
    }

    @Test fun aFileIsHeldToWhatFacesMayBe() {
        val backup = WatchBackupFaces("a", listOf(WatchBackupFace("a", "A", true), WatchBackupFace("a", "Again", false), WatchBackupFace("", "Nameless"), WatchBackupFace("x".repeat(FaceLimits.TEXT + 1), "Long")))
        val plan = WatchBackup.facesPlan(backup, watchFaces)
        assertEquals(listOf("a"), plan.wantedVisible.map { it.id })
        assertEquals(true, plan.wantedVisible.single().visible)
    }

    @Test fun theCurrentFaceIsRestoredOnceItRuns() {
        val backup = WatchBackupFaces("b", listOf(WatchBackupFace("b", "B", true)))
        val plan = WatchBackup.facesPlan(backup, watchFaces)
        fun watch(phase: FacePhase, answered: Int) = FacesState(listOf(WatchFace("a", "A"), WatchFace("b", "B")), current = "b", phase = phase.code, answered = answered)
        // Starting: answered, not there yet – waited for; running: there; not started: named
        assertEquals(false, WatchBackup.facesSettled(plan, watch(FacePhase.STARTING, 2), asked = 2))
        assertEquals(listOf("face_current"), WatchBackup.facesMissing(plan, watch(FacePhase.STARTING, 2)))
        assertEquals(true, WatchBackup.facesSettled(plan, watch(FacePhase.RUNNING, 2), asked = 2))
        assertEquals(emptyList<String>(), WatchBackup.facesMissing(plan, watch(FacePhase.RUNNING, 2)))
        assertEquals(true, WatchBackup.facesSettled(plan, watch(FacePhase.FAILED, 2), asked = 2))
        assertEquals(listOf("face_current"), WatchBackup.facesMissing(plan, watch(FacePhase.FAILED, 2)))
        // A state that doesn't count the last choice yet, or none at all, settles nothing
        assertEquals(false, WatchBackup.facesSettled(plan, watch(FacePhase.RUNNING, 1), asked = 2))
        assertEquals(false, WatchBackup.facesSettled(plan, null, asked = 2))
        // The backup's current face is on the watch but didn't start: chosen again
        assertEquals("b", WatchBackup.facesPlan(backup, watch(FacePhase.FAILED, 0)).current)
        assertEquals(null, WatchBackup.facesPlan(backup, watch(FacePhase.RUNNING, 0)).current)
    }

    @Test fun theFacesGoneFromTheWatchMeanwhileAreNamedByTheFilesName() {
        val plan = WatchBackup.facesPlan(WatchBackupFaces("b", listOf(WatchBackupFace("b", "B\nfrom the file", true))), watchFaces)
        assertEquals(listOf("face_current", "faces_visible (Bfrom the file)"), WatchBackup.facesMissing(plan, null))
        // On the watch, the watch's own name for it
        assertEquals(listOf("face_current", "faces_visible (B)"), WatchBackup.facesMissing(plan, watchFaces))
    }

    @Test fun theRestoreIsCountedOptionsAndFacesTogether() {
        val options = listOf(OptionValue("wrist_raise", boolValue = true), OptionValue("tap_to_wake", boolValue = true))
        val file = watch.copy(
            options = listOf(WatchBackupOption("wrist_raise", bool = false), WatchBackupOption("tap_to_wake", bool = true), WatchBackupOption("unknown_here", bool = true)),
            faces = WatchBackupFaces("gone", listOf(WatchBackupFace("a", "A", true), WatchBackupFace("b", "B", true))),
        )
        val plan = WatchBackup.plan(file, options)
        val faces = WatchBackup.facesPlan(file.faces, watchFaces)
        // A backup that says nothing of styles has none to count
        val styles = WatchBackup.stylesPlan(file.faces, watchFaces, emptyList())
        // Nothing taken yet: wrist_raise and b's place in the picker are not as asked; the unknown option and the missing current face are left
        val before = WatchBackup.count(plan, faces, styles, options, watchFaces, emptyList())
        assertEquals(WatchRestoreCount(restored = 2, total = 6, left = listOf("unknown_here", "wrist_raise", "face_current", "faces_visible (B)")), before)
        val after = WatchBackup.count(plan, faces, styles, listOf(OptionValue("wrist_raise", boolValue = false), OptionValue("tap_to_wake", boolValue = true)), watchFaces.copy(faces = watchFaces.faces.map { it.copy(visible = true) }), emptyList())
        assertEquals(WatchRestoreCount(restored = 4, total = 6, left = listOf("unknown_here", "face_current")), after)
        assertEquals(before.total - before.restored, before.left.size)
    }

    private fun kept(id: String, vararg values: Pair<String, String>) = KeptStyle(id, values.map { KeptValue(it.first, it.second) })

    private fun styled(id: String, name: String, vararg values: Pair<String, String>) = WatchBackupFace(id, name, true, values.map { WatchBackupValue(it.first, it.second) }.takeIf { it.isNotEmpty() })

    @Test fun theFacesStylesAreKeptAsTheWatchHoldsThem() {
        // The watch keeps a style for a; none for b; one without a value is none
        val backup = WatchBackup.faces(watchFaces, listOf(kept("a", "color" to "31", "seconds" to "01"), kept("own")))!!
        assertTrue(backup.styles)
        assertEquals(listOf(WatchBackupValue("color", "31"), WatchBackupValue("seconds", "01")), backup.faces.first { it.id == "a" }.style)
        assertNull(backup.faces.first { it.id == "b" }.style)
        assertNull(backup.faces.first { it.id == "own" }.style)
        // A watch that didn't say what it keeps: the backup says nothing of styles
        assertEquals(false, WatchBackup.faces(watchFaces)!!.styles)
        assertEquals(false, WatchBackup.faces(watchFaces, null)!!.styles)
        assertTrue(WatchBackup.faces(watchFaces, emptyList())!!.styles)
    }

    @Test fun restoringStylesSendsOnlyWhatTheWatchKeepsOtherwise() {
        val backup = WatchBackupFaces("a", listOf(styled("a", "A", "color" to "31"), styled("b", "B"), styled("own", "SecondOS")), styles = true)
        // a is kept in another color, b has a style the backup doesn't: both change; the watch's own face has none then or now
        val plan = WatchBackup.stylesPlan(backup, watchFaces, listOf(kept("a", "color" to "32"), kept("b", "hands" to "01")))
        assertEquals(listOf(kept("a", "color" to "31"), kept("b")), plan.set)
        assertEquals(listOf(kept("a", "color" to "31"), kept("b")), plan.wanted)
        assertEquals(emptyList<String>(), plan.left)
        // As asked already, in whatever order the watch lists the values: nothing to send, and still answered for
        val two = WatchBackupFaces("a", listOf(styled("a", "A", "color" to "31", "seconds" to "01")), styles = true)
        val same = WatchBackup.stylesPlan(two, watchFaces, listOf(kept("a", "seconds" to "01", "color" to "31")))
        assertEquals(emptyList<KeptStyle>(), same.set)
        assertEquals(1, same.wanted.size)
        // A setting more on the watch than in the backup is another style
        assertEquals(1, WatchBackup.stylesPlan(two, watchFaces, listOf(kept("a", "seconds" to "01", "color" to "31", "hands" to "02"))).set.size)
    }

    @Test fun aBackupThatSaysNothingOfStylesLeavesThemAsTheyAre() {
        // An older file, or one of a watch that didn't tell: whatever its faces hold, and whatever the watch keeps
        val backup = WatchBackupFaces("a", listOf(styled("a", "A", "color" to "31"), styled("b", "B")))
        val plan = WatchBackup.stylesPlan(backup, watchFaces, listOf(kept("b", "hands" to "01")))
        assertEquals(WatchStylesPlan(emptyList(), emptyList(), emptyList()), plan)
        assertEquals(WatchStylesPlan(emptyList(), emptyList(), emptyList()), WatchBackup.stylesPlan(null, watchFaces, emptyList()))
    }

    @Test fun aFaceTheWatchLacksHasNoStyleToRestore() {
        val backup = WatchBackupFaces("a", listOf(styled("gone", "Gone", "color" to "31"), styled("a", "A", "color" to "31")), styles = true)
        val plan = WatchBackup.stylesPlan(backup, watchFaces, emptyList())
        assertEquals(listOf(kept("a", "color" to "31")), plan.set)
        assertEquals(emptyList<String>(), plan.left)
    }

    @Test fun aWatchThatDoesNotTellItsStylesRestoresNone() {
        val backup = WatchBackupFaces("a", listOf(styled("a", "A", "color" to "31"), styled("b", "B")), styles = true)
        // A SecondOS from before, or no answer in time: the styles of the backup are left, once
        assertEquals(WatchStylesPlan(emptyList(), emptyList(), listOf("face_styles")), WatchBackup.stylesPlan(backup, watchFaces, null))
        assertEquals(WatchStylesPlan(emptyList(), emptyList(), listOf("face_styles")), WatchBackup.stylesPlan(backup, null, emptyList()))
        // A backup whose faces had none: nothing is lost, nothing is claimed
        val none = WatchBackupFaces("a", listOf(styled("a", "A"), styled("b", "B")), styles = true)
        assertEquals(emptyList<String>(), WatchBackup.stylesPlan(none, watchFaces, null).left)
    }

    @Test fun aStyleTheLinkDoesNotCarryWholeIsNotSentInPart() {
        // A file is whatever someone put in it: a value that isn't bytes written out, a setting twice
        val backup = WatchBackupFaces(
            "a",
            listOf(
                WatchBackupFace("a", "A", true, listOf(WatchBackupValue("color", "31"), WatchBackupValue("hands", "XY"))),
                WatchBackupFace("b", "", true, listOf(WatchBackupValue("color", "31"), WatchBackupValue("color", "32"))),
            ),
            styles = true,
        )
        val plan = WatchBackup.stylesPlan(backup, watchFaces, emptyList())
        assertEquals(emptyList<KeptStyle>(), plan.set)
        assertEquals(emptyList<KeptStyle>(), plan.wanted)
        // Named as the watch names the face, not as the file does
        assertEquals(listOf("face_style (A)", "face_style (B)"), plan.left)
    }

    @Test fun whatTheWatchDidNotKeepOfTheStylesIsNamed() {
        val backup = WatchBackupFaces("a", listOf(styled("a", "A", "color" to "31"), styled("b", "B", "hands" to "01"), styled("own", "SecondOS", "x" to "01")), styles = true)
        val plan = WatchBackup.stylesPlan(backup, watchFaces, listOf(kept("b", "hands" to "01")))
        assertEquals(listOf("a", "own"), plan.set.map { it.id })
        // The watch took a's and not its own face's, which has no style to keep
        assertEquals(listOf("face_style (SecondOS)"), WatchBackup.stylesMissing(plan, listOf(kept("a", "color" to "31"), kept("b", "hands" to "01")), watchFaces))
        // It didn't say what it keeps afterwards: what was sent isn't known to be kept, what was as asked before is
        assertEquals(listOf("face_style (A)", "face_style (SecondOS)"), WatchBackup.stylesMissing(plan, null, watchFaces))
        // The faces are gone from what the watch says: named by their ids
        assertEquals(listOf("face_style (a)", "face_style (own)"), WatchBackup.stylesMissing(plan, null, null))
        assertEquals(emptyList<String>(), WatchBackup.stylesMissing(plan, listOf(kept("a", "color" to "31"), kept("b", "hands" to "01"), kept("own", "x" to "01")), watchFaces))
    }

    @Test fun theStylesAreCountedWithTheRest() {
        val file = watch.copy(
            options = listOf(WatchBackupOption("wrist_raise", bool = true)),
            faces = WatchBackupFaces("a", listOf(styled("a", "A", "color" to "31"), styled("b", "B", "hands" to "zz"), styled("own", "SecondOS")), styles = true),
        )
        val options = listOf(OptionValue("wrist_raise", boolValue = true))
        val plan = WatchBackup.plan(file, options)
        val faces = WatchBackup.facesPlan(file.faces, watchFaces)
        val before = listOf(kept("a", "color" to "32"))
        val styles = WatchBackup.stylesPlan(file.faces, watchFaces, before)
        // The option, the current face, three places in the picker (b's isn't as asked); a's style to change, b's not one the link carries
        val start = WatchBackup.count(plan, faces, styles, options, watchFaces, before)
        assertEquals(WatchRestoreCount(restored = 4, total = 7, left = listOf("faces_visible (B)", "face_style (B)", "face_style (A)")), start)
        val end = WatchBackup.count(plan, faces, styles, options, watchFaces.copy(faces = watchFaces.faces.map { it.copy(visible = true) }), listOf(kept("a", "color" to "31")))
        assertEquals(WatchRestoreCount(restored = 6, total = 7, left = listOf("face_style (B)")), end)
    }

    @Test fun theStylesAreWrittenUnderTheseNames() {
        val text = Backup.encode(watch.copy(faces = WatchBackup.faces(watchFaces, listOf(kept("a", "color" to "31")))))
        val faces = Backup.json.parseToJsonElement(text).jsonObject.getValue("faces").jsonObject
        assertEquals("true", faces.getValue("styles").toString())
        assertEquals("""{"id":"a","name":"A","visible":true,"style":[{"setting":"color","value":"31"}]}""", faces.getValue("faces").jsonArray.first().toString())
        assertEquals("""{"id":"b","name":"B","visible":false}""", faces.getValue("faces").jsonArray[1].toString())
        // Read back as written
        val read = (Backup.check(text) as BackupCheck.Watch).backup
        assertEquals(WatchBackup.faces(watchFaces, listOf(kept("a", "color" to "31"))), read.faces)
        // A file from before the styles reads as saying nothing of them
        val root = Backup.json.parseToJsonElement(text).jsonObject
        val before = JsonObject(root + ("faces" to JsonObject(root.getValue("faces").jsonObject - "styles")))
        val older = (Backup.check(before.toString()) as BackupCheck.Watch).backup
        assertEquals(false, older.faces!!.styles)
    }

    @Test fun theFacesAreWrittenUnderTheseNames() {
        val text = Backup.encode(watch.copy(faces = WatchBackupFaces("a", listOf(WatchBackupFace("a", "A", false)))))
        val faces = Backup.json.parseToJsonElement(text).jsonObject.getValue("faces").jsonObject
        assertEquals("\"a\"", faces.getValue("current").toString())
        assertEquals("""{"id":"a","name":"A","visible":false}""", faces.getValue("faces").jsonArray.single().toString())
        // A watch without faces has no such key at all
        assertEquals(false, Backup.json.parseToJsonElement(Backup.encode(watch)).jsonObject.containsKey("faces"))
    }

    @Test fun noMoreFacesThanAWatchCouldHave() {
        val many = FacesState((0 until FaceLimits.FACES + 10).map { WatchFace("f$it", "F$it", visible = false) }, current = "f0")
        val backup = WatchBackupFaces("f0", many.faces.map { WatchBackupFace(it.id, "n".repeat(500), true) })
        val plan = WatchBackup.facesPlan(backup, many)
        assertEquals(FaceLimits.FACES, plan.wantedVisible.size)
        assertEquals(FaceLimits.TEXT, plan.wantedVisible.first().name.length)
        // An id that is none, as the current face: nothing to restore, nothing claimed
        assertEquals(emptyList<String>(), WatchBackup.facesPlan(WatchBackupFaces("", emptyList()), many).left)
    }
}
