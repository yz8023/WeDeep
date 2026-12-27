package app.wedeep.core
import app.wedeep.core.model.DisplayNames
import org.junit.Assert.*
import org.junit.Test
class DisplayNamesTest {
    @Test fun invisibleNames() {
        for (s in listOf("", " ", "\u200b\u200d\u2060\ufeff", "\u3164", "\u2800", "\ufe0f")) {
            assertFalse(DisplayNames.hasVisibleGlyph(s))
            assertTrue(DisplayNames.display(s, "wxid_fixture").contains("wxid_fixture"))
        }
    }
    @Test fun preserveRawEmojiAndCombining() {
        for (s in listOf("🧑🏽\u200d💻", "e\u0301", "A\u200b", "汉字", "  名称  ")) assertEquals(s, DisplayNames.display(s, "id"))
        assertEquals("昵称", DisplayNames.preferred("\u200b", "昵称", "id"))
        assertEquals("U+200B U+1F600", DisplayNames.unicode("\u200b😀"))
    }
}
