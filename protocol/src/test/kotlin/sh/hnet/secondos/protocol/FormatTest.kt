package sh.hnet.secondos.protocol

import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoNumber
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import sh.hnet.secondos.protocol.crypto.CodePake
import sh.hnet.secondos.protocol.crypto.CryptoFailure
import sh.hnet.secondos.protocol.pairing.AdvertData
import sh.hnet.secondos.protocol.pairing.NumericCode
import sh.hnet.secondos.protocol.pairing.QrPayload
import sh.hnet.secondos.protocol.pairing.StartInfo
import sh.hnet.secondos.protocol.wire.ActionOutcome
import sh.hnet.secondos.protocol.wire.ActionResult
import sh.hnet.secondos.protocol.wire.BlobAssembler
import sh.hnet.secondos.protocol.wire.BlobChunk
import sh.hnet.secondos.protocol.wire.BlobLimits
import sh.hnet.secondos.protocol.wire.BlobRequest
import sh.hnet.secondos.protocol.wire.Codec
import sh.hnet.secondos.protocol.wire.DeviceInfo
import sh.hnet.secondos.protocol.wire.DismissNotification
import sh.hnet.secondos.protocol.wire.DndState
import sh.hnet.secondos.protocol.wire.FacePhase
import sh.hnet.secondos.protocol.wire.FacePreview
import sh.hnet.secondos.protocol.wire.FacePreviewRequest
import sh.hnet.secondos.protocol.wire.FaceSchema
import sh.hnet.secondos.protocol.wire.FaceStyle
import sh.hnet.secondos.protocol.wire.FaceStyleRequest
import sh.hnet.secondos.protocol.wire.FacesState
import sh.hnet.secondos.protocol.wire.Hello
import sh.hnet.secondos.protocol.wire.IconData
import sh.hnet.secondos.protocol.wire.IconRequest
import sh.hnet.secondos.protocol.wire.KeptStyle
import sh.hnet.secondos.protocol.wire.KeptStyleSet
import sh.hnet.secondos.protocol.wire.HealthHeart
import sh.hnet.secondos.protocol.wire.HealthKinds
import sh.hnet.secondos.protocol.wire.HealthPart
import sh.hnet.secondos.protocol.wire.HealthResting
import sh.hnet.secondos.protocol.wire.HealthSegment
import sh.hnet.secondos.protocol.wire.HealthSegments
import sh.hnet.secondos.protocol.wire.HealthTaken
import sh.hnet.secondos.protocol.wire.HealthWanted
import sh.hnet.secondos.protocol.wire.HealthWorkout
import sh.hnet.secondos.protocol.wire.HealthWorkoutTaken
import sh.hnet.secondos.protocol.wire.KeptStyles
import sh.hnet.secondos.protocol.wire.KeptStylesRequest
import sh.hnet.secondos.protocol.wire.KeptValue
import sh.hnet.secondos.protocol.wire.MediaAction
import sh.hnet.secondos.protocol.wire.MediaCommand
import sh.hnet.secondos.protocol.wire.MediaPlayback
import sh.hnet.secondos.protocol.wire.MediaState
import sh.hnet.secondos.protocol.wire.MediaWanted
import sh.hnet.secondos.protocol.wire.NotificationPosted
import sh.hnet.secondos.protocol.wire.NotificationRemoved
import sh.hnet.secondos.protocol.wire.NotificationSet
import sh.hnet.secondos.protocol.wire.NotificationsWanted
import sh.hnet.secondos.protocol.wire.OptionChoice
import sh.hnet.secondos.protocol.wire.OptionChoices
import sh.hnet.secondos.protocol.wire.OptionList
import sh.hnet.secondos.protocol.wire.OptionValue
import sh.hnet.secondos.protocol.wire.OptionsState
import sh.hnet.secondos.protocol.wire.PhoneAction
import sh.hnet.secondos.protocol.wire.PhoneMessage
import sh.hnet.secondos.protocol.wire.PhoneNotification
import sh.hnet.secondos.protocol.wire.QuickReplies
import sh.hnet.secondos.protocol.wire.RunAction
import sh.hnet.secondos.protocol.wire.Service
import sh.hnet.secondos.protocol.wire.ServiceVersion
import sh.hnet.secondos.protocol.wire.SetFace
import sh.hnet.secondos.protocol.wire.SetFaceStyle
import sh.hnet.secondos.protocol.wire.SetFaceVisible
import sh.hnet.secondos.protocol.wire.SetKeptStyle
import sh.hnet.secondos.protocol.wire.SetOption
import sh.hnet.secondos.protocol.wire.StyleKind
import sh.hnet.secondos.protocol.wire.StyleOption
import sh.hnet.secondos.protocol.wire.StyleSetting
import sh.hnet.secondos.protocol.wire.StyleValue
import sh.hnet.secondos.protocol.wire.TimeResponse
import sh.hnet.secondos.protocol.wire.Unsupported
import sh.hnet.secondos.protocol.wire.WatchFace
import sh.hnet.secondos.protocol.wire.WorkoutBeats
import sh.hnet.secondos.protocol.wire.WorkoutData
import sh.hnet.secondos.protocol.wire.WorkoutPlace
import sh.hnet.secondos.protocol.wire.WorkoutRoute
import sh.hnet.secondos.protocol.wire.WorkoutStretch
import java.security.SecureRandom

