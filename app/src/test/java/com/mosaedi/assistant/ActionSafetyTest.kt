package com.mosaedi.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** اختبارات نقية لمطابقة العناوين وأمان إمكانية الوصول واختيار YouTube والإشعارات. */
class ActionSafetyTest {

    // ── عنوان المحادثة: عربي ولاتيني ──

    @Test
    fun titleMatchesArabicAndLatinNames() {
        assertTrue(TitleMatching.titleMatches("أحمد محمد", listOf("أحمد محمد")))
        assertTrue(TitleMatching.titleMatches("Ahmed Mohamed", listOf("أحمد محمد")))
        assertTrue(TitleMatching.titleMatches("أحمد محمد", listOf("Ahmed Mohamed")))
        assertTrue(TitleMatching.titleMatches("Noura", listOf("نورة")))
        assertFalse(TitleMatching.titleMatches("خالد عمر", listOf("أحمد محمد")))
        assertFalse(TitleMatching.titleMatches("Ahmed Omar", listOf("خالد محمد")))
    }

    @Test
    fun titleMatchesPhoneNumber() {
        assertTrue(TitleMatching.titleMatches("+966 55 123 4567", listOf("أحمد"), "0551234567"))
        assertFalse(TitleMatching.titleMatches("+966 55 999 8888", listOf("أحمد"), "0551234567"))
    }

    @Test
    fun nameStrengthDistinguishesExactFromPrefix() {
        assertEquals(2, TitleMatching.nameMatchStrength("Ahmed Mohamed", "أحمد محمد"))
        assertEquals(1, TitleMatching.nameMatchStrength("Ahmed", "أحمد محمد"))
        assertEquals(0, TitleMatching.nameMatchStrength("Khaled", "أحمد محمد"))
    }

    @Test
    fun fieldTextMustMatchExactly() {
        assertTrue(TitleMatching.textMatches(" السلام عليكم ", "السلام عليكم"))
        assertFalse(TitleMatching.textMatches("السلام", "السلام عليكم"))
        assertFalse(TitleMatching.textMatches("اكتب رسالة", "السلام عليكم"))
        assertTrue(TitleMatching.isHintOrEmpty("اكتب رسالة"))
        assertTrue(TitleMatching.isHintOrEmpty(""))
        assertFalse(TitleMatching.isHintOrEmpty("السلام عليكم"))
    }

    // ── YouTube: مطابقة عنوان لا أول نتيجة، وتجنب الإعلان ──

    @Test
    fun youtubePicksMatchingResultNotFirstOrAd() {
        val candidates = listOf(
            YoutubePick.Candidate("إعلان: سورة الكهف تطبيق جديد", isAd = true, top = 300),
            YoutubePick.Candidate("أغنية مشهورة", isAd = false, top = 600),
            YoutubePick.Candidate("سورة الكهف كاملة بصوت هادئ", isAd = false, top = 900)
        )
        assertEquals(2, YoutubePick.pickIndex("سورة الكهف", candidates))
    }

    @Test
    fun youtubeRejectsAdLabelledByText() {
        val candidates = listOf(
            YoutubePick.Candidate("سورة الكهف - Sponsored", isAd = false, top = 300),
            YoutubePick.Candidate("سورة الكهف كاملة", isAd = false, top = 600)
        )
        assertEquals(1, YoutubePick.pickIndex("سورة الكهف", candidates))
    }

    @Test
    fun youtubeReturnsNoneWhenNoTitleMatches() {
        val candidates = listOf(
            YoutubePick.Candidate("أغنية مشهورة", isAd = false, top = 300),
            YoutubePick.Candidate("نشرة الأخبار", isAd = false, top = 600)
        )
        assertEquals(-1, YoutubePick.pickIndex("سورة الكهف", candidates))
    }

    @Test
    fun youtubeScreenshotScenarioAdSuggestionWrongSongThenMatch() {
        // محاكاة لقطة اختبار حقيقي: بحث «برج الحوت العمر دياب»
        val candidates = listOf(
            YoutubePick.Candidate("هل تقصد: برج الحوت لعمرو دياب", isAd = false, top = 260),
            YoutubePick.Candidate(
                "الاغنيه دي محدش سمعها والا وبكي من قلبه بجد | Othman · إعلان | 3:12",
                isAd = true, top = 420
            ),
            YoutubePick.Candidate(
                "عمرو دياب - يا أجمل عيون (كلمات) | Sony Music Middle East | 3:42",
                isAd = false, top = 1250
            ),
            YoutubePick.Candidate(
                "برج الحوت - عمرو دياب | Amr Diab | 4:10",
                isAd = false, top = 2050
            )
        )
        // «العمر» خطأ تعرف عن «عمرو»؛ النتيجة الصحيحة أسفل، لا الإعلان ولا الاقتراح
        assertEquals(3, YoutubePick.pickIndex("برج الحوت العمر دياب", candidates))
        // أغنية أخرى للفنان نفسه وحدها ليست مطابقة لاسم الأغنية المطلوبة
        assertEquals(-1, YoutubePick.pickIndex("برج الحوت العمر دياب", candidates.take(3)))
    }

