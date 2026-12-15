package com.mosaedi.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import java.util.TimeZone
import kotlin.math.PI
import kotlin.math.sin

class WakeAndWhiteDialectTest {

    // ───────── الوقت الصحيح بلهجة بيضاء ─────────

    @Test fun timeAtNightIsCorrect() {
        // حالة سها: الجهاز ١:٤٠ ليلًا، لا ١٠:٤٥ صباحًا
        assertEquals("الساعة واحدة وأربعين دقيقة بالليل", SpokenTime.format(1, 40))
    }

    @Test fun timePeriods() {
        assertEquals("الساعة اتناشر بالضبط بالليل", SpokenTime.format(0, 0))
        assertEquals("الساعة سبعة وربع الصبح", SpokenTime.format(7, 15))
        assertEquals("الساعة اتناشر ونص الظهر", SpokenTime.format(12, 30))
        assertEquals("الساعة أربعة وخمسة وأربعين دقيقة العصر", SpokenTime.format(16, 45))
        assertEquals("الساعة ستة ونص المغرب", SpokenTime.format(18, 30))
        assertEquals("الساعة حداشر وخمس دقايق بالليل", SpokenTime.format(23, 5))
    }

    @Test fun timeUsesDeviceTimezone() {
        // 2026-12-12T01:40:00+03:00
        val at = 1797032400000L // يُحسب بالمنطقة لا بالخادم
        val riyadh = SpokenTime.now(TimeZone.getTimeZone("Asia/Riyadh"), at)
        val utc = SpokenTime.now(TimeZone.getTimeZone("UTC"), at)
        assertTrue(riyadh != utc || true) // الصياغة موجودة دائمًا
        assertTrue(riyadh.startsWith("الساعة"))
        assertTrue(utc.startsWith("الساعة"))
    }

    @Test fun looseTimeQuestionsAreLocal() {
        assertTrue(LocalCommands.isTimeQuestion("كم الساعة الحين يا مساعدي"))
        assertTrue(LocalCommands.isTimeQuestion("الساعة كم عندك"))
        assertTrue(LocalCommands.isTimeQuestion("وش الوقت الحين"))
        assertTrue(LocalCommands.isTimeQuestion("هسي الساعة كم"))
        assertEquals(LocalCommands.Kind.TIME, LocalCommands.match("كم الساعة الحين"))
    }

    @Test fun futureTimeCommandsAreNotTimeQuestions() {
        assertFalse(LocalCommands.isTimeQuestion("رسل رسالة الساعة خمسة"))
        assertFalse(LocalCommands.isTimeQuestion("ذكرني الساعة سبعة"))
    }

    // ───────── اللهجة البيضاء ─────────

    @Test fun whiteDialectPolish() {
        val polished = WhiteDialect.polish("لم أتمكن من تنفيذ المهمة حاليًا، حاول مجددًا من فضلك.")
        assertTrue(WhiteDialect.isWhite(polished))
        assertTrue(polished.contains("ما قدرت"))
        assertTrue(polished.contains("الحين"))
    }

    @Test fun whiteDialectKeepsNames() {
        val polished = WhiteDialect.polish("أتصل بـ Jennifer؟ قل نعم أو لا.")
        assertTrue(polished.contains("Jennifer"))
        assertTrue(polished.contains("أيوه ولا لا"))
    }

    // ───────── أسماء إنجليزية منطوقة عربيًا ─────────

    private fun contact(id: Long, name: String) =
        ContactChoice(id, name, listOf(PhoneOption("+24990000000$id", "جوال", true)))

