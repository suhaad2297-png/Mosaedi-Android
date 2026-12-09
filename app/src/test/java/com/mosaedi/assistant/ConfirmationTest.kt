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
