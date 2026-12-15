package com.mosaedi.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sin

class WakeVerifyTest {
    @Test fun acceptsRegisteredNameAndKnownWhisperErrors() {
        for (t in listOf("نوره", "نورة", "يا نوره", "يانوره", "نوره كم الساعة",
            "يا نوره اسمع", "نور", "نورا", "نوري", "Noora", "Norah")) {
            assertTrue("$t يجب أن يُقبل", WakeVerify.matchesName(t, "نوره").accepted)
        }
    }

    @Test fun rejectsOrdinarySpeechNearSound() {
        for (t in listOf("منورة", "نور الشمس", "النور طافي", "نهر", "نونا",
            "قالت نوره أمس إنها ستأتي غدًا صباحًا", "اشتركوا في القناة",
            "افتح الباب يا سالم", "")) {
            assertFalse("$t يجب أن يُرفض بصمت", WakeVerify.matchesName(t, "نوره").accepted)
        }
    }

    @Test fun customBlindChosenName() {
        assertTrue(WakeVerify.matchesName("سالم", "سالم").accepted)
        assertTrue(WakeVerify.matchesName("يا سالم كم الساعة", "سالم").accepted)
        assertFalse(WakeVerify.matchesName("سلام", "سالم").accepted)
        assertTrue(WakeVerify.matchesName("مساعدي", "مساعدي").accepted)
        assertTrue(WakeVerify.matchesName("مساعد", "مساعدي").accepted)
        assertFalse(WakeVerify.matchesName("نوره", "سالم").accepted)
    }

    @Test fun skeletonForLongNamesOnly() {
        assertEquals("نر", WakeVerify.skeleton("نوره"))
        assertEquals(WakeVerify.skeleton("مساعدي"), WakeVerify.skeleton("مساعد"))
    }

    @Test fun localGateRejectsSilenceClicksNoiseWithoutSending() {
        assertFalse(WakeVerify.localGate(ShortArray(16000)).pass)
        // نقر كتابة: نبضات حادة متقطعة بينها صمت
        val clicks = ShortArray(16000)
        for (start in 0 until 16000 step 2000) {
            for (i in 0 until 40) clicks[start + i] = if (i % 2 == 0) 20000 else -20000
        }
        assertFalse(WakeVerify.localGate(clicks).pass)
        // ضوضاء عالية التردد متناوبة كل عيّنة
        val noise = ShortArray(16000) { if (it % 2 == 0) 6000 else -6000 }
        assertFalse(WakeVerify.localGate(noise).pass)
    }

    @Test fun localGatePassesQuietSpeechLikeTone() {
        // صوت واطٍ مستمر بتردد كلامي لا يُرفض محليًا؛ الحكم لمطابقة النص
        val quiet = ShortArray(16000) { (sin(it * 2 * Math.PI * 180 / 16000) * 500).toInt().toShort() }
        assertTrue(WakeVerify.localGate(quiet).pass)
    }

    @Test fun ringBufferKeepsNameBeforeAndAfterCandidate() {
        val ring = WakeVerify.RingBuffer(10)
        ring.add(shortArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12))
        assertEquals(listOf<Short>(8, 9, 10, 11, 12), ring.snapshot(5).toList())
        assertEquals(10, ring.snapshot(99).size)
        ring.clear()
        assertEquals(0, ring.snapshot(5).size)
    }

    @Test fun wavRoundTrip() {
        val pcm = ShortArray(8000) { (it % 2000 - 1000).toShort() }
        val wav = WakeVerify.wavFromPcm(pcm)
        assertEquals(44 + pcm.size * 2, wav.size)
        val back = WakeWord.pcmFromWav(wav)
        assertTrue(back != null && back.contentEquals(pcm))
    }

    @Test fun listenGateAllowsOnlyConfirmedManualFollowUp() {
        val now = 100_000L
        assertTrue(WakeVerify.listenAllowed(WakeVerify.ListenReason.WAKE_CONFIRMED, now, 0))
        assertTrue(WakeVerify.listenAllowed(WakeVerify.ListenReason.MANUAL, now, 0))
        assertTrue(WakeVerify.listenAllowed(
            WakeVerify.ListenReason.FOLLOW_UP, now, now + WakeVerify.FOLLOW_UP_WINDOW_MS))
        assertFalse(WakeVerify.listenAllowed(WakeVerify.ListenReason.FOLLOW_UP, now + 7_000, now + 6_000))
        assertFalse(WakeVerify.listenAllowed(null, now, now + 6_000))
        assertEquals(20_000L, WakeVerify.COMMAND_MAX_MS)
    }

    @Test fun throttleIntervalsAndCooldownWithoutStoppingWake() {
        val t = WakeVerify.CandidateThrottle()
        assertTrue(t.shouldVerify(10_000))
        assertFalse(t.shouldVerify(11_000))          // فاصل أدنى
        assertTrue(t.shouldVerify(13_000))
        repeat(WakeVerify.MAX_CONSECUTIVE_REJECTS) { t.onRejected(13_000) }
        assertTrue(t.inCooldown(14_000))
        assertFalse(t.shouldVerify(20_000))          // تهدئة قصيرة
        assertTrue(t.shouldVerify(13_000 + WakeVerify.COOLDOWN_MS + 3_000))
        t.onAccepted()
        assertFalse(t.inCooldown(99_000))
    }
}

class SpeechSegmentCandidateTest {
    private fun feed(d: WakeVerify.SpeechSegmentCandidate, chunks: Int, rms: Double, peak: Int): Int {
        var out = 0
        repeat(chunks) { val r = d.feed(rms, peak); if (r > 0) out = r }
        return out
    }
    @Test fun quietNameAfterSilenceCandidatesWithoutSherpa() {
        val d = WakeVerify.SpeechSegmentCandidate()
        assertEquals(0, feed(d, 50, 20.0, 80))
        assertEquals(0, feed(d, 30, 420.0, 1800))
        assertTrue(feed(d, 20, 15.0, 60) > 0)
    }
    @Test fun silenceAndClicksDoNotCandidate() {
        val d = WakeVerify.SpeechSegmentCandidate()
        assertEquals(0, feed(d, 200, 10.0, 50))
        repeat(20) { assertEquals(0, d.feed(900.0, 20000)); assertEquals(0, feed(d, 20, 10.0, 50)) }
    }
    @Test fun namePlusCommandLongSegmentCandidates() {
        val d = WakeVerify.SpeechSegmentCandidate()
        feed(d, 50, 20.0, 80)
        assertTrue(feed(d, 100, 500.0, 2200) > 0)
    }
    @Test fun continuousSpeechWithoutLeadingSilenceDoesNotCandidateImmediately() {
        val d = WakeVerify.SpeechSegmentCandidate()
        d.reset()
        // reset يفترض صمتًا سابقًا عند بدء الحلقة؛ كلام مستمر بعد مرشح لا يعيد الترشيح فورًا
        feed(d, 50, 20.0, 80); feed(d, 30, 500.0, 2200); feed(d, 20, 10.0, 50)
        assertEquals(0, feed(d, 30, 500.0, 2200))
    }
}

class SpeechGuardBoundedTest {
    @Test fun guardExpiresEvenIfDoneNeverCalled() {
        SpeechGuard.markSpeaking(10, 1f)
        val until = SpeechGuard.guardUntilMs
        assertTrue(SpeechGuard.suppressed(until - 1))
        assertFalse(SpeechGuard.suppressed(until + 1))
        SpeechGuard.markDone()
    }
}