/** Formats that must never change: the QR code, the advertising, the start characteristic, the messages' bytes. */
class FormatTest {
    private val random = SecureRandom()

    @Test fun qrPayloadRoundTripsAndFitsVersion5() {
        val qr = QrPayload.create(ByteArray(32) { it.toByte() }, 1, 1, 2, random)
        val text = qr.encode()
        assertEquals(110, text.length)
        // QR alphanumeric mode: digits, capitals and " $%*+-./:" only.
        assertTrue(text.all { it in '0'..'9' || it in 'A'..'Z' || it in " $%*+-./:" })
        val back = QrPayload.decode(text)!!
        assertArrayEquals(qr.tag, back.tag)
        assertArrayEquals(qr.watchPublicKey, back.watchPublicKey)
        assertArrayEquals(qr.secret, back.secret)
        assertEquals(2, back.protocolMax)
        assertArrayEquals(qr.psk(), back.psk())
    }

    @Test fun qrPayloadGolden() {
        val qr = QrPayload(1, 1, 1, ByteArray(8) { 0x11 }, ByteArray(32) { 0x22 }, ByteArray(16) { 0x33 })
        assertEquals(
            "SECONDOS:KNHVGMIBAEARCEIRCEIRCEIREIRCEIRCEIRCEIRCEIRCEIRCEIRCEIRCEIRCEIRCEIRCEIRCEIRDGMZTGMZTGMZTGMZTGMZTGMZTG",
            qr.encode(),
        )
    }

    @Test fun anythingElseIsNotAPairingCode() {
        assertNull(QrPayload.decode("https://example.com"))
        assertNull(QrPayload.decode("SECONDOS:"))
        assertNull(QrPayload.decode("SECONDOS:KNHVGMIB"))
        assertNull(QrPayload.decode("SECONDOS:" + "A".repeat(101)))
        assertNull(QrPayload.decode("SECONDOS:knhvgmib"))
    }

    @Test fun numericCodeGroups() {
        assertEquals("482 913 075", NumericCode.group("482913075"))
        assertEquals("482 913 07", NumericCode.group("48291307"))
        assertEquals("482 913 0752", NumericCode.group("4829130752"))
        val code = NumericCode.generate(random)
        assertTrue(NumericCode.isValid(code))
        assertEquals(NumericCode.LENGTH, code.length)
    }

    @Test fun advertisingFitsLegacyAndFilters() {
        val tag = ByteArray(8) { (it + 1).toByte() }
        val pairing = AdvertData(true, tag).encode()
        assertEquals(9, pairing.size)
        // Flags (3) + service data AD with a 128-bit UUID (2 + 16) + 9 = 30 of the 31 legacy bytes.
        assertTrue(3 + 2 + 16 + pairing.size <= 31)
        assertArrayEquals(tag, AdvertData.decode(pairing)!!.tag)
        assertArrayEquals(byteArrayOf(0), AdvertData(false, null).encode())
        val (data, mask) = AdvertData.filterForPairing()
        assertTrue(pairing.indices.all { (pairing[it].toInt() and mask[it].toInt()) == (data[it].toInt() and mask[it].toInt()) })
        assertNull(AdvertData.decode(byteArrayOf(1, 2)))
    }

    @Test fun startInfo() {
        val info = StartInfo(1, 0x0081)
        assertArrayEquals(byteArrayOf(1, 0x81.toByte(), 0), info.encode())
        assertEquals(0x81, StartInfo.decode(info.encode())!!.psm)
    }

    /** Golden bytes: the encoding of the fixed core and of a stage-1 message. A change here breaks old peers. */
    @Test fun messagesGolden() {
        val hello = Hello(1, 1, 1, listOf(ServiceVersion(2, 1)), DeviceInfo(name = "W"))
        assertEquals("0801100118012204080210012a030a0157", Codec.protoBuf.encodeToByteArray(Hello.serializer(), hello).toHex())
        val frame = Codec.frame(Unsupported(9, 3), id = 5)
        assertEquals("080010031805", Codec.protoBuf.encodeToByteArray(sh.hnet.secondos.protocol.wire.Frame.serializer(), sh.hnet.secondos.protocol.wire.Frame(0, 3, 5)).toHex())
        assertEquals(Unsupported(9, 3), Codec.decode(Codec.decodeFrames(Codec.encodeFrames(listOf(frame))).single()))
        val time = TimeResponse(utcMillis = 1_000, zoneId = "Europe/Warsaw", offsetMillis = -3_600_000)
        assertEquals(time, Codec.decode(Codec.frame(time)))
    }

