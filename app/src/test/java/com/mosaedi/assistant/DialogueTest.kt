package com.mosaedi.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DialogueTest {
    private val ahmed = ContactChoice(1, "أحمد محمد", listOf(PhoneOption("+249912345678", "جوال", true)))
    private fun unique(c: ContactChoice = ahmed) = ContactResolver.Resolution.Unique(c, 100, c.displayName)

    @Test fun callAsksAppThenConfirmsThenExecutes() {
        var t = ConversationDialogue.start(LocalIntent.Call("أحمد", null), 0)
        assertTrue(t.effect is DialogueEffect.ResolveContact)
        t = ConversationDialogue.onContactResolution(t.state!!, unique(), 1_000)
        assertTrue(t.prompt!!.contains("واتس ولا بوتيم"))
        t = ConversationDialogue.onInput(t.state!!, "بوتيم", 2_000)
        assertEquals(DialogueStep.CONFIRM, t.state!!.step)
        assertTrue(t.prompt!!.contains("أحمد محمد"))
        assertTrue(t.prompt!!.contains("البوتيم"))
        t = ConversationDialogue.onInput(t.state!!, "أيوه", 3_000)
        assertNull(t.state)
        val exec = t.effect as DialogueEffect.Execute
        assertEquals(TargetApp.BOTIM, (exec.action.intent as LocalIntent.Call).app)
        assertEquals("+249912345678", exec.action.e164)
    }

    @Test fun pronounCallAsksWho() {
        val t = ConversationDialogue.start(LocalIntent.Call(null, null), 0)
        assertEquals("أدق لي منو؟", t.prompt)
        val t2 = ConversationDialogue.onInput(t.state!!, "أحمد", 1_000)
        assertTrue(t2.effect is DialogueEffect.ResolveContact)
        assertEquals("أحمد", (t2.effect as DialogueEffect.ResolveContact).spokenName)
    }

    @Test fun messageAsksAppAndTextOneQuestionAtATime() {
        var t = ConversationDialogue.start(LocalIntent.SendMessage("أحمد", null, null), 0)
        t = ConversationDialogue.onContactResolution(t.state!!, unique(), 1_000)
        assertTrue(t.prompt!!.contains("واتس ولا بوتيم"))
        t = ConversationDialogue.onInput(t.state!!, "واتس", 2_000)
        assertEquals("شنو الرسالة الداير ترسلها؟", t.prompt)
        t = ConversationDialogue.onInput(t.state!!, "أنا وصلت البيت", 3_000)
        assertTrue(t.prompt!!.contains("أنا وصلت البيت"))
        assertTrue(t.prompt!!.contains("الواتساب"))
        t = ConversationDialogue.onInput(t.state!!, "تمام أرسل", 4_000)
        assertTrue(t.effect is DialogueEffect.Execute)
    }

    @Test fun unclearConfirmationRepromptsFullConfirmation() {
        var t = ConversationDialogue.start(LocalIntent.Call("أحمد", TargetApp.WHATSAPP), 0)
        t = ConversationDialogue.onContactResolution(t.state!!, unique(), 1_000)
        assertEquals(DialogueStep.CONFIRM, t.state!!.step)
        t = ConversationDialogue.onInput(t.state!!, "شنو قلت؟", 2_000)
        assertEquals(DialogueStep.CONFIRM, t.state!!.step)
        assertTrue(t.prompt!!.contains("ما فهمت"))
        assertTrue(t.prompt!!.contains("أحمد محمد"))
        // أمر جديد أثناء التأكيد لا ينفّذ ولا يلغي صامتًا
        t = ConversationDialogue.onInput(t.state!!, "افتح البوتيم", 3_000)
        assertEquals(DialogueStep.CONFIRM, t.state!!.step)
        t = ConversationDialogue.onInput(t.state!!, "لا", 4_000)
        assertTrue(t.effect is DialogueEffect.Cancelled)
    }

    @Test fun khalasInConfirmationAsksClarification() {
        var t = ConversationDialogue.start(LocalIntent.Call("أحمد", TargetApp.PHONE), 0)
        t = ConversationDialogue.onContactResolution(t.state!!, unique(), 1_000)
        t = ConversationDialogue.onInput(t.state!!, "خلاص", 2_000)
        assertEquals(DialogueStep.CONFIRM, t.state!!.step)
        assertTrue(t.prompt!!.contains("أنفّذ، ولا ألغي"))
        // خلاص ثانية ما زالت غامضة هنا
        t = ConversationDialogue.onInput(t.state!!, "خلاص", 3_000)
        assertEquals(DialogueStep.CONFIRM, t.state!!.step)
        t = ConversationDialogue.onInput(t.state!!, "أيوه", 4_000)
        assertTrue(t.effect is DialogueEffect.Execute)
    }

    @Test fun khalasWhileCollectingAsksCancelOrContinue() {
        var t = ConversationDialogue.start(LocalIntent.Call(null, null), 0)
        t = ConversationDialogue.onInput(t.state!!, "خلاص", 1_000)
        assertTrue(t.prompt!!.contains("ألغي الموضوع"))
        t = ConversationDialogue.onInput(t.state!!, "لا", 2_000)
        assertEquals("أدق لي منو؟", t.prompt)
        t = ConversationDialogue.onInput(t.state!!, "خلاص", 3_000)
        // بعد سؤال الإلغاء الصريح، خلاص ثانية = قبول الإلغاء (سياق واضح)
        t = ConversationDialogue.onInput(t.state!!, "خلاص", 4_000)
        assertTrue(t.effect is DialogueEffect.Cancelled)
    }

    @Test fun expiresAfter45Seconds() {
        val t = ConversationDialogue.start(LocalIntent.Call(null, null), 0)
        val late = ConversationDialogue.onInput(t.state!!, "أحمد", 46_000)
        assertTrue(late.effect is DialogueEffect.Expired)
        assertNull(late.state)
        val tick = ConversationDialogue.tick(t.state!!, 46_000)
        assertTrue(tick.effect is DialogueEffect.Expired)
    }

    @Test fun lockCancels() {
        val t = ConversationDialogue.start(LocalIntent.SendMessage("أحمد", TargetApp.WHATSAPP, "سلام"), 0)
        val locked = ConversationDialogue.onLock(t.state)
        assertTrue(locked.effect is DialogueEffect.Cancelled)
        assertEquals(CancelReason.LOCKED, (locked.effect as DialogueEffect.Cancelled).reason)
        assertNull(locked.state)
    }

    @Test fun ambiguousCandidatesAskWhichOne() {
        val cands = listOf(
            ContactResolver.ScoredContact(ahmed, 90, "أحمد"),
            ContactResolver.ScoredContact(
                ContactChoice(2, "أحمد حسن", listOf(PhoneOption("+249987654321"))), 90, "أحمد"
            )
        )
        var t = ConversationDialogue.start(LocalIntent.Call("أحمد", TargetApp.PHONE), 0)
        t = ConversationDialogue.onContactResolution(
            t.state!!, ContactResolver.Resolution.Ambiguous(cands), 1_000
        )
        assertTrue(t.prompt!!.contains("ياتو واحد"))
        t = ConversationDialogue.onInput(t.state!!, "الثاني", 2_000)
        assertEquals(DialogueStep.CONFIRM, t.state!!.step)
        assertTrue(t.prompt!!.contains("أحمد حسن"))
    }

    @Test fun multipleNumbersAskWhichNumber() {
        val multi = ContactChoice(
            1, "أحمد محمد",
            listOf(PhoneOption("+249912345678", "جوال", true), PhoneOption("+249183456789", "بيت"))
        )
        var t = ConversationDialogue.start(LocalIntent.Call("أحمد", TargetApp.PHONE), 0)
        t = ConversationDialogue.onContactResolution(
            t.state!!, ContactResolver.Resolution.MultipleNumbers(multi, 100, "أحمد"), 1_000
        )
        assertTrue(t.prompt!!.contains("ياتو رقم"))
        t = ConversationDialogue.onInput(t.state!!, "البيت", 2_000)
        assertEquals(DialogueStep.CONFIRM, t.state!!.step)
        assertEquals("+249183456789", t.state!!.phone!!.number)
    }

    @Test fun savedLocalNumberWithClearFormatGetsCountryWithoutAsking() {
        val local = ContactChoice(1, "أحمد محمد", listOf(PhoneOption("0912345678", "جوال", true)))
        var t = ConversationDialogue.start(LocalIntent.SendMessage("أحمد", TargetApp.WHATSAPP, "سلام"), 0)
        t = ConversationDialogue.onContactResolution(t.state!!, unique(local), 1_000)
        assertEquals(DialogueStep.CONFIRM, t.state!!.step)
        assertEquals("+249912345678", t.state!!.e164)
    }

    @Test fun localNumberForWhatsappAsksCountrySudanSupported() {
        val local = ContactChoice(1, "أحمد محمد", listOf(PhoneOption("0331234567", "جوال", true)))
        var t = ConversationDialogue.start(LocalIntent.SendMessage("أحمد", TargetApp.WHATSAPP, "سلام"), 0)
        t = ConversationDialogue.onContactResolution(t.state!!, unique(local), 1_000)
        assertEquals(DialogueStep.NEED_COUNTRY, t.state!!.step)
        assertTrue(t.prompt!!.contains("مفتاح الدولة"))
        t = ConversationDialogue.onInput(t.state!!, "السودان", 2_000)
        assertEquals(DialogueStep.CONFIRM, t.state!!.step)
        assertEquals("+249331234567", t.state!!.e164)
    }

    @Test fun directInternationalNumberNeedsNoContactLookup() {
        var t = ConversationDialogue.start(LocalIntent.Call("+249912345678", TargetApp.BOTIM), 0)
        assertEquals(DialogueStep.CONFIRM, t.state!!.step)
        t = ConversationDialogue.onInput(t.state!!, "أيوه", 1_000)
        assertTrue(t.effect is DialogueEffect.Execute)
    }

    @Test fun directAmbiguousNumberAsksCountry() {
        var t = ConversationDialogue.start(LocalIntent.Call("0551234567", TargetApp.WHATSAPP), 0)
        assertEquals(DialogueStep.NEED_COUNTRY, t.state!!.step)
        t = ConversationDialogue.onInput(t.state!!, "السعودية", 1_000)
        assertEquals("+966551234567", t.state!!.e164)
    }

    @Test fun maybeAsksDidYouMean() {
        var t = ConversationDialogue.start(LocalIntent.Call("احمدو", TargetApp.PHONE), 0)
        t = ConversationDialogue.onContactResolution(
            t.state!!,
            ContactResolver.Resolution.Maybe(ContactResolver.ScoredContact(ahmed, 40, "أحمد")),
            1_000
        )
        assertTrue(t.prompt!!.contains("هل تقصد أحمد محمد"))
        t = ConversationDialogue.onInput(t.state!!, "لا", 2_000)
        assertEquals(DialogueStep.NEED_CONTACT, t.state!!.step)
    }

    @Test fun openAppAndTimeExecuteWithoutConfirmation() {
        val open = ConversationDialogue.start(LocalIntent.OpenApp(TargetApp.BOTIM), 0)
        assertTrue(open.effect is DialogueEffect.Execute)
        val time = ConversationDialogue.start(LocalIntent.AskTime, 0)
        assertTrue(time.effect is DialogueEffect.Execute)
    }

    @Test fun explicitCancelAnywhere() {
        var t = ConversationDialogue.start(LocalIntent.SendMessage(null, null, null), 0)
        t = ConversationDialogue.onInput(t.state!!, "إلغاء", 1_000)
        assertTrue(t.effect is DialogueEffect.Cancelled)
        assertEquals(CancelReason.USER, (t.effect as DialogueEffect.Cancelled).reason)
    }
}
