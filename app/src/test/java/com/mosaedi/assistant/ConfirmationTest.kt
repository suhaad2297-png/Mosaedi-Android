package com.mosaedi.assistant

import org.junit.Assert.assertEquals
import org.junit.Test

class ConfirmationTest {
    @Test fun yes() {
        assertEquals(Confirmation.Answer.YES, Confirmation.parse("نعم"))
        assertEquals(Confirmation.Answer.YES, Confirmation.parse("أيوه أرسل"))
        assertEquals(Confirmation.Answer.YES, Confirmation.parse("تمام"))
        assertEquals(Confirmation.Answer.YES, Confirmation.parse("أرسل"))
    }

    @Test fun no() {
        assertEquals(Confirmation.Answer.NO, Confirmation.parse("لا"))
        assertEquals(Confirmation.Answer.NO, Confirmation.parse("لا ترسل"))
        assertEquals(Confirmation.Answer.NO, Confirmation.parse("إلغاء"))
    }

    @Test fun newCommandIsNotAConfirmation() {
        // «أرسل» في بداية أمر جديد لا يجب أن تُعد تأكيدًا
        assertEquals(Confirmation.Answer.OTHER, Confirmation.parse("أرسل رسالة إلى خالد أنني وصلت"))
        assertEquals(Confirmation.Answer.OTHER, Confirmation.parse("كم الساعة"))
        assertEquals(Confirmation.Answer.OTHER, Confirmation.parse(""))
    }
}


class KhalasConfirmationTest {
    @Test fun khalasAloneIsAmbiguousNotBlindCancel() {
        assertEquals(Confirmation.Answer.OTHER, Confirmation.parse("خلاص"))
        assertEquals(
            Confirmation.ConfirmAnswer.AMBIGUOUS_KHALAS,
            Confirmation.parseDetailed("خلاص")
        )
    }

    @Test fun khalasWithClearVerb() {
        assertEquals(Confirmation.Answer.YES, Confirmation.parse("خلاص أرسل"))
        assertEquals(Confirmation.Answer.YES, Confirmation.parse("خلاص تمام"))
        assertEquals(Confirmation.Answer.NO, Confirmation.parse("خلاص لا"))
        assertEquals(Confirmation.Answer.NO, Confirmation.parse("خلاص ألغي"))
    }

    @Test fun sudaneseYesNo() {
        assertEquals(Confirmation.Answer.YES, Confirmation.parse("أيوه"))
        assertEquals(Confirmation.Answer.YES, Confirmation.parse("زين"))
        assertEquals(Confirmation.Answer.NO, Confirmation.parse("ما ترسل"))
        assertEquals(Confirmation.Answer.NO, Confirmation.parse("ما تدق"))
        assertEquals(Confirmation.Answer.OTHER, Confirmation.parse("شنو قلت"))
    }

    @Test fun fullConfirmationPromptReadsEverything() {
        val p = Confirmation.promptFor(
            LocalIntent.SendMessage("أحمد", TargetApp.BOTIM, "أنا وصلت"),
            contactDisplay = "أحمد محمد",
            phone = PhoneOption("+249912345678", "جوال", true),
            e164 = "+249912345678"
        )
        org.junit.Assert.assertTrue(p.contains("أحمد محمد"))
        org.junit.Assert.assertTrue(p.contains("البوتيم"))
        org.junit.Assert.assertTrue(p.contains("أنا وصلت"))
        org.junit.Assert.assertTrue(p.contains("أيوه"))
    }
}