    /** Golden bytes of the notification service (LOGIKA-3 §3). */
    @Test fun notificationsGolden() {
        fun hex(message: sh.hnet.secondos.protocol.wire.Message) = Codec.frame(message).body.toHex()
        assertEquals("0801", hex(NotificationsWanted(true)))
        assertEquals("0a01610a0162", hex(NotificationSet(listOf("a", "b"))))
        assertEquals("0a016b", hex(NotificationRemoved("k")))
        assertEquals("0a016b", hex(DismissNotification("k")))
        assertEquals("0a016b1004", hex(DismissNotification("k", postTime = 2)))
        assertEquals("0a090a016b1201701a01411001", hex(NotificationPosted(PhoneNotification("k", "p", "A"), silent = true)))
        assertEquals("0a016b1201701a0141a80106b00101", Codec.protoBuf.encodeToByteArray(PhoneNotification.serializer(), PhoneNotification("k", "p", "A", postTime = 3, alertOnce = true)).toHex())
        assertEquals("0a016b1201701a0141", Codec.protoBuf.encodeToByteArray(PhoneNotification.serializer(), PhoneNotification("k", "p", "A")).toHex())
        val full = PhoneNotification("k", "p", "A", time = 1_000, visibility = -1, importance = 4, dismissable = false, messages = listOf(PhoneMessage("S", "t", 2)))
        assertEquals("0a016b1201701a014140d00f500468018001009a01080a015312017418 04".replace(" ", ""), Codec.protoBuf.encodeToByteArray(PhoneNotification.serializer(), full).toHex())
        val posted = NotificationPosted(full)
        assertEquals(posted, Codec.decode(Codec.frame(posted)))
        assertEquals(Service.NOTIFICATIONS.id, Codec.frame(posted).service)
        val icon = Codec.decode(Codec.frame(IconData("ab", byteArrayOf(1, 2)))) as IconData
        assertArrayEquals(byteArrayOf(1, 2), icon.png)
        assertEquals("0a026162", hex(IconRequest("ab")))
    }

    @Test fun actionsGolden() {
        fun hex(message: sh.hnet.secondos.protocol.wire.Message) = Codec.frame(message).body.toHex()
        assertEquals("08011201 6b 1802 220152 2a0174".replace(" ", ""), hex(RunAction(1, "k", index = 2, title = "R", text = "t")))
        assertEquals("080112016b", hex(RunAction(1, "k")))
        assertEquals("0807", hex(ActionResult(7)))
        assertEquals("08071001", hex(ActionResult(7, ActionOutcome.OPEN_ON_PHONE.code)))
        assertEquals(ActionOutcome.FAILED, ActionResult(7, 99).actionOutcome)
        assertEquals("0a024f4b0a0141", hex(QuickReplies(listOf("OK", "A"))))
        val action = PhoneAction(1, "R", reply = true, choices = listOf("y"), freeForm = true)
        assertEquals("0801120152180122017928 01".replace(" ", ""), Codec.protoBuf.encodeToByteArray(PhoneAction.serializer(), action).toHex())
        val withAction = PhoneNotification("k", "p", "A", actions = listOf(PhoneAction(0, "M")))
        assertEquals("0a016b1201701a0141ba010508001201 4d".replace(" ", ""), Codec.protoBuf.encodeToByteArray(PhoneNotification.serializer(), withAction).toHex())
        assertEquals("08011004", hex(DndState(true, 2)))
        assertEquals("", hex(DndState()))
        val run = RunAction(2, "k", 1, "Reply", "hi")
        assertEquals(run, Codec.decode(Codec.frame(run)))
    }

    @Test fun mediaGolden() {
        fun hex(message: sh.hnet.secondos.protocol.wire.Message) = Codec.frame(message).body.toHex()
        assertEquals("0801", hex(MediaWanted(true)))
        assertEquals("", hex(MediaState()))
        assertEquals("0801 2a0154 40d00f 50e807 6801 8001 05".replace(" ", ""), hex(MediaState(state = 1, title = "T", duration = 2000, position = 1000, canPause = true, volume = 5)))
        assertEquals(MediaPlayback.PAUSED, MediaState(state = 2).playback)
        assertEquals(MediaPlayback.NONE, MediaState(state = 99).playback)
        assertEquals("08051001", hex(MediaCommand(MediaAction.VOLUME.code, -1)))
        assertEquals("0803", hex(MediaCommand(MediaAction.PREVIOUS.code)))
        assertEquals(Service.MEDIA.id, Codec.frame(MediaWanted(false)).service)
        assertEquals("0a026162", hex(BlobRequest("ab")))
        assertEquals("0a0261621003 1801 22020102".replace(" ", ""), hex(BlobChunk("ab", 3, 1, byteArrayOf(1, 2))))
        assertEquals(Service.BLOBS.id, Codec.frame(BlobRequest("ab")).service)
    }

    @Test fun optionNumbersGolden() {
        fun hex(message: sh.hnet.secondos.protocol.wire.Message) = Codec.frame(message).body.toHex()
        // A number option: fields 6 (zigzag), 7 (each choice its own field) and a text's choices in 8
        val state = OptionsState(1, listOf(OptionValue("t", numberValue = 15, numberChoices = listOf(10, 15)), OptionValue("l", stringValue = "pl", stringChoices = listOf("en", "pl"))))
        assertEquals(state, Codec.decode(Codec.frame(state)))
        assertEquals("0a0174" + "301e" + "3814" + "381e", hex(OptionsState(0, listOf(OptionValue("t", numberValue = 15, numberChoices = listOf(10, 15))))).substringAfter("1209"))
        assertEquals("0a0174" + "2001", hex(SetOption("t", numberValue = -1)))
    }

