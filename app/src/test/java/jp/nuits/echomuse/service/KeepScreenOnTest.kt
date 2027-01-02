package jp.nuits.echomuse.service

import org.junit.Assert.*
import org.junit.Test

class KeepScreenOnTest {
    private val standby = EchoMuseUiState(hasSdkToken = true, isPaired = true, linkConnected = true)

    @Test fun standbyFollowsTheSystemScreenTimeout() {
        assertFalse(standby.keepsScreenOn)
        assertFalse(standby.copy(wakeListeningActive = true, pinnedNotice = "note").keepsScreenOn)
        assertFalse(EchoMuseUiState().keepsScreenOn)
    }

    @Test fun everyPhaseOfACallKeepsTheScreenOnUntilItEnds() {
        for (phase in CallPhase.entries) {
            assertEquals(phase.name, phase != CallPhase.IDLE, standby.copy(callPhase = phase).keepsScreenOn)
        }
    }

    @Test fun workWithoutTouchesKeepsTheScreenOn() {
        assertTrue(standby.copy(wakeTuning = true).keepsScreenOn)
        assertTrue(standby.copy(pairingWindowOpen = true).keepsScreenOn)
        assertTrue(standby.copy(trainingPercent = 0).keepsScreenOn)
    }
}
