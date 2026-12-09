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

    @Test fun unrelatedIsZero() {
        assertEquals(0, ContactResolver.matchScore("سلمان", "فهد"))
    }
}
