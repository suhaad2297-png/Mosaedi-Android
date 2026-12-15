package com.mosaedi.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionIsolationTest {
    @Test fun secondSessionInvalidatesLateReplyFromFirst() {
        val gate = SessionGate()
        val first = gate.begin("wake", 1_000L)
        assertTrue(gate.isCurrent(first.id))
        gate.finish(first.id)
        val second = gate.begin("wake", 2_000L)
        assertFalse("رد متأخر من الجلسة الأولى باطل", gate.isCurrent(first.id))
        assertTrue(gate.isCurrent(second.id))
        assertTrue(second.id > first.id)
    }

    @Test fun executionClaimedOncePerSessionOnly() {
        val gate = SessionGate()
        val first = gate.begin("wake", 1_000L)
        val action = ActionRequest("whatsapp_call", "Jennifer", "", "whatsapp")
        val key = CommandIsolation.executionKey(action, "Jennifer", "+15551234567")
        assertTrue(gate.claimExecution(first.id, key))
        assertFalse("لا تنفيذ مكرر داخل الجلسة", gate.claimExecution(first.id, key))
        gate.finish(first.id)
        assertFalse("لا تنفيذ من جلسة منتهية", gate.claimExecution(first.id, key))
        val second = gate.begin("manual", 2_000L)
        assertTrue(gate.claimExecution(second.id, key))
    }

    @Test fun twoDifferentConsecutiveCommandsSecondIsFreshNotAnswerToFirst() {
        assertTrue(CommandIsolation.isFreshCommand("افتح البوتيم"))
        assertTrue(CommandIsolation.isFreshCommand("ابحث عن Jennifer بالواتس"))
        assertTrue(CommandIsolation.isFreshCommand("هسي الساعة كم"))
        val first = CommandParser.parseIntent("دق لي على أحمد واتس")
        val second = CommandParser.parseIntent("افتح البوتيم")
        assertTrue(first is LocalIntent.Call)
        assertTrue(second is LocalIntent.OpenApp)
        assertEquals(TargetApp.BOTIM, (second as LocalIntent.OpenApp).app)
    }

    @Test fun backgroundAndTvSpeechAreNotFreshCommands() {
        assertFalse(CommandIsolation.isFreshCommand("قال المذيع إن الطقس اليوم حار"))
        assertFalse(CommandIsolation.isFreshCommand("اشتركوا في القناة وفعلوا الجرس"))
        assertFalse(CommandIsolation.isFreshCommand("وبعدين راحوا السوق وجابوا خضار"))
        assertFalse(WakeVerify.matchesName("قالت نوره أمس إنها جاية", "نوره").accepted)
        assertFalse(WakeVerify.matchesName("النور طافي في الغرفة", "نوره").accepted)
    }

    @Test fun followUpWindowExpiresAndNeedsAllowedReason() {
        val until = 10_000L
        assertTrue(WakeVerify.listenAllowed(WakeVerify.ListenReason.FOLLOW_UP, 9_999L, until))
        assertFalse(WakeVerify.listenAllowed(WakeVerify.ListenReason.FOLLOW_UP, 10_001L, until))
        assertFalse(WakeVerify.listenAllowed(null, 9_999L, until))
        assertEquals(6_000L, WakeVerify.FOLLOW_UP_WINDOW_MS)
    }

    @Test fun backgroundTimeQuestionIsLocalFreshCommand() {
        assertTrue(LocalCommands.isTimeQuestion("نوره هسي الساعة كم"))
        assertTrue(CommandIsolation.isFreshCommand("يا نوره الساعة كام دلوقتي"))
        assertFalse(LocalCommands.isTimeQuestion("رسل رسالة الساعة خمسة"))
    }
}

class EnglishWhatsAppNameTest {
    private val contacts = listOf(
        ContactChoice(1, "Jennifer", listOf(PhoneOption("+15551234567", "جوال", true))),
        ContactChoice(2, "Mary-Jane Smith", listOf(PhoneOption("+15557654321", "جوال", true))),
        ContactChoice(3, "أحمد محمد", listOf(PhoneOption("+249912345678", "جوال", true))),
        ContactChoice(4, "Christopher", listOf(PhoneOption("+15550001111", "جوال", true)))
    )

    private fun resolvedId(spoken: String): Long? =
        when (val r = ContactResolver.rankContacts(contacts, spoken)) {
            is ContactResolver.Resolution.Unique -> r.contact.id
            is ContactResolver.Resolution.Maybe -> r.candidate.contact.id
            else -> null
        }

    @Test fun arabicPronunciationOfEnglishName() {
        assertEquals(1L, resolvedId("جينيفر"))
        assertEquals(4L, resolvedId("كريستوفر"))
    }

    @Test fun englishSpellingSpokenInArabic() {
        val variants = ContactResolver.parseSpelledNameVariants("جي إي إن إن آي إف إي آر")
        assertTrue("jennifer في $variants", "jennifer" in variants)
        assertEquals(1L, resolvedId("جي إي إن إن آي إف إي آر"))
        assertEquals(1L, resolvedId("جاي إي إن إن آي إف إي آر"))
    }