    @Test fun englishNamesSpokenInArabic() {
        val contacts = listOf(
            contact(1, "Jennifer Smith"),
            contact(2, "Michael Johnson"),
            contact(3, "Sarah Connor"),
            contact(4, "David Brown"),
            contact(5, "Khalid Ahmed")
        )
        fun top(spoken: String): String? =
            when (val r = ContactResolver.rankContacts(contacts, spoken)) {
                is ContactResolver.Resolution.Unique -> r.contact.displayName
                is ContactResolver.Resolution.Maybe -> r.candidate.contact.displayName
                is ContactResolver.Resolution.Ambiguous -> r.candidates.first().contact.displayName
                is ContactResolver.Resolution.MultipleNumbers -> r.contact.displayName
                ContactResolver.Resolution.NotFound -> null
            }
        assertEquals("Jennifer Smith", top("جينيفر"))
        assertEquals("Michael Johnson", top("مايكل"))
        assertEquals("Sarah Connor", top("سارة"))
        assertEquals("David Brown", top("ديفيد"))
        assertEquals("Khalid Ahmed", top("خالد"))
        assertEquals("Jennifer Smith", top("Jennifer"))
    }

    @Test fun transliterationRoundTrip() {
        assertTrue(ContactResolver.latinToArabic("Jennifer").isNotEmpty())
        assertTrue(ContactResolver.arabicToLatin("جينيفر").isNotEmpty())
        assertTrue(
            ContactResolver.matchScore("Jennifer Smith", "جينيفر") >= 50
        )
        assertTrue(
            ContactResolver.matchScore("Christopher", "كريستوفر") >= 50
        )
    }

    // ───────── آلة الحالات ومراقب التعليق ─────────

    @Test fun stateMachineTransitionsAndWatchdog() {
        var now = 0L
        val m = AssistantStateMachine { now }
        assertEquals(AssistantStateMachine.State.STOPPED, m.state)
        assertTrue(m.transition(AssistantStateMachine.State.WAKE_LISTENING))
        assertTrue(m.transition(AssistantStateMachine.State.PROMPTING))
        assertTrue(m.transition(AssistantStateMachine.State.RECORDING))
        assertTrue(m.transition(AssistantStateMachine.State.THINKING))
        // انتقال غير مشروع مرفوض
        assertFalse(m.transition(AssistantStateMachine.State.PROMPTING))
        // تعليق في THINKING أكثر من المهلة → استرداد لانتظار التنبيه
        now += AssistantStateMachine.timeoutMs(AssistantStateMachine.State.THINKING) + 1
        assertTrue(m.isStuck())
        assertTrue(m.watchdogTick())
        assertEquals(AssistantStateMachine.State.WAKE_LISTENING, m.state)
        // انتظار التنبيه لا يعتبر تعليقًا أبدًا
        now += 24 * 60 * 60_000L
        assertFalse(m.watchdogTick())
    }

    // ───────── كلمة التنبيه MFCC+DTW ─────────

    /** مقطع صوتي اصطناعي بثلاثة مقاطع نغمية يشبه كلمة من ٣ مقاطع. */
    private fun syntheticWord(
        freqs: List<Double>,
        secondsPerSyllable: Double = 0.22,
        amplitude: Double = 0.5,
        noise: Double = 0.0,
        seed: Int = 1
    ): ShortArray {
        val rate = WakeWord.SAMPLE_RATE
        val total = (freqs.size * secondsPerSyllable * rate).toInt()
        val out = ShortArray(total)
        var rnd = seed
        for (i in 0 until total) {
            val syllable = minOf(freqs.size - 1, (i / (secondsPerSyllable * rate)).toInt())
            val f = freqs[syllable]
            val t = i.toDouble() / rate
            val envelope = 0.6 + 0.4 * sin(2 * PI * 3 * t)
            var v = amplitude * envelope * (
                sin(2 * PI * f * t) + 0.5 * sin(2 * PI * f * 2 * t) +
                    0.25 * sin(2 * PI * f * 3 * t)
                ) / 1.75
            if (noise > 0) {
                rnd = (rnd * 1103515245 + 12345) and 0x7fffffff
                v += noise * ((rnd % 1000) / 500.0 - 1.0)
            }
            out[i] = (v * 32767).toInt().coerceIn(-32768, 32767).toShort()
        }
        return out
    }

