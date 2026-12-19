package sh.hnet.secondos.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import sh.hnet.secondos.protocol.wire.FaceLimits
import sh.hnet.secondos.protocol.wire.FaceSchema
import sh.hnet.secondos.protocol.wire.FaceStyle
import sh.hnet.secondos.protocol.wire.KeptStyle
import sh.hnet.secondos.protocol.wire.KeptStyleSet
import sh.hnet.secondos.protocol.wire.KeptValue
import sh.hnet.secondos.protocol.wire.StyleKind
import sh.hnet.secondos.protocol.wire.StyleOption
import sh.hnet.secondos.protocol.wire.StyleSetting
import sh.hnet.secondos.protocol.wire.StyleValue

class WatchFaceStylesTest {
    private val hash = "ab".repeat(32)
    private fun list(id: String, vararg options: String, parent: Pair<String, String>? = null) =
        StyleSetting(id, id.uppercase(), kind = StyleKind.LIST.code, options = options.map { StyleOption(it, it) }, parentSetting = parent?.first, parentOption = parent?.second)

    @Test fun valuesAsTheyShouldBeAreKeptAsTheyAre() {
        val style = FaceStyle("a", hash, listOf(StyleValue("s", option = "31"), StyleValue("b", bool = false), StyleValue("n", long = -3), StyleValue("d", double = 0.5)), answered = 4)
        assertEquals(style, style.checked())
    }

    @Test fun valuesAreHeldToWhatTheyMayBe() {
        val style = FaceStyle(
            "a",
            "not a hash",
            listOf(StyleValue("s", option = "31"), StyleValue("s", option = "32"), StyleValue("", bool = true), StyleValue("x", option = ""), StyleValue("d", double = Double.NaN)) +
                (0 until 50).map { StyleValue("n$it", long = 1) },
            answered = -1,
        )
        val checked = style.checked()
        assertEquals(null, checked.schemaHash)
        assertEquals(StyleValue("s", option = "31"), checked.values.first())
        assertEquals(FaceLimits.SETTINGS, checked.values.size)
        assertEquals(0, checked.answered)
    }

    @Test fun settingsAreHeldToWhatTheyMayBe() {
        val schema = FaceSchema(
            listOf(
                list("color", "1", "1", "2"),
                StyleSetting("unknown", kind = 9),
                StyleSetting("", kind = StyleKind.BOOLEAN.code),
                StyleSetting("empty", kind = StyleKind.LIST.code),
                StyleSetting("range", kind = StyleKind.LONG_RANGE.code, longMin = 5, longMax = 5),
                StyleSetting("share", kind = StyleKind.DOUBLE_RANGE.code, doubleMin = 0.0, doubleMax = Double.POSITIVE_INFINITY),
                StyleSetting("level", "n".repeat(500), kind = StyleKind.LONG_RANGE.code, longMin = 0, longMax = 10, iconHash = "no", parentSetting = "color"),
                list("color", "3"),
            ),
        )
        val checked = schema.checked().settings
        assertEquals(listOf("color", "level"), checked.map { it.id })
        assertEquals(listOf("1", "2"), checked[0].options.map { it.id })
        assertEquals(FaceLimits.TEXT, checked[1].name.length)
        assertEquals(null, checked[1].iconHash)
        // Half a parent is none
        assertEquals(null, checked[1].parentSetting)
    }

    @Test fun aSettingOfAnOptionShowsWhileThatOptionIsChosen() {
        val schema = FaceSchema(
            listOf(
                list("background", "plain", "gradient"),
                list("direction", "up", "down", parent = "background" to "gradient"),
                list("strength", "low", "high", parent = "direction" to "down"),
                list("hands", "a", "b"),
                // The same setting under two options of its parent: one row
                list("tint", "x", "y", parent = "hands" to "a"),
                list("tint", "x", "y", parent = "hands" to "b"),
            ),
        ).checked()
        fun shown(vararg values: Pair<String, String>) = schema.shown(values.associate { it.first to StyleValue(it.first, option = it.second) }).map { it.first.id to it.second }
        assertEquals(listOf("background" to 0, "hands" to 0, "tint" to 1), shown("background" to "plain", "hands" to "b"))
        assertEquals(listOf("background" to 0, "direction" to 1, "hands" to 0), shown("background" to "gradient", "direction" to "up", "hands" to "c"))
        assertEquals(listOf("background" to 0, "direction" to 1, "strength" to 2, "hands" to 0, "tint" to 1), shown("background" to "gradient", "direction" to "down", "hands" to "a"))
        // A child of a parent that isn't shown isn't shown, whatever its own parent's value says
        assertEquals(listOf("background" to 0, "hands" to 0), shown("background" to "plain", "direction" to "down", "hands" to "c"))
    }

    @Test fun keptStylesAreHeldToWhatTheyMayBe() {
        val good = KeptStyle("a", listOf(KeptValue("color", "31"), KeptValue("seconds", "01")))
        assertEquals(KeptStyleSet(listOf(good, KeptStyle("b"))), KeptStyleSet(listOf(good, KeptStyle("b"))).checked())
        assertEquals(KeptStyleSet(), KeptStyleSet().checked())
        // All of them or none: a style the link doesn't carry whole, a face twice, a face without an id, more faces than a watch has
        assertNull(KeptStyleSet(listOf(good, KeptStyle("b", listOf(KeptValue("color", "XY"))))).checked())
        assertNull(KeptStyleSet(listOf(good, KeptStyle("a"))).checked())
        assertNull(KeptStyleSet(listOf(good, KeptStyle(""))).checked())
        assertNull(KeptStyleSet(List(FaceLimits.FACES + 1) { KeptStyle("f$it") }).checked())
        assertEquals(FaceLimits.FACES, KeptStyleSet(List(FaceLimits.FACES) { KeptStyle("f$it") }).checked()!!.styles.size)
    }

    @Test fun aCombinationHasOneNameWhateverItsOrder() {
        val a = listOf(StyleValue("s", option = "31"), StyleValue("b", bool = true), StyleValue("n", long = 2))
        assertEquals(styleKey(a), styleKey(a.reversed()))
        assertEquals("b=true|n=2|s=31", styleKey(a))
        assertEquals(false, styleKey(a) == styleKey(a.map { if (it.setting == "s") it.copy(option = "32") else it }))
    }
}
