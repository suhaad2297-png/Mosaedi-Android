package com.mosaedi.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SherpaWakeEngineTest {
    @Test fun transliteratesCustomArabicName() {
        assertEquals("NOORA", SherpaWakeEngine.transliterate("نوره"))
        assertTrue(SherpaWakeEngine.transliterate("مساعدي").startsWith("MS"))
        assertTrue(SherpaWakeEngine.variants("نوره").contains("NORAH"))
        assertTrue(SherpaWakeEngine.variants("نوره").contains("YANOAH"))
    }

    @Test fun tokenizesWithModelVocabulary() {
        val tokens = setOf("▁NO", "RA", "N", "O", "A", "▁YA", "▁N")
        val line = SherpaWakeEngine.tokenize("NOORA", tokens)
        assertNotNull(line)
        assertTrue(line!!.startsWith("▁NO"))
        val text = SherpaWakeEngine.keywordsText("نوره", tokens)
        assertTrue(text.contains("@NOORA"))
        assertTrue(text.contains("#${SherpaWakeEngine.THRESHOLD}"))
    }

    @Test fun arabicNameVariantsIncludeHowEnglishModelHearsIt() {
        // قياس محلي: النموذج الإنجليزي يسمع «نوره» NOAH لا NORA فقط
        val v = SherpaWakeEngine.variants("نوره")
        assertTrue(v.contains("NOAH"))
        assertTrue(v.contains("NORAH"))
        assertTrue(v.contains("YANOAH"))
        assertTrue("NORA" !in v)
        assertTrue(v.size <= 4)
    }

    @Test fun strictVariantsExcludeBroadFalseActivationForms() {
        val v = SherpaWakeEngine.strictVariants("نوره")
        assertEquals(listOf("NOAH", "NORAH", "NOORA", "YANOAH"), v)
        // الصيغ الواسعة القريبة من كلام عادي لا تدخل التأكيد
        assertTrue("NOORAH" !in v && "NOURA" !in v && "YANOORA" !in v && "NORA" !in v)
        assertEquals(0.10f, SherpaWakeEngine.THRESHOLD)
    }

    @Test fun wakeVariantsExcludeBroadOrdinarySpeechForms() {
        // صيغ واسعة مثل NAH/NOOAH كانت تلتقط كلامًا عاديًا فتنشّط وحده
        val v = SherpaWakeEngine.variants("نوره")
        assertTrue(v.size <= 4)
        assertTrue("NAH" !in v && "NOOAH" !in v && "NOUAH" !in v)
        assertEquals(v, SherpaWakeEngine.strictVariants("نوره"))
    }

    @Test fun strictVariantsFollowCustomBlindChosenName() {
        val v = SherpaWakeEngine.strictVariants("سالم")
        assertTrue(v.isNotEmpty() && v.size <= 4)
        assertTrue(v.all { it.length >= 3 })
    }

    @Test fun audioStatsDistinguishSilenceFromSpeech() {
        val (peak0, rms0, voiced0) = SherpaWakeEngine.audioStats(ShortArray(16000))
        assertEquals(0, peak0); assertEquals(0.0, rms0, 0.001); assertEquals(0.0, voiced0, 0.001)
        val loud = ShortArray(16000) { if (it % 2 == 0) 8000 else -8000 }
        val (peak, rms, voiced) = SherpaWakeEngine.audioStats(loud)
        assertEquals(8000, peak); assertTrue(rms > 7000); assertTrue(voiced > 0.9)
    }

    @Test fun silenceAndNoiseAreNotWakeWordsByGate() {
        // بوابة الوضوح قبل الخادم تبقى: صمت/ضجيج لا يتحول لأمر مختلق
        assertTrue(WakeWord.evaluate(ShortArray(16000), emptyList()).accepted.not())
    }
}