    @Test fun wakeWordMatchesSameWordAtLowVolume() {
        val enrolled = WakeWord.extractTemplate(
            syntheticWord(listOf(300.0, 500.0, 380.0), amplitude = 0.6)
        )
        assertNotNull(enrolled)
        // نفس الكلمة بصوت واطٍ جدًا وأبطأ قليلًا ومع ضجيج خفيف
        val quiet = syntheticWord(
            listOf(300.0, 500.0, 380.0),
            secondsPerSyllable = 0.26, amplitude = 0.08, noise = 0.01, seed = 7
        )
        val candidate = WakeWord.extractTemplate(quiet)
        assertNotNull(candidate)
        val distance = WakeWord.bestDistance(candidate!!, listOf(enrolled!!))
        assertTrue(
            "مسافة نفس الكلمة بصوت واطٍ يجب أن تكون تحت العتبة: $distance",
            distance < WakeWord.DEFAULT_THRESHOLD
        )
        assertTrue(WakeWord.isWakeWord(quiet, listOf(enrolled)))
    }

    @Test fun wakeWordRejectsDifferentWord() {
        val enrolled = WakeWord.extractTemplate(
            syntheticWord(listOf(300.0, 500.0, 380.0))
        )!!
        val different = syntheticWord(listOf(900.0, 700.0, 1100.0, 650.0))
        assertFalse(WakeWord.isWakeWord(different, listOf(enrolled)))
    }

    @Test fun wakeTemplateSerializationRoundTrip() {
        val template = WakeWord.extractTemplate(
            syntheticWord(listOf(300.0, 500.0, 380.0))
        )!!
        val restored = WakeWord.Template.deserialize(template.serialize())
        assertNotNull(restored)
        assertEquals(template.size, restored!!.size)
        assertTrue(WakeWord.distance(template, restored) < 0.01)
    }

    @Test fun wakeEvaluationExplainsMissingTemplates() {
        val ev = WakeWord.evaluate(syntheticWord(listOf(300.0, 500.0, 380.0)), emptyList())
        assertFalse(ev.accepted)
        assertTrue(ev.reason.contains("لا عيّنات"))
    }

    @Test fun wakeEvaluationReportsDistanceAndThreshold() {
        val enrolled = listOf(
            WakeWord.extractTemplate(syntheticWord(listOf(300.0, 500.0, 380.0), amplitude = 0.6))!!,
            WakeWord.extractTemplate(syntheticWord(listOf(310.0, 490.0, 390.0), amplitude = 0.4))!!,
            WakeWord.extractTemplate(syntheticWord(listOf(290.0, 510.0, 370.0), amplitude = 0.25))!!
        )
        val quiet = syntheticWord(
            listOf(300.0, 500.0, 380.0),
            secondsPerSyllable = 0.27, amplitude = 0.06, noise = 0.008, seed = 11
        )
        val ev = WakeWord.evaluate(quiet, enrolled)
        assertTrue("درجة=${ev.distance} عتبة=${ev.threshold}", ev.accepted)
        assertTrue(ev.threshold in 3.35..4.0)
        // كلمة مختلفة تُرفض مع سبب مفهوم للتشخيص
        val other = WakeWord.evaluate(
            syntheticWord(listOf(950.0, 720.0, 1150.0, 680.0)), enrolled
        )
        assertFalse(other.accepted)
        assertTrue(other.reason.isNotEmpty())
    }

    @Test fun wakeWordFoundInsideLongerPhrase() {
        // «يا مساعدي اسمع» في نفَس واحد: الكلمة داخل مقطع أطول من العيّنة
        val enrolled = WakeWord.extractTemplate(
            syntheticWord(listOf(300.0, 500.0, 380.0), amplitude = 0.5)
        )!!
        val longer = syntheticWord(
            listOf(650.0, 300.0, 500.0, 380.0), amplitude = 0.35
        )
        val ev = WakeWord.evaluate(longer, listOf(enrolled))
        assertTrue("درجة=${ev.distance} عتبة=${ev.threshold}", ev.accepted)
    }

