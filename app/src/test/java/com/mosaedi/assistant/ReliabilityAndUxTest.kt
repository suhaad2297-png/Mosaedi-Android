package com.mosaedi.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReliabilityAndUxTest {

    @Test fun explicitDismissNothingMatchesAllDialects() {
        val phrases = listOf(
            "خلاص ما أبغى شي",
            "ما أبي شيء",
            "ما أبا شي",
            "خلاص ما عايز حاجة",
            "ما داير شي",
            "خلاص بدون شي",
            "لا شكرًا ما أبغى شي",
            "خلاص ما في شي"
        )
        for (p in phrases) {
            assertTrue("Expected dismiss match for: $p", CommandIsolation.isExplicitDismissNothing(p))
        }
        assertFalse(CommandIsolation.isExplicitDismissNothing("شكرًا"))
        assertFalse(CommandIsolation.isExplicitDismissNothing("تمام"))
        assertFalse(CommandIsolation.isExplicitDismissNothing("اتصل برؤى"))
    }

    @Test fun courtesyOnlyDoesNotTriggerExplicitDismiss() {
        assertTrue(CommandIsolation.isCourtesyOnly("شكرًا"))
        assertTrue(CommandIsolation.isCourtesyOnly("تسلم"))
        assertTrue(CommandIsolation.isCourtesyOnly("يعطيك العافية"))
        assertTrue(CommandIsolation.isCourtesyOnly("تمام"))
        assertFalse(CommandIsolation.isExplicitDismissNothing("تمام"))
        assertFalse(CommandIsolation.isCourtesyOnly("اتصل برؤى"))
    }

    @Test fun repeatAndHealthCheckPhrasesMatch() {
        assertTrue(CommandIsolation.isRepeatRequest("كرر"))
        assertTrue(CommandIsolation.isRepeatRequest("عيد اللي قلته"))
        assertTrue(CommandIsolation.isRepeatRequest("شنو قلت"))
        assertTrue(CommandIsolation.isHealthCheckQuestion("هل كل شيء يعمل"))
        assertTrue(CommandIsolation.isHealthCheckQuestion("كل شي شغال"))
    }

    @Test fun videoCallParsingAndConfirmationPrompt() {
        val waVideo = CommandParser.parseIntent("اتصل برؤى فيديو واتس") as LocalIntent.Call
        assertTrue(waVideo.video)
        assertEquals(TargetApp.WHATSAPP, waVideo.app)
        assertEquals(
            ActionExecutor.TYPE_WA_VIDEO_CALL,
            CommandParser.toActionRequest(waVideo)?.type
        )
        val prompt = Confirmation.promptFor(waVideo, "رؤى")
        assertTrue("Confirmation should say فيديو: $prompt", "فيديو" in prompt)
        assertTrue("رؤى" in prompt)

        val imoVideo = CommandParser.parseIntent("مكالمة فيديو ايمو أحمد") as LocalIntent.Call
        assertTrue(imoVideo.video)
        assertEquals(TargetApp.IMO, imoVideo.app)
        assertEquals(
            ActionExecutor.TYPE_IMO_VIDEO_CALL,
            CommandParser.toActionRequest(imoVideo)?.type
        )

        val voiceOnly = CommandParser.parseIntent("اتصل برؤى واتس") as LocalIntent.Call
        assertFalse(voiceOnly.video)
        assertEquals(
            ActionExecutor.TYPE_WA_CALL,
            CommandParser.toActionRequest(voiceOnly)?.type
        )
    }

    @Test fun contactResolverMatchesRuaaVariants() {
        val contacts = listOf(
            ContactChoice(1, "Ruaa", listOf(PhoneOption("+966501234567", "جوال", true))),
            ContactChoice(2, "Roaa", listOf(PhoneOption("+966507654321", "جوال", true)))
        )
        val r = ContactResolver.rankContacts(contacts, "رؤى")
        assertTrue("Expected Ruaa/Roaa to match رؤى, got $r", r !is ContactResolver.Resolution.NotFound)

        val single = listOf(ContactChoice(10, "Ruaa", listOf(PhoneOption("+966501234567", "جوال", true))))
        val r2 = ContactResolver.rankContacts(single, "رؤى")
        assertTrue(r2 is ContactResolver.Resolution.Unique || r2 is ContactResolver.Resolution.Maybe)
    }

    @Test fun compoundCommandSplitsCleanly() {
        val parts = CommandParser.splitCompound("اتصل برؤى وبعدها كم الساعة")
        assertEquals(2, parts.size)
        assertTrue(CommandParser.parseIntent(parts[0]) is LocalIntent.Call)
        assertTrue(LocalCommands.isTimeQuestion(parts[1]))
    }

    @Test fun echoGuardAndHallucinationAndAiSkip() {
        assertTrue(
            CommandIsolation.isEchoOfLastSpoken(
                "أتصل برؤى عبر واتساب قل أيوه أو لا",
                "أتصل برؤى عبر واتساب؟ قل أيوه أو لا."
            )
        )
        assertFalse(CommandIsolation.isEchoOfLastSpoken("أيوه", "أتصل برؤى عبر واتساب؟ قل أيوه أو لا."))
        assertTrue(WakeVerify.isHallucination("اشتركوا في القناة"))
        assertTrue(CommandIsolation.shouldSkipAi("كلام طويل جدًا في خلفية التلفاز عن الجو والطريق والسيارات والبيت والأولاد والمدرسة والعمل اليوم"))
        assertFalse(CommandIsolation.shouldSkipAi("اتصل برؤى"))
    }

    @Test fun dynamicAssistantNameWorks() {
        assertTrue(WakeVerify.matchesName("نوره", "نوره").accepted)
        assertTrue(WakeVerify.matchesName("يا نوره", "نوره").accepted)
        assertFalse(WakeVerify.matchesName("مساعدي", "نوره").accepted)
    }

    @Test fun safeDiagnosticsReportFormatting() {
        val okReport = SafeDiagnostics.Report(
            listOf(SafeDiagnostics.Check("mic", "الميكروفون", true, "الإذن ممنوح"))
        )
        assertTrue(okReport.allOk)
        assertTrue("شغال" in okReport.spokenSummary())

        val failReport = SafeDiagnostics.Report(
            listOf(
                SafeDiagnostics.Check("mic", "الميكروفون", false, "غير ممنوح", "فعّل الإذن.")
            )
        )
        assertFalse(failReport.allOk)
        assertTrue("✗" in failReport.detailText())
        assertTrue("الميكروفون" in failReport.spokenSummary())
    }
}
