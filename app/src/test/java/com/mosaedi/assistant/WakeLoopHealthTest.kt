package com.mosaedi.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeLoopHealthTest {
    @Test fun readyOnlyWhenLoadedRunningAndHeartbeatFresh() {
        val now = 100_000L
        assertTrue(WakeLoopHealth.ready(true, true, 4, true, now - 1_000, now))
        assertFalse(WakeLoopHealth.ready(false, true, 4, true, now - 1_000, now))
        assertFalse(WakeLoopHealth.ready(true, false, 4, true, now - 1_000, now))
        assertFalse(WakeLoopHealth.ready(true, true, 0, true, now - 1_000, now))
        assertFalse(WakeLoopHealth.ready(true, true, 4, false, now - 1_000, now))
        assertFalse(WakeLoopHealth.ready(true, true, 4, true, now - 16_000, now))
        assertFalse(WakeLoopHealth.ready(true, true, 4, true, 0, now))
    }

    @Test fun twoStageTestSucceedsWhenVerificationHearsNameEvenIfSherpaMisses() {
        assertTrue(WakeLoopHealth.testOutcome("", true, true, "نوره").success)
        assertFalse(WakeLoopHealth.testOutcome("NOAH", true, false, "منورة").success)
        assertFalse(WakeLoopHealth.testOutcome("NOAH", false, false, "لا شبكة").success)
        assertFalse(WakeLoopHealth.testOutcome("", false, false, "لا شبكة").success)
    }

    @Test fun customNameVerification() {
        assertTrue(WakeVerify.matchesName("سلمى", "سلمى").accepted)
        assertTrue(WakeVerify.matchesName("يا سلمى", "سلمى").accepted)
        assertFalse(WakeVerify.matchesName("قالت سلمى أمس", "سلمى").accepted)
        assertFalse(WakeVerify.matchesName("نوره", "سلمى").accepted)
    }

    @Test fun endpointWaitsThroughNaturalPausesAndLongSpeech() {
        assertEquals(2_400L, SpeechEndpoint.requiredSilenceMs(1_800L))
        assertFalse(SpeechEndpoint.shouldStop(true, 1_800L, 5_000L, 1_800L))
        assertFalse(SpeechEndpoint.shouldStop(true, 2_380L, 9_000L, 1_800L))
        assertTrue(SpeechEndpoint.shouldStop(true, 2_400L, 9_400L, 1_800L))
        assertFalse(SpeechEndpoint.shouldStop(true, 0L, 19_000L, 2_400L))
        assertTrue(SpeechEndpoint.shouldStop(true, 0L, 20_000L, 2_400L))
        assertFalse(SpeechEndpoint.shouldStop(false, 0L, 6_000L, 2_400L))
        assertTrue(SpeechEndpoint.shouldStop(false, 0L, 7_000L, 2_400L))
    }

    @Test fun preRollOnlyWhenCommandContinuesInSameBreath() {
        val continuing = ShortArray(16_000) { if (it > 12_000) 1_000 else 0 }
        val nameThenWaiting = ShortArray(16_000) { if (it < 4_000) 1_000 else 0 }
        assertTrue(SpeechEndpoint.preRollUseful(continuing))
        assertFalse(SpeechEndpoint.preRollUseful(nameThenWaiting))
        assertFalse(SpeechEndpoint.preRollUseful(null))
    }
}