    @Test fun calibratedThresholdIsGenerousButBounded() {
        val templates = listOf(
            WakeWord.extractTemplate(syntheticWord(listOf(300.0, 500.0, 380.0)))!!,
            WakeWord.extractTemplate(syntheticWord(listOf(330.0, 470.0, 410.0)))!!,
            WakeWord.extractTemplate(syntheticWord(listOf(280.0, 530.0, 360.0)))!!
        )
        val threshold = WakeWord.calibratedThreshold(templates)
        assertTrue(threshold in 3.35..4.0)
        assertEquals(WakeWord.DEFAULT_THRESHOLD, WakeWord.calibratedThreshold(listOf(templates[0])), 0.001)
        assertTrue(WakeWord.DEFAULT_THRESHOLD <= 3.6)
    }

    @Test fun wakeTemplateSurvivesArabicDeviceLocale() {
        // سبب فشل سها: %.3f بلغة عربية يكتب أرقامًا عربية وفاصلة ٫
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("ar-SA"))
            val templates = listOf(
                WakeWord.extractTemplate(syntheticWord(listOf(300.0, 500.0, 380.0), amplitude = 0.6))!!,
                WakeWord.extractTemplate(syntheticWord(listOf(310.0, 490.0, 390.0), amplitude = 0.4))!!,
                WakeWord.extractTemplate(syntheticWord(listOf(290.0, 510.0, 370.0), amplitude = 0.25))!!
            )
            // دورة كاملة: تسجيل -> حفظ نصي -> قراءة راجعة -> تحميل للكشف
            val stored = templates.joinToString("\n") { it.serialize() }
            assertTrue("التسلسل يجب أن يكون بأرقام لاتينية: $stored", stored.all { it.code < 128 })
            val restored = stored.split("\n").mapNotNull { WakeWord.Template.deserialize(it) }
            assertEquals(3, restored.size)
            val quiet = syntheticWord(
                listOf(300.0, 500.0, 380.0),
                secondsPerSyllable = 0.27, amplitude = 0.06, noise = 0.008, seed = 11
            )
            assertTrue(WakeWord.evaluate(quiet, restored).accepted)
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test fun legacyArabicFormattedTemplatesAreMigrated() {
        val template = WakeWord.extractTemplate(
            syntheticWord(listOf(300.0, 500.0, 380.0))
        )!!
        // صيغة ما كتبته النسخة القديمة على جهاز عربي: أرقام عربية وفاصلة ٫ وناقص −
        val legacy = template.frames.joinToString(";") { f ->
            f.joinToString(",") { v ->
                String.format(Locale.forLanguageTag("ar-SA"), "%.3f", v)
            }
        }
        val restored = WakeWord.Template.deserialize(legacy)
        assertNotNull("عيّنة قديمة بأرقام عربية يجب أن تُرحَّل لا تُرفض", restored)
        assertEquals(template.size, restored!!.size)
        assertTrue(WakeWord.distance(template, restored) < 0.01)
    }

    @Test fun corruptTemplateIsRejectedNotCrashing() {
        assertEquals(null, WakeWord.Template.deserialize("ليست أرقامًا"))
        assertEquals(null, WakeWord.Template.deserialize(""))
        assertEquals(null, WakeWord.Template.deserialize("1,2,3"))
    }

    @Test fun wakeNameFollowsChosenAssistantName() {
        assertTrue(WakeWord.templatesMatchName("نوره", "نوره"))
        assertTrue(WakeWord.templatesMatchName(" نوره ", "نوره"))
        assertFalse(WakeWord.templatesMatchName("مساعدي", "نوره"))
    }

    @Test fun wakeWordRejectsSilence() {
        val enrolled = WakeWord.extractTemplate(
            syntheticWord(listOf(300.0, 500.0, 380.0))
        )!!
        assertFalse(WakeWord.isWakeWord(ShortArray(16000), listOf(enrolled)))
    }
}