    @Test fun choicesTravelAsABlob() {
        val choices = OptionChoices(listOf(OptionChoice(""), OptionChoice("a.b/.C", "Zegar", "ab"), OptionChoice("d.e/.F", "Muzyka")))
        val bytes = choices.encode()
        assertEquals(choices, OptionChoices.decode(bytes))
        // The first choice is the empty one: a value field with nothing in it is still a choice
        assertEquals("0a02" + "0a00" + "0a13" + "0a06612e622f2e43" + "12055a65676172" + "1a026162", bytes.toHex().take(4 + 4 + 4 + 16 + 14 + 8))
        assertNull(OptionChoices.decode(byteArrayOf(0x0a, 0x7f)))
        val option = OptionValue("button_top", stringValue = "a.b/.C", choicesHash = "ab")
        // The option names its list in field 9
        assertEquals("0a0174" + "4a026162", Codec.frame(OptionsState(0, listOf(OptionValue("t", choicesHash = "ab")))).body.toHex().substringAfter("1207"))
        assertEquals(option, (Codec.decode(Codec.frame(OptionsState(1, listOf(option)))) as OptionsState).options.single())
    }

    @Test fun aListOfNothingIsAValue() {
        fun hex(message: sh.hnet.secondos.protocol.wire.Message) = Codec.frame(message).body.toHex()
        // The list in field 10, each of its texts a field 1 of its own; an empty one is still there
        assertEquals("0a0174" + "5206" + "0a0162" + "0a0161", hex(OptionsState(0, listOf(OptionValue("t", listValue = OptionList(listOf("b", "a")))))).substringAfter("120b"))
        assertEquals("0a0174" + "5200", hex(OptionsState(0, listOf(OptionValue("t", listValue = OptionList())))).substringAfter("1205"))
        assertEquals("0a0174" + "2a03" + "0a0161", hex(SetOption("t", listValue = OptionList(listOf("a")))))
        assertEquals("0a0174" + "2a00", hex(SetOption("t", listValue = OptionList())))
        val state = OptionsState(1, listOf(OptionValue("none", listValue = OptionList()), OptionValue("absent"), OptionValue("two", listValue = OptionList(listOf("b", "a")))))
        assertEquals(state, Codec.decode(Codec.frame(state)))
        assertEquals(SetOption("t", listValue = OptionList()), Codec.decode(Codec.frame(SetOption("t", listValue = OptionList()))))
        // Whose a choice is and how its picture is drawn: fields 4 and 5, nothing on the wire for one that says neither
        val choices = OptionChoices(listOf(OptionChoice("a", "Minutnik", "ab", detail = "Zegar", sign = true)))
        assertEquals(choices, OptionChoices.decode(choices.encode()))
        assertEquals("22055a65676172" + "2801", choices.encode().toHex().substringAfter("1a026162"))
    }

    @Test fun notificationPicturesGolden() {
        fun hex(message: sh.hnet.secondos.protocol.wire.Message) = Codec.frame(message).body.toHex()
        val plain = PhoneNotification(key = "k", packageName = "p", appName = "a")
        // Fields 24 and 25 after everything older; a message's picture is its field 4
        assertEquals(true, hex(NotificationPosted(plain.copy(pictureHash = "ab", avatarHash = "cd"))).endsWith("c20102" + "6162" + "ca0102" + "6364"))
        val withMessage = plain.copy(messages = listOf(PhoneMessage("s", "", 5, "ab")))
        assertEquals(withMessage, (Codec.decode(Codec.frame(NotificationPosted(withMessage))) as NotificationPosted).notification)
    }

    @Test fun facesGolden() {
        fun hex(message: sh.hnet.secondos.protocol.wire.Message) = Codec.frame(message).body.toHex()
        val state = FacesState(listOf(WatchFace("a", "N", pictureHash = "ab", visible = false, editable = true, failed = true)), current = "a", phase = FacePhase.RUNNING.code)
        assertEquals("0a10" + "0a0161" + "12014e" + "1a026162" + "2000" + "2801" + "3001" + "120161" + "1801", hex(state))
        assertEquals(state, Codec.decode(Codec.frame(state)))
        assertEquals(Service.FACES.id, Codec.frame(state).service)
        // The messages' numbers in the service: never others
        assertEquals(listOf(1, 2, 3), listOf(state, SetFace("a"), SetFaceVisible("a", true)).map { Codec.frame(it).type })
        // A face as it mostly is – shown, nothing to edit, no picture yet – is its id and name alone
        assertEquals("0a06" + "0a0161" + "12014e", hex(FacesState(listOf(WatchFace("a", "N")))))
        assertEquals("0a05" + "0a0161" + "3801", hex(FacesState(listOf(WatchFace("a", system = true)))))
        assertEquals("2003", hex(FacesState(answered = 3)))
        assertEquals(FacePhase.UNKNOWN, FacesState(phase = 9).facePhase)
        assertEquals("0a0161", hex(SetFace("a")))
        assertEquals("0a0161" + "1001", hex(SetFaceVisible("a", true)))
        assertEquals(SetFaceVisible("a", false), Codec.decode(Codec.frame(SetFaceVisible("a", false))))
    }

