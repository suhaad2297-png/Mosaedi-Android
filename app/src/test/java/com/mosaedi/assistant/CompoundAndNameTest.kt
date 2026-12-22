package com.mosaedi.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CompoundAndNameTest {
    private val name = "مساعدي"

    @Test fun stripsAssistantNameFromEitherSide() {
        assertEquals("كم الساعة", CommandParser.stripAssistantName("مساعدي كم الساعة", name))
        assertEquals("اتصل على رؤى بالواتس", CommandParser.stripAssistantName("مساعد اتصل على رؤى بالواتس", name))
        assertEquals("افتح اليوتيوب", CommandParser.stripAssistantName("يا مساعدي افتح اليوتيوب", name))
        assertEquals("كم الساعة", CommandParser.stripAssistantName("كم الساعة يا مساعدي", name))
        assertEquals("", CommandParser.stripAssistantName("مساعدي", name))
    }

    @Test fun doesNotStripLookalikeWords() {
        assertEquals("ساعدني اتصل", CommandParser.stripAssistantName("ساعدني اتصل", name))
    }

    @Test fun splitsExplicitSequentialCommands() {
        assertEquals(
            listOf("اتصل على رؤى بالواتس", "كم الساعة"),
            CommandParser.splitCompound("اتصل على رؤى بالواتس وبعدها كم الساعة")
        )
        assertEquals(3, CommandParser.splitCompound("كم الساعة وبعدين افتح اليوتيوب وبعدها شغل لي اغنية عمرو دياب").size)
    }

    @Test fun doesNotSplitNonCommands() {
        assertEquals(1, CommandParser.splitCompound("شغل لي اغنية بعدين").size)
        assertEquals(1, CommandParser.splitCompound("اتصل على احمد").size)
    }

    @Test fun assistantWordIsNeverAContact() {
        assertTrue(ContactResolver.isAssistantWord("مساعد"))
        assertTrue(ContactResolver.isAssistantWord("مساعدي"))
    }
}
