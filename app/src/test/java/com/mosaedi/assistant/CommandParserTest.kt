package com.mosaedi.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CommandParserTest {
    @Test fun simpleCall() {
        val a = CommandParser.parseCall("اتصل بأحمد")
        assertEquals("call", a?.type)
        assertEquals("أحمد", a?.contact)
    }

    @Test fun callWithOn() {
        val a = CommandParser.parseCall("اتصل على أمي")
        assertEquals("call", a?.type)
        assertEquals("أمي", a?.contact)
    }

    @Test fun whatsappCall() {
        val a = CommandParser.parseCall("اتصل بخالد عبر واتساب")
        assertEquals("whatsapp_call", a?.type)
        assertEquals("خالد", a?.contact)
    }

    @Test fun notACall() {
        assertNull(CommandParser.parseCall("كم الساعة"))
        assertNull(CommandParser.parseCall("اتصل"))
    }

    @Test fun playMusic() {
        val a = CommandParser.parsePlay("شغل لي أغنية لأم كلثوم")
        assertEquals("play_media", a?.type)
        assertEquals("لأم كلثوم", a?.text)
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


class SudaneseIntentTest {
    @Test fun sudaneseCallPhrases() {
        assertEquals(
            LocalIntent.Call("فلان", null),
            CommandParser.parseIntent("دق لي على فلان")
        )
        assertEquals(LocalIntent.Call(null, null), CommandParser.parseIntent("دق ليهو"))
        assertEquals(LocalIntent.Call("أحمد", null), CommandParser.parseIntent("اضرب لي لأحمد"))
        assertEquals(LocalIntent.Call("خالد", null), CommandParser.parseIntent("كلّم خالد"))
        assertEquals(LocalIntent.Call("أمي", TargetApp.BOTIM), CommandParser.parseIntent("دق لي على أمي بوتيم"))
        assertEquals(LocalIntent.Call("أحمد", TargetApp.WHATSAPP), CommandParser.parseIntent("دق لأحمد واتس"))
        assertEquals(LocalIntent.Call("سارة", TargetApp.IMO), CommandParser.parseIntent("كلم سارة ايمو"))
    }

    @Test fun saudiAndEgyptianCallPhrases() {
        assertEquals(LocalIntent.Call("فهد", null), CommandParser.parseIntent("اتصل على فهد"))
        assertEquals(LocalIntent.Call("محمود", null), CommandParser.parseIntent("رن على محمود"))
        assertEquals(LocalIntent.Call("منى", TargetApp.WHATSAPP), CommandParser.parseIntent("كلم منى واتساب"))
    }

    @Test fun timePhrases() {
        assertEquals(LocalIntent.AskTime, CommandParser.parseIntent("هسي الساعة كم؟"))
        assertEquals(LocalIntent.AskTime, CommandParser.parseIntent("الساعة كم هسي"))
        assertEquals(LocalIntent.AskTime, CommandParser.parseIntent("دلوقتي الساعة كام"))
        assertEquals(LocalIntent.AskTime, CommandParser.parseIntent("كم الساعة الحين"))
    }

    @Test fun openAppPhrasesKeepTargetApp() {
        assertEquals(LocalIntent.OpenApp(TargetApp.BOTIM), CommandParser.parseIntent("افتح لي البوتيم"))
        assertEquals(LocalIntent.OpenApp(TargetApp.WHATSAPP), CommandParser.parseIntent("افتح الواتس"))
        assertEquals(LocalIntent.OpenApp(TargetApp.IMO), CommandParser.parseIntent("افتح لي الايمو"))
        assertEquals(LocalIntent.OpenApp(TargetApp.YOUTUBE), CommandParser.parseIntent("افتح يوتيوب"))
        assertEquals("botim", CommandParser.parseOpenApp("افتح لي البوتيم")?.app)
    }

    @Test fun messagePhrases() {
        assertEquals(
            LocalIntent.SendMessage("فلان", TargetApp.WHATSAPP, null),
            CommandParser.parseIntent("رسل رسالة لفلان واتس")
        )
        assertEquals(
            LocalIntent.SendMessage("أحمد", TargetApp.BOTIM, "أنا وصلت"),
            CommandParser.parseIntent("ودي رسالة لأحمد بوتيم قول ليهو أنا وصلت")
        )
        assertEquals(
            LocalIntent.SendMessage("سارة", TargetApp.IMO, "كيفك"),
            CommandParser.parseIntent("رسل لسارة ايمو كيفك")
        )
        assertEquals(
            LocalIntent.SendMessage("محمود", null, "أنا جاي"),
            CommandParser.parseIntent("ابعت لمحمود أنا جاي")
        )
        assertEquals(LocalIntent.SendMessage(null, null, null), CommandParser.parseIntent("رسل ليهو"))
        // التطبيق المذكور لا يتحول لغيره في التحويل القديم
        assertEquals("botim_message", CommandParser.parseMessage("رسل رسالة لأحمد بوتيم")?.type)
        assertEquals("imo_call", CommandParser.parseCall("دق لي على أحمد ايمو")?.type)
    }

    @Test fun playPhrases() {
        val surah = CommandParser.parseIntent("شغّل لي سورة الكهف") as LocalIntent.PlayMedia
        assertEquals(MediaKind.SURAH, surah.kind)
        assertEquals("سورة الكهف", surah.query)
        val song = CommandParser.parseIntent("شغل أغنية لأم كلثوم") as LocalIntent.PlayMedia
        assertEquals(MediaKind.SONG, song.kind)
        assertTrue(song.query.contains("كلثوم"))
    }

    @Test fun playSttErrorsFromRealTest() {
        // ما سمعه التطبيق فعلًا في اختبار سها
        val intent = CommandParser.parseIntent(
            "شغف الأغنية برج الحوت العمر دياب وسويت خطي للإعلان"
        ) as LocalIntent.PlayMedia
        assertEquals(MediaKind.SONG, intent.kind)
        assertEquals("برج الحوت عمرو دياب", intent.query)
        assertEquals(
            "برج الحوت عمرو دياب",
            CommandParser.correctMediaQuery("برج الحوت العمر دياب وسوي تخطي للإعلان")
        )
    }

    @Test fun barePlayRequest() {
        assertTrue(CommandParser.isBarePlayRequest("شغل الأغنية"))
        assertTrue(CommandParser.isBarePlayRequest("شغف الاغنية"))
        assertTrue(CommandParser.isBarePlayRequest("شغل المقطع"))
        assertEquals(false, CommandParser.isBarePlayRequest("شغل أغنية برج الحوت"))
        assertEquals(false, CommandParser.isBarePlayRequest("افتح الواتس"))
    }

    @Test fun notificationPhrases() {
        assertEquals(LocalIntent.ReadNotifications(null), CommandParser.parseIntent("منو رسل لي؟"))
        assertEquals(LocalIntent.ReadNotifications(null), CommandParser.parseIntent("شنو الجديد؟"))
        assertEquals(
            LocalIntent.ReadNotifications(TargetApp.WHATSAPP),
            CommandParser.parseIntent("منو رسل لي في الواتس")
        )
        assertEquals(LocalIntent.ReadNotifications(null), CommandParser.parseIntent("مين بعت لي"))
        assertEquals(LocalIntent.ReadNotifications(null), CommandParser.parseIntent("وش الجديد"))
    }

    @Test fun negatedAndUnrelatedAreNotIntents() {
        assertNull(CommandParser.parseIntent("ما داير اتصل بأحمد"))
        assertNull(CommandParser.parseIntent("لا ترسل رسالة لأحمد"))
        assertNull(CommandParser.parseIntent("ما هي عاصمة السودان"))
        // نص رسالة فيه «شنو الجديد» لا يُخطف كإشعارات
        val msg = CommandParser.parseIntent("رسل لأحمد واتس قول ليهو شنو الجديد")
        assertTrue(msg is LocalIntent.SendMessage)
        assertEquals("شنو الجديد", (msg as LocalIntent.SendMessage).text)
    }
}

class CrossScriptNameTest {
    @Test fun latinContactArabicSpoken() {
        assertTrue(ContactResolver.matchScore("Mohamed", "محمد") >= 90)
        assertTrue(ContactResolver.matchScore("Mohammed Ali", "محمد علي") >= 90)
        assertTrue(ContactResolver.matchScore("Ahmed", "أحمد") >= 90)
        assertTrue(ContactResolver.matchScore("Sarah", "سارة") >= 90)
        assertTrue(ContactResolver.matchScore("John", "جون") >= 90)
    }

    @Test fun arabicContactLatinSpoken() {
        assertTrue(ContactResolver.matchScore("محمد", "Mohamed") >= 90)
        assertTrue(ContactResolver.matchScore("أحمد", "Ahmed") >= 90)
        assertTrue(ContactResolver.matchScore("سارة", "Sarah") >= 90)
        assertTrue(ContactResolver.matchScore("جون", "John") >= 90)
        assertTrue(ContactResolver.matchScore("مايكل", "Michael") >= 90)
        assertTrue(ContactResolver.matchScore("Michael", "مايكل") >= 90)
    }

    @Test fun kunyaAndTitles() {
        assertTrue(ContactResolver.matchScore("أبو أحمد", "ابو احمد") >= 90)
        assertTrue(ContactResolver.matchScore("الحاج محمد", "حاج محمد") >= 70)
        assertTrue(ContactResolver.matchScore("عبد الله", "عبدالله") >= 90)
        assertTrue(ContactResolver.matchScore("Abdullah", "عبد الله") >= 70)
    }
}