    @Test fun faceStylesGolden() {
        fun hex(message: sh.hnet.secondos.protocol.wire.Message) = Codec.frame(message).body.toHex()
        assertEquals("0a0161", hex(FaceStyleRequest("a")))
        // An option's id, a switch, a whole number (zigzag: −3 is 5), a fraction (1.5 as its eight bytes)
        val values = listOf(StyleValue("s", option = "31"), StyleValue("b", bool = true), StyleValue("n", long = -3), StyleValue("d", double = 1.5))
        val style = FaceStyle("a", schemaHash = "ab", values = values, answered = 2)
        assertEquals("0a0161" + "12026162" + "1a07" + "0a0173" + "12023331" + "1a05" + "0a0162" + "1801" + "1a05" + "0a016e" + "2005" + "1a0c" + "0a0164" + "29" + "000000000000f83f" + "2002", hex(style))
        assertEquals(style, Codec.decode(Codec.frame(style)))
        val set = SetFaceStyle("a", listOf(StyleValue("s", option = "31")))
        assertEquals(set, Codec.decode(Codec.frame(set)))
        val preview = FacePreviewRequest("a", listOf(StyleValue("s", option = "32")), token = 7)
        assertEquals(preview, Codec.decode(Codec.frame(preview)))
        assertEquals("0a0161" + "1007" + "1a026162", hex(FacePreview("a", token = 7, pictureHash = "ab")))
        // The messages' numbers in the service: never others
        assertEquals(listOf(4, 5, 6, 7, 8), listOf(FaceStyleRequest("a"), style, set, preview, FacePreview("a")).map { Codec.frame(it).type })
    }

    @Test fun keptStylesGolden() {
        fun hex(message: sh.hnet.secondos.protocol.wire.Message) = Codec.frame(message).body.toHex()
        assertEquals("0807", hex(KeptStylesRequest(7)))
        val kept = KeptStyles(hash = "ab", answered = 2, token = 7)
        assertEquals("0a026162" + "1002" + "1807", hex(kept))
        assertEquals(kept, Codec.decode(Codec.frame(kept)))
        // A face's id, then each setting with its value's bytes written out
        val set = SetKeptStyle("a", listOf(KeptValue("s", "31"), KeptValue("b", "01")))
        assertEquals("0a0161" + "1207" + "0a0173" + "12023331" + "1207" + "0a0162" + "12023031", hex(set))
        assertEquals(set, Codec.decode(Codec.frame(set)))
        // No values: the watch keeps no style for the face
        assertEquals("0a0161", hex(SetKeptStyle("a")))
        assertEquals(listOf(9, 10, 11), listOf(KeptStylesRequest(7), kept, set).map { Codec.frame(it).type })
    }

    @Test fun healthGolden() {
        fun hex(message: sh.hnet.secondos.protocol.wire.Message) = Codec.frame(message).body.toHex()
        assertEquals("0801", hex(HealthWanted(true)))
        // Not wanted is nothing at all: what isn't said isn't so
        assertEquals("", hex(HealthWanted(false)))
        // The kinds of data the phone writes down, as bits; a phone that names none takes steps, as before kinds were named
        assertEquals("0801" + "1003", hex(HealthWanted(true, kinds = HealthKinds.STEPS or HealthKinds.ENERGY)))
        assertEquals(HealthKinds.STEPS, HealthKinds.of(HealthWanted(true).kinds))
        assertEquals(HealthKinds.ENERGY, HealthKinds.of(HealthKinds.ENERGY or 64))
        assertEquals(0, HealthKinds.of(64))
        assertEquals("0801" + "101f", hex(HealthWanted(true, kinds = HealthKinds.ALL)))
        // A token, then each quarter – its first minute, its steps, their millimetres –, then "more follow"
        val segments = HealthSegments(token = 3, segments = listOf(HealthSegment(start = 900, steps = 120, distance = 96_000)), more = true)
        assertEquals("0803" + "1209" + "088407" + "1078" + "1880ee05" + "1801", hex(segments))
        assertEquals(segments, Codec.decode(Codec.frame(segments)))
        // … and the calories spent on them, after the millimetres
        val spent = HealthSegments(token = 3, segments = listOf(HealthSegment(start = 900, steps = 120, distance = 96_000, energy = 3_408)))
        assertEquals("0803" + "120c" + "088407" + "1078" + "1880ee05" + "20d01a", hex(spent))
        assertEquals(spent, Codec.decode(Codec.frame(spent)))
        assertEquals("0807" + "10c801", hex(HealthTaken(token = 7, taken = 200)))
        // What was written of them, when the phone says so
        assertEquals("0807" + "10c801" + "1803", hex(HealthTaken(token = 7, taken = 200, kinds = 3)))
        // A quarter a workout began in, in its parts after the calories: from and until in milliseconds, then what each has
        val parted = HealthSegments(token = 3, segments = listOf(HealthSegment(900, 120, 96_000, 3_408, listOf(HealthPart(0, 300_000, 20, 16_000, 568), HealthPart(300_000, 900_000, 100, 80_000, 2_840)))))
        assertEquals("0803" + "122d" + "088407" + "1078" + "1880ee05" + "20d01a" + "2a0c" + "10e0a712" + "1814" + "20807d" + "28b804" + "2a11" + "08e0a712" + "10a0f736" + "1864" + "2080f104" + "289816", hex(parted))
        assertEquals(parted, Codec.decode(Codec.frame(parted)))
        // The heart rate after the steps: each measurement – its time in seconds, the beats a minute –, then each day's resting one
        val beats = HealthSegments(token = 3, heart = listOf(HealthHeart(at = 1_782_000_000, bpm = 74)), resting = listOf(HealthResting(day = 20_809, bpm = 58)))
        assertEquals("0803" + "2208" + "0880d3dcd106" + "104a" + "2a06" + "08c9a201" + "103a", hex(beats))
        assertEquals(beats, Codec.decode(Codec.frame(beats)))
        assertEquals("0807" + "1807" + "2001" + "2802", hex(HealthTaken(token = 7, kinds = 7, heart = 1, resting = 2)))
        // None taken: only the token is said
        assertEquals("0807", hex(HealthTaken(token = 7)))
        assertEquals(HealthTaken(7), Codec.decode(Codec.frame(HealthTaken(7))))
        assertEquals(Service.HEALTH.id, Codec.frame(segments).service)
        assertEquals(listOf(1, 2, 3), listOf(HealthWanted(true), segments, HealthTaken(7)).map { Codec.frame(it).type })
        // A whole message of the longest quarters stays far inside a frame
        val full = HealthSegments(
            Int.MAX_VALUE,
            List(HealthSegments.MAX) { HealthSegment(Long.MAX_VALUE / 2 + it, Int.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE) },
            more = true,
            heart = List(HealthSegments.MAX) { HealthHeart(Long.MAX_VALUE, Int.MAX_VALUE) },
            resting = List(HealthSegments.MAX) { HealthResting(Long.MAX_VALUE, Int.MAX_VALUE) },
        )
        assertTrue(Codec.frame(full).body.size < 16 * 1024)
        // Nor would every one of its quarters in as many parts as there are seldom in one
        val parts = List(4) { HealthPart(900_000, 900_000, Int.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE) }
        assertTrue(Codec.frame(full.copy(segments = full.segments.map { it.copy(parts = parts) })).body.size < 60 * 1024)
    }

