package jp.nuits.echomuse.service

import jp.nuits.muse.wakeword.PreRollFrameBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class AudioCaptureGateTest {
    private val state = MutableStateFlow(EchoMuseUiState(hasMicPermission = true))
    private val screenOn = MutableStateFlow(true)
    private var inCall = false
    private val opened = CompletableDeferred<Unit>()

    private fun loop(scope: CoroutineScope) = AudioCaptureLoop(
        scope = scope,
        _state = state,
        preRollBuffer = PreRollFrameBuffer(),
        wakeCalls = WakeCallGuard(),
        // The loop asks for the engine right before it opens the microphone.
        wakeEngine = {
            opened.complete(Unit)
            throw CancellationException("no microphone in unit tests")
        },
        screenOn = screenOn,
        isCallActive = { inCall },
        canListen = { true },
        onWake = {},
        onOverflow = {},
    )

    @Test fun microphoneIsAllowedWithTheScreenOnOrDuringACall() = runBlocking {
        val loop = loop(this)
        assertTrue(loop.mayCapture())
        screenOn.value = false
        assertFalse(loop.mayCapture())
        inCall = true
        assertTrue(loop.mayCapture())
    }

    @Test fun loopOpensTheMicrophoneOnlyAfterTheScreenTurnsOn() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Unconfined)
        try {
            screenOn.value = false
            loop(scope).ensureAudioLoop()
            state.value = state.value.copy(museName = "other")
            assertFalse(opened.isCompleted)
            screenOn.value = true
            withTimeout(5_000) { opened.await() }
        } finally {
            scope.cancel()
        }
    }

    @Test fun aCallStartedWithTheScreenOffEndsTheWait() = runBlocking {
        screenOn.value = false
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { loop(this@runBlocking).awaitCaptureAllowed() }
        assertFalse(waiting.isCompleted)
        inCall = true
        state.value = state.value.copy(callPhase = CallPhase.CONNECTING)
        withTimeout(5_000) { waiting.await() }
    }
}