    @Test
    fun youtubeFuzzyTokenMatchesSttErrors() {
        assertTrue(TitleMatching.queryMatches("برج الحوت العمر دياب", "برج الحوت - عمرو دياب"))
        assertTrue(TitleMatching.tokenMatchScore("العمر", "عمرو") > 0.0)
        assertTrue(TitleMatching.tokenMatchScore("شغف", "شغل") > 0.0)
        assertEquals(0.0, TitleMatching.tokenMatchScore("الحوت", "عيون"), 0.001)
    }

    // ── أمان إمكانية الوصول ──

    @Test
    fun blockedPackagesAndOtpAndDangerousLabels() {
        assertTrue(A11ySafety.isBlockedPackage("com.example.bankapp"))
        assertTrue(A11ySafety.isBlockedPackage("com.google.android.apps.walletnfcrel"))
        assertTrue(A11ySafety.isBlockedPackage("com.google.android.apps.authenticator2"))
        assertFalse(A11ySafety.isBlockedPackage("com.whatsapp"))
        assertFalse(A11ySafety.isBlockedPackage("im.thebot.messenger"))

        assertTrue(A11ySafety.containsOtpCue("رمز التحقق الخاص بك هو 123456"))
        assertTrue(A11ySafety.containsOtpCue("Your verification code is 123456"))
        assertFalse(A11ySafety.containsOtpCue("السلام عليكم، كيف حالك؟"))

        assertTrue(A11ySafety.isDangerousLabel("تأكيد الدفع"))
        assertTrue(A11ySafety.isDangerousLabel("تحويل"))
        assertTrue(A11ySafety.isDangerousLabel("حذف الحساب"))
        assertTrue(A11ySafety.isDangerousLabel("موافق"))
        assertFalse(A11ySafety.isDangerousLabel("إرسال"))
        assertFalse(A11ySafety.isDangerousLabel("اتصال صوتي"))
    }

    @Test
    fun sensitiveScreenDetection() {
        assertTrue(A11ySafety.isSensitiveScreen("com.android.systemui", emptyList(), false))
        assertTrue(A11ySafety.isSensitiveScreen("com.whatsapp", listOf("رمز التحقق"), false))
        assertTrue(A11ySafety.isSensitiveScreen("com.whatsapp", emptyList(), true))
        assertFalse(A11ySafety.isSensitiveScreen("com.whatsapp", listOf("أحمد", "السلام"), false))
    }

    // ── سياسة الإشعارات ──

    @Test
    fun notificationPolicyAllowlistAndAskFirst() {
        assertEquals(
            NotificationPolicy.Decision.ASK_FIRST,
            NotificationPolicy.decide("com.whatsapp", "أحمد", "السلام عليكم")
        )
        assertEquals(
            NotificationPolicy.Decision.READ_DIRECTLY,
            NotificationPolicy.decide("com.imo.android.imoim", "أحمد", "سلام", readContentDirectly = true)
        )
        assertEquals(
            NotificationPolicy.Decision.ASK_FIRST,
            NotificationPolicy.decide("im.thebot.messenger", "Ahmed", "hello")
        )
    }

    @Test
    fun notificationPolicyDropsSmsMailBanksAndOtp() {
        assertEquals(
            NotificationPolicy.Decision.DROP,
            NotificationPolicy.decide("com.google.android.apps.messaging", "0555", "رسالة")
        )
        assertEquals(
            NotificationPolicy.Decision.DROP,
            NotificationPolicy.decide("com.google.android.gm", "بريد", "محتوى")
        )
        assertEquals(
            NotificationPolicy.Decision.DROP,
            NotificationPolicy.decide("com.example.bank", "البنك", "تم الخصم")
        )
        assertEquals(
            NotificationPolicy.Decision.DROP,
            NotificationPolicy.decide("com.whatsapp", "أحمد", "رمز التحقق 123456")
        )
        assertEquals(
            NotificationPolicy.Decision.DROP,
            NotificationPolicy.decide(
                "com.whatsapp", "أحمد", "سلام",
                allowedApps = setOf(MessengerApp.IMO)
            )
        )
        assertEquals(
            NotificationPolicy.Decision.DROP,
            NotificationPolicy.decide("com.whatsapp", "أحمد", "سلام", announceEnabled = false)
        )
    }
}