    @Test fun workoutGolden() {
        fun hex(message: sh.hnet.secondos.protocol.wire.Message) = Codec.frame(message).body.toHex()
        assertEquals("0804" + "12026162", hex(HealthWorkout(4, "ab")))
        assertEquals("0804" + "1001" + "181f", hex(HealthWorkoutTaken(4, taken = true, kinds = 31)))
        // Not taken is nothing said
        assertEquals("0804", hex(HealthWorkoutTaken(4)))
        assertEquals(listOf(4, 5), listOf(HealthWorkout(4, "ab"), HealthWorkoutTaken(4)).map { Codec.frame(it).type })
        assertEquals(Service.HEALTH.id, Codec.frame(HealthWorkout(4, "ab")).service)
        // The workout itself, the blob: its kind and times, a pause, a set, the way, the climb and its floors, two readings and two positions
        val workout = WorkoutData(
            kind = "bike", start = 1000, end = 61_000, pauses = listOf(WorkoutStretch(10_000, 20_000)), sets = listOf(WorkoutStretch(0, 5000)), distance = 300_000, climbed = 6100, floors = 2,
            heart = WorkoutBeats.of(listOf(500L to 90, 1500L to 92)),
            route = WorkoutRoute.of(listOf(WorkoutPlace(1000, 52.0, 21.0, 110.5, 4.25), WorkoutPlace(2000, 52.0000100, 20.9999900, null, 3.0))),
        )
        assertEquals(
            "0a0462696b65" + "10e807" + "18c8dc03" + "2207" + "08904e" + "10a09c01" + "2a03" + "108827" + "30e0a712" + "38d42f" + "4002" +
                "4a0a" + "0a04f403e807" + "12025a5c" +
                "5224" + "0a04e807e807" + "120780c8f4ef03c801" + "1a0780e2a2c801c701" + "2204d5ac0100" + "2a04a903ac02",
            workout.encode().toHex(),
        )
        assertEquals(workout, WorkoutData.decode(workout.encode()))
        assertEquals(listOf(500L to 90, 1500L to 92), workout.heart.readings())
        val places = workout.route.places()
        assertEquals(listOf(1000L, 2000L), places.map { it.at })
        assertEquals(listOf(52.0, 52.00001), places.map { it.latitude })
        assertEquals(listOf(21.0, 20.99999), places.map { it.longitude })
        assertEquals(listOf(110.5, null), places.map { it.altitude })
        assertEquals(listOf(4.25, 3.0), places.map { it.accuracy })
    }

    @Test fun whatIsNoWorkoutIsNone() {
        assertNull(WorkoutData.decode(byteArrayOf(0x0a, 0x7f)))
        // Times without their values, places without their heights
        assertNull(WorkoutData.decode(WorkoutData(heart = WorkoutBeats(listOf(1, 2), listOf(90))).encode()))
        assertNull(WorkoutData.decode(WorkoutData(route = WorkoutRoute(listOf(1), listOf(1), listOf(1), emptyList(), listOf(1))).encode()))
    }