    @Test fun englishLettersSpelling() {
        assertEquals(1L, resolvedId("J E N N I F E R"))
        // مثال سها بحرف G: لا رفض صامت، بل Jennifer مرشحة/محسومة للسؤال
        assertEquals(1L, resolvedId("G E N N I F E R"))
    }

    @Test fun partialSpellingAndHyphenAndSpaces() {
        assertEquals(1L, resolvedId("J E N N"))
        assertEquals(1L, resolvedId("جي إي إن إن"))
        assertEquals(2L, resolvedId("Mary Jane Smith"))
        assertEquals(2L, resolvedId("M A R Y مسافة J A N E"))
    }

    @Test fun spellingInsideWhatsAppSearchCommand() {
        val intent = CommandParser.parseIntent("ابحث بالواتس جي إي إن إن آي إف إي آر")
        assertTrue(intent is LocalIntent.OpenChat)
        intent as LocalIntent.OpenChat
        assertEquals(TargetApp.WHATSAPP, intent.app)
        assertEquals(1L, resolvedId(intent.contact.orEmpty()))

        val byName = CommandParser.parseIntent("ابحث عن Jennifer بالواتس")
        assertTrue(byName is LocalIntent.OpenChat)
        assertEquals(1L, resolvedId((byName as LocalIntent.OpenChat).contact.orEmpty()))

        val arabic = CommandParser.parseIntent("افتح محادثة أحمد محمد واتس")
        assertTrue(arabic is LocalIntent.OpenChat)
        assertEquals(3L, resolvedId((arabic as LocalIntent.OpenChat).contact.orEmpty()))
    }

    @Test fun weakMatchAsksInsteadOfRefusing() {
        val r = ContactResolver.rankContacts(contacts, "J E N")
        assertTrue(r !is ContactResolver.Resolution.NotFound)
        assertEquals(1L, resolvedId("J E N"))
    }
}

class RealisticEnglishAndOverlapTest {
    private val contacts = listOf(
        ContactChoice(1, "Jennifer", listOf(PhoneOption("+15551234567", "جوال", true))),
        ContactChoice(3, "أحمد محمد", listOf(PhoneOption("+249912345678", "جوال", true)))
    )
    private fun id(spoken: String): Long? = when (val r = ContactResolver.rankContacts(contacts, spoken)) {
        is ContactResolver.Resolution.Unique -> r.contact.id
        is ContactResolver.Resolution.Maybe -> r.candidate.contact.id
        else -> null
    }
    @Test fun realisticWhisperSpellings() {
        assertEquals(1L, id("جي و إي و إن و إن و آي و إف و إي و آر"))
        assertEquals(1L, id("جينيفير"))
        assertEquals(1L, id("جنيفر"))
        assertTrue(ContactResolver.parseSpelledNameVariants("جيايننايفر").isNotEmpty() ||
            id("جيايننايفر") == 1L)
    }
    @Test fun hintPutsContactNamesBeforeCommandsWithinBackendLimit() {
        val hint = ContactResolver.sttHint(listOf("Jennifer", "جينيفر", "Christopher", "كريستوفر"))
        assertTrue(hint.length <= 290)
        assertTrue(hint.indexOf("Jennifer") < hint.indexOf("دق لي"))
        assertTrue("جينيفر" in hint)
    }
    @Test fun freeFormSecondCommandCutsPendingContext() {
        assertTrue(CommandIsolation.isFreshCommand("شوف لي آخر رسالة واتس"))
        assertTrue(CommandIsolation.isFreshCommand("ابغى أكلم أحمد"))
        assertFalse(CommandIsolation.isFreshCommand("نعم"))
        assertFalse(CommandIsolation.isFreshCommand("تمام كذا"))
    }
}

class AuditRegressionTest {
    @Test fun spelledCallOverTenTokensParses() {
        val intent = CommandParser.parseIntent("اتصل على جي إي إن إن آي إف إي آر واتس")
        assertTrue(intent is LocalIntent.Call)
        assertEquals(TargetApp.WHATSAPP, (intent as LocalIntent.Call).app)
    }
    @Test fun longAmbiguousSpellingKeepsCorrectVariant() {
        assertTrue("victoria" in ContactResolver.parseSpelledNameVariants("في آي سي تي أو آر آي إي"))
        assertTrue("bob" in ContactResolver.parseSpelledNameVariants("بيه أو بيه"))
    }
    @Test fun confirmationVerbsAloneAreNotFreshCommands() {
        assertFalse(CommandIsolation.isFreshCommand("ايوه ارسل"))
        assertFalse(CommandIsolation.isFreshCommand("دق"))
        assertFalse(CommandIsolation.isFreshCommand("ابغى الواتس"))
        assertTrue(CommandIsolation.isFreshCommand("افتح البوتيم"))
    }
}