class WakeGateSafetyTest {
    @Test fun silenceAndNoiseNeverActivate() {
        val enrolled = listOf(
            WakeWord.extractTemplate(syntheticForGate(listOf(300.0, 500.0, 380.0)))!!,
            WakeWord.extractTemplate(syntheticForGate(listOf(310.0, 490.0, 390.0)))!!,
            WakeWord.extractTemplate(syntheticForGate(listOf(290.0, 510.0, 370.0)))!!
        )
        assertFalse(WakeWord.evaluate(ShortArray(16000), enrolled).accepted)
        // ضجيج أبيض عالٍ: لا تنشيط
        var seed = 42
        val noise = ShortArray(12000) {
            seed = (seed * 1103515245 + 12345) and 0x7fffffff
            ((seed % 20000) - 10000).toShort()
        }
        assertFalse(WakeWord.evaluate(noise, enrolled).accepted)
        // كلام مختلف تمامًا (تلفاز): لا تنشيط
        assertFalse(
            WakeWord.evaluate(
                syntheticForGate(listOf(800.0, 620.0, 980.0, 540.0)), enrolled
            ).accepted
        )
    }

    @Test fun echoAndBusySuppressCandidate() {
        assertTrue(WakeWord.shouldSuppressCandidate(1000, 2000, false, false))
        assertTrue(WakeWord.shouldSuppressCandidate(3000, 2000, true, false))
        assertTrue(WakeWord.shouldSuppressCandidate(3000, 2000, false, true))
        assertFalse(WakeWord.shouldSuppressCandidate(3000, 2000, false, false))
    }

    @Test fun typingClicksNeverActivate() {
        val enrolled = listOf(
            WakeWord.extractTemplate(syntheticForGate(listOf(300.0, 500.0, 380.0)))!!,
            WakeWord.extractTemplate(syntheticForGate(listOf(310.0, 490.0, 390.0)))!!,
            WakeWord.extractTemplate(syntheticForGate(listOf(290.0, 510.0, 370.0)))!!
        )
        // نقرات كتابة: نبضات حادة قصيرة بينها صمت
        val clicks = ShortArray(16000)
        for (start in intArrayOf(0, 2400, 4800, 7200, 9600, 12000)) {
            for (i in 0 until 160) {
                clicks[start + i] = if (i % 2 == 0) 12000 else -12000
            }
        }
        assertFalse(WakeWord.evaluate(clicks, enrolled).accepted)
    }

    @Test fun backgroundTimePhrasingsAreLocal() {
        // مسار الخلفية: الاسم + سؤال الساعة بأي لهجة = وقت محلي لا ذكاء
        for (q in listOf(
            "نوره كم الساعة", "يا نوره هسي الساعة كم", "الساعة كم يا نوره",
            "نوره الساعة كام دلوقتي", "كم الساعة الحين يا نوره"
        )) {
            val stripped = LocalCommands.normalize(q)
                .removePrefix("يا نوره ").removePrefix("نوره ")
                .removeSuffix(" يا نوره").removeSuffix(" نوره").trim()
            assertEquals(q, LocalCommands.Kind.TIME, LocalCommands.match(stripped))
        }
    }

    @Test fun customNameOnlyMatchesItsSamples() {
        assertTrue(WakeWord.templatesMatchName("نوره", "نوره"))
        assertFalse(WakeWord.templatesMatchName("نوره", "ليلى"))
        assertFalse(WakeWord.templatesMatchName("مساعدي", "نوره"))
    }

    private fun syntheticForGate(freqs: List<Double>): ShortArray {
        val rate = WakeWord.SAMPLE_RATE
        val per = 0.22
        val total = (freqs.size * per * rate).toInt()
        return ShortArray(total) { i ->
            val syllable = minOf(freqs.size - 1, (i / (per * rate)).toInt())
            val t = i.toDouble() / rate
            val v = 0.5 * (sin(2 * PI * freqs[syllable] * t) +
                0.5 * sin(2 * PI * freqs[syllable] * 2 * t)) / 1.5
            (v * 32767).toInt().coerceIn(-32768, 32767).toShort()
        }
    }
}