    @Test fun roundingAWayOffDoesntAddUp() {
        // A long way south-west in steps far below what is kept: the end is where it was all the same
        val places = List(20_000) { WorkoutPlace(it * 1000L, 52.1 - it * 0.000_000_137, 21.2 - it * 0.000_000_211, null, 3.0) }
        val last = WorkoutRoute.of(places).places().last()
        assertEquals(places.last().latitude, last.latitude, 1e-7)
        assertEquals(places.last().longitude, last.longitude, 1e-7)
        // Around the world's other side the difference is still one that fits
        val round = listOf(WorkoutPlace(0, -10.0, 179.9999, 5.0, 3.0), WorkoutPlace(1000, -10.0, -179.9999, 5.0, 3.0))
        assertEquals(round, WorkoutRoute.of(round).places())
    }

    @Test fun aWorkoutTooLongToSendIsThinnedOut() {
        val hours = 30
        val seconds = hours * 3600
        val long = WorkoutData(
            kind = "hike", start = 1_782_000_000_000, end = 1_782_000_000_000 + seconds * 1000L,
            heart = WorkoutBeats.of(List(seconds) { it * 1000L to 100 + it % 60 }),
            route = WorkoutRoute.of(List(seconds) { WorkoutPlace(it * 1000L, 50 + it * 0.000_013, 20 + it * 0.000_017, 400 + it % 700 / 7.0, 3.0 + it % 5) }),
        )
        assertTrue(long.encode().size > BlobLimits.MAX)
        val sent = long.encodeToSend()
        assertTrue(sent.size <= BlobLimits.MAX)
        // Some fifteen bytes a second, on a way that goes south and west as well
        val back = long.copy(route = WorkoutRoute.of(long.route.places().map { it.copy(latitude = -it.latitude, longitude = -it.longitude) }))
        assertTrue(back.encode().size < 15 * seconds)
        val got = WorkoutData.decode(sent)!!
        assertEquals(seconds / 2, got.route.size)
        assertEquals(listOf(0L to 100, 2000L to 102), got.heart.readings().take(2))
        // A shorter one goes as it is
        val short = long.copy(heart = WorkoutBeats.of(long.heart.readings().take(3600)), route = WorkoutRoute())
        assertArrayEquals(short.encode(), short.encodeToSend())
    }

    @Test fun dataOfNoBytesIsNamedAndNeverSent() {
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", BlobAssembler.EMPTY)
        assertEquals(emptyList<BlobChunk>(), BlobAssembler.split(BlobAssembler.EMPTY, ByteArray(0)))
        // A list with nothing in it is such data: a watch that keeps no style, a face with no setting to change
        assertEquals(BlobAssembler.EMPTY, BlobAssembler.hash(KeptStyleSet().encode()))
        assertEquals(BlobAssembler.EMPTY, BlobAssembler.hash(FaceSchema().encode()))
        assertEquals(KeptStyleSet(), KeptStyleSet.decode(ByteArray(0)))
        assertEquals(FaceSchema(), FaceSchema.decode(ByteArray(0)))
    }

    @Test fun keptStylesTravelAsABlob() {
        val styles = KeptStyleSet(listOf(KeptStyle("a", listOf(KeptValue("s", "31"), KeptValue("empty", ""))), KeptStyle("b")))
        assertEquals(styles, KeptStyleSet.decode(styles.encode()))
        assertEquals("0a0c" + "0a0161" + "1207" + "0a0173" + "12023331", KeptStyleSet(listOf(KeptStyle("a", listOf(KeptValue("s", "31"))))).encode().toHex())
        assertNull(KeptStyleSet.decode(byteArrayOf(0x0a, 0x7f)))
    }

    @Test fun aKeptStyleIsCarriedWholeOrNotAtAll() {
        fun style(vararg values: KeptValue) = KeptStyle("a", values.toList())
        assertTrue(style().carried)
        assertTrue(style(KeptValue("s", "31"), KeptValue("empty", ""), KeptValue("long", "ab".repeat(1024))).carried)
        // No face's id, a setting without a name, the same setting twice
        assertFalse(KeptStyle("", listOf(KeptValue("s", "31"))).carried)
        assertFalse(KeptStyle("x".repeat(201)).carried)
        assertFalse(style(KeptValue("", "31")).carried)
        assertFalse(style(KeptValue("s", "31"), KeptValue("s", "32")).carried)
        // Not bytes written out: half a byte, upper case, another letter; more than an option's id may be
        assertFalse(style(KeptValue("s", "3")).carried)
        assertFalse(style(KeptValue("s", "AB")).carried)
        assertFalse(style(KeptValue("s", "zz")).carried)
        assertFalse(style(KeptValue("s", "ab".repeat(1025))).carried)
        // More values than a face holds, and more of them together than a frame takes
        assertFalse(KeptStyle("a", List(65) { KeptValue("s$it", "31") }).carried)
        assertFalse(KeptStyle("a", List(30) { KeptValue("s$it", "ab".repeat(1024)) }).carried)
        // What is carried fits a frame
        val largest = SetKeptStyle("x".repeat(200), List(23) { KeptValue("s$it", "ab".repeat(1024)) })
        assertTrue(KeptStyle(largest.id, largest.values).carried)
        assertTrue(Codec.frame(largest).body.size < 60_000)
    }

