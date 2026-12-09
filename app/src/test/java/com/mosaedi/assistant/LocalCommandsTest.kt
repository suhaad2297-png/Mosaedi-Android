package com.mosaedi.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LocalCommandsTest {
    @Test fun time() {
        assertEquals(LocalCommands.Kind.TIME, LocalCommands.match("كم الساعة الآن؟"))
        assertEquals(LocalCommands.Kind.TIME, LocalCommands.match("ما الوقت"))
    }

    @Test fun date() {
        assertEquals(LocalCommands.Kind.DATE, LocalCommands.match("ما هو التاريخ"))
        assertEquals(LocalCommands.Kind.DATE, LocalCommands.match("أي يوم اليوم"))
        assertEquals(LocalCommands.Kind.DATE, LocalCommands.match("اليوم"))
    }

    @Test fun battery() {
        assertEquals(LocalCommands.Kind.BATTERY, LocalCommands.match("كم نسبة البطارية"))
    }

    @Test fun greeting() {
        assertEquals(LocalCommands.Kind.GREETING, LocalCommands.match("مرحباً"))
        assertEquals(LocalCommands.Kind.GREETING, LocalCommands.match("السلام عليكم"))
    }

    @Test fun otherSentencesGoToAi() {
        assertNull(LocalCommands.match("اشرح لي كيف تعمل الخلايا الشمسية"))
        // جملة تحتوي «اليوم» لكنها سؤال عام: يجب ألا تُخطف كأمر تاريخ
        assertNull(LocalCommands.match("ماذا أطبخ اليوم للعشاء"))
        assertNull(LocalCommands.match(""))
    }

    @Test fun longSentenceWithKeywordGoesToAi() {
        assertNull(LocalCommands.match("اشرح لي تاريخ الدولة العباسية وأسباب سقوطها باختصار"))
    }

    @Test fun normalizeStripsDiacriticsAndUnifiesLetters() {
        assertEquals("مرحبا", LocalCommands.normalize("مَرْحَباً".replace("ً", "")))
        assertEquals("الساعه", LocalCommands.normalize("الساعة"))
        assertEquals("اهلا", LocalCommands.normalize("أهلاً".replace("ً", "")))
    }

    @Test fun accessibilityCommand() {
        assertEquals(LocalCommands.Kind.ACCESSIBILITY, LocalCommands.match("افتح إعدادات خدمة الوصول"))
    }

    @Test fun autoStartCommands() {
        assertEquals(LocalCommands.Kind.AUTOSTART_ON, LocalCommands.match("شغل المساعد عند فتح الشاشة"))
        assertEquals(LocalCommands.Kind.AUTOSTART_OFF, LocalCommands.match("أوقف التشغيل التلقائي"))
    }
}
