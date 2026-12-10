package com.mosaedi.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CommandParserTest {
    @Test fun simpleCall() {
        val a = CommandParser.parseCall("اتصل بأحمد")
        assertEquals("call", a?.type)
        assertEquals("باحمد", a?.contact)
    }

    @Test fun callWithOn() {
        val a = CommandParser.parseCall("اتصل على أمي")
        assertEquals("call", a?.type)
        assertEquals("امي", a?.contact)
    }

    @Test fun whatsappCall() {
        val a = CommandParser.parseCall("اتصل بخالد عبر واتساب")
        assertEquals("whatsapp_call", a?.type)
        assertEquals("بخالد", a?.contact)
    }

    @Test fun notACall() {
        assertNull(CommandParser.parseCall("كم الساعة"))
        assertNull(CommandParser.parseCall("اتصل"))
    }

    @Test fun playMusic() {
        val a = CommandParser.parsePlay("شغل لي أغنية لأم كلثوم")
        assertEquals("play_media", a?.type)
        assertEquals("لام كلثوم", a?.text)
        assertEquals("play_media", CommandParser.parsePlay("ابحث في اليوتيوب عن القرآن الكريم")?.type)
    }

    @Test fun searchWithoutYoutubeIsNotPlay() {
        assertNull(CommandParser.parsePlay("ابحث عن جهة اتصال أحمد"))
        assertNull(CommandParser.parsePlay("كم الساعة"))
    }

    @Test fun deviceCommands() {
        assertEquals(CommandParser.Device.BACK, CommandParser.parseDevice("ارجع")?.kind)
        assertEquals(CommandParser.Device.READ, CommandParser.parseDevice("اقرأ الشاشة")?.kind)
        assertEquals(CommandParser.Device.READ, CommandParser.parseDevice("وش على الشاشة")?.kind)
        assertEquals(CommandParser.Device.NOTIFICATIONS, CommandParser.parseDevice("افتح الإشعارات")?.kind)
        assertEquals(CommandParser.Device.HOME, CommandParser.parseDevice("الشاشة الرئيسية")?.kind)
        assertEquals(CommandParser.Device.SCROLL_DOWN, CommandParser.parseDevice("مرر للأسفل")?.kind)
        assertEquals(CommandParser.Device.SCROLL_UP, CommandParser.parseDevice("مرر للأعلى")?.kind)
    }

    @Test fun deviceClickAndType() {
        val c = CommandParser.parseDevice("اضغط على موافق")
        assertEquals(CommandParser.Device.CLICK, c?.kind)
        assertEquals("موافق", c?.arg)
        val t = CommandParser.parseDevice("اكتب هنا مرحبا بك")
        assertEquals(CommandParser.Device.TYPE, t?.kind)
        assertEquals("مرحبا بك", t?.arg)
    }

    @Test fun deviceDoesNotStealOtherCommands() {
        assertNull(CommandParser.parseDevice("ما هي عاصمة فرنسا"))
        assertNull(CommandParser.parseDevice("اتصل بأحمد"))
        assertNull(CommandParser.parseDevice("اكتب لي رسالة لأحمد"))
    }

    @Test fun rename() {
        assertEquals("سعد", CommandParser.parseRename("غيّر اسمك إلى سعد"))
        assertEquals("أبو ناصر", CommandParser.parseRename("سمّي نفسك أبو ناصر"))
        assertNull(CommandParser.parseRename("ما اسمك"))
    }
}

class ContactMatchTest {
    @Test fun exactAndPrefix() {
        assertEquals(100, ContactResolver.matchScore("أحمد", "احمد"))
        assertEquals(90, ContactResolver.matchScore("أحمد العلي", "أحمد"))
    }

    @Test fun attachedPreposition() {
        // «بأحمد» تُفهم «أحمد»
        assertEquals(100, ContactResolver.matchScore("أحمد", "بأحمد"))
    }

    @Test fun symbolsAndEmojiIgnored() {
        assertEquals(100, ContactResolver.matchScore("أمي ❤️", "امي"))
    }

    @Test fun kinshipSynonym() {
        assertEquals(100, ContactResolver.matchScore("ماما", "أمي"))
    }

    @Test fun fuzzyIsAcceptedButBelowExact() {
        val s = ContactResolver.matchScore("خالد", "خالدد")
        assertTrue(s in 50..69)
    }

    @Test fun crossScriptArabicToLatin() {
        assertTrue(ContactResolver.matchScore("Ahmed Alali", "أحمد") >= 50)
        assertTrue(ContactResolver.matchScore("Khalid", "خالد") >= 50)
        assertTrue(ContactResolver.matchScore("Mohammed", "محمد") >= 50)
        assertTrue(ContactResolver.matchScore("Noura", "نورة") >= 50)
    }

    @Test fun crossScriptDoesNotConfuseDifferentNames() {
        assertEquals(0, ContactResolver.matchScore("Khalid", "فهد"))
        assertEquals(0, ContactResolver.matchScore("Salman", "فهد"))
    }

    @Test fun unrelatedIsZero() {
        assertEquals(0, ContactResolver.matchScore("سلمان", "فهد"))
    }
}