    @Test fun aFacesSettingsTravelAsABlob() {
        val schema = FaceSchema(
            listOf(
                StyleSetting("color", "Kolor", kind = StyleKind.LIST.code, options = listOf(StyleOption("31", "Czarny", iconHash = "ab"), StyleOption("32", "Granat"))),
                StyleSetting("seconds", "Sekundnik", "Zużywa więcej baterii.", kind = StyleKind.BOOLEAN.code),
                StyleSetting("level", kind = StyleKind.LONG_RANGE.code, longMin = -2, longMax = 10, parentSetting = "color", parentOption = "32"),
                StyleSetting("share", kind = StyleKind.DOUBLE_RANGE.code, doubleMin = 0.0, doubleMax = 1.0),
            ),
        )
        assertEquals(schema, FaceSchema.decode(schema.encode()))
        assertEquals(StyleKind.UNKNOWN, StyleSetting("x", kind = 9).styleKind)
        // The first setting, field by field
        val first = FaceSchema(listOf(StyleSetting("c", "K", kind = 1, options = listOf(StyleOption("31", "A"))))).encode().toHex()
        assertEquals("0a11" + "0a0163" + "12014b" + "2801" + "3207" + "0a023331" + "120141", first)
        assertNull(FaceSchema.decode(byteArrayOf(0x0a, 0x7f)))
    }

    @Test fun aBlobComesTogetherOnlyWholeAndInOrder() {
        val data = ByteArray(BlobLimits.CHUNK * 2 + 10) { (it % 251).toByte() }
        val hash = BlobAssembler.hash(data)
        val chunks = BlobAssembler.split(hash, data)
        assertEquals(3, chunks.size)
        val assembler = BlobAssembler()
        assertNull(assembler.add(chunks[0]))
        assertNull(assembler.add(chunks[1]))
        assertArrayEquals(data, assembler.add(chunks[2]))
        // Out of order, or under a wrong name: nothing
        assertNull(assembler.add(chunks[1]))
        assertNull(assembler.add(chunks[0]))
        assertNull(assembler.add(chunks[2]))
        val wrong = BlobAssembler.split("00", data)
        assertNull(wrong.map { assembler.add(it) }.last())
        // Sent again from the start, it comes together
        assertArrayEquals(data, chunks.map { assembler.add(it) }.last())
    }

    @Test fun onlyAFewBlobsAreHeldUnfinished() {
        val assembler = BlobAssembler()
        val blobs = (0..BlobAssembler.IN_PROGRESS).map { n -> ByteArray(BlobLimits.CHUNK + 1) { (it + n).toByte() } }
        val chunks = blobs.map { BlobAssembler.split(BlobAssembler.hash(it), it) }
        // One more begun than is held: the first gives way, the others end as they should
        chunks.forEach { assertNull(assembler.add(it[0])) }
        assertNull(assembler.add(chunks[0][1]))
        chunks.drop(1).forEachIndexed { index, it -> assertArrayEquals(blobs[index + 1], assembler.add(it[1])) }
    }

    @Serializable
    class OptionsStateV2(
        @ProtoNumber(1) val revision: Long,
        @ProtoNumber(2) val options: List<OptionValue> = emptyList(),
        @ProtoNumber(9) val future: String? = null,
    )

    @Test fun anOlderReaderSkipsNewFields() {
        val newer = OptionsStateV2(3, listOf(OptionValue("wrist_raise", boolValue = true)), future = "later")
        val bytes = Codec.protoBuf.encodeToByteArray(OptionsStateV2.serializer(), newer)
        val older = Codec.protoBuf.decodeFromByteArray(OptionsState.serializer(), bytes)
        assertEquals(3, older.revision)
        assertEquals(true, older.options.single().boolValue)
    }

    @Test fun anUnknownMessageIsNull() {
        assertNull(Codec.decode(sh.hnet.secondos.protocol.wire.Frame(77, 1)))
    }

    @Test fun pakeAgreesOnlyOnTheSameCode() = repeat(20) { pakeOnce() }

    private fun pakeOnce() {
        val phone = CodePake(true, "482913075", random)
        val watch = CodePake(false, "482913075", random)
        watch.receiveRound1(phone.round1())
        val w1 = watch.round1()
        val w2 = watch.round2()
        phone.receiveRound1(w1)
        val p2 = phone.round2()
        phone.receiveRound2(w2)
        watch.receiveRound2(p2)
        watch.receiveRound3(phone.round3())
        phone.receiveRound3(watch.round3())
        assertArrayEquals(phone.psk(), watch.psk())

        val wrongPhone = CodePake(true, "482913076", random)
        val watch2 = CodePake(false, "482913075", random)
        watch2.receiveRound1(wrongPhone.round1())
        val v1 = watch2.round1()
        val v2 = watch2.round2()
        wrongPhone.receiveRound1(v1)
        val q2 = wrongPhone.round2()
        wrongPhone.receiveRound2(v2)
        watch2.receiveRound2(q2)
        try {
            watch2.receiveRound3(wrongPhone.round3())
            throw AssertionError("A wrong code passed")
        } catch (_: CryptoFailure) {
        }
    }
}
