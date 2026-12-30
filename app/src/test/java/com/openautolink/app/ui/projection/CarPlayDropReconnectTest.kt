package com.openautolink.app.ui.projection

import com.openautolink.app.carplay.CarPlayEvidence
import com.openautolink.app.carplay.CarPlayFailureKind
import com.openautolink.app.carplay.CarPlayFailureUi
import com.openautolink.app.carplay.CarPlayUiState
import com.openautolink.app.ui.projection.CarPlayDropReconnect.Gate
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CarPlayDropReconnectTest {
    private val playing = CarPlayUiState(selected = true, busy = true, evidence = CarPlayEvidence(videoRendered = true))
    private val connecting = CarPlayUiState(selected = true, busy = true)
    private val dropped = CarPlayUiState(selected = true, endedUnexpectedly = true)
    private val idle = CarPlayUiState(selected = true)
    private fun failed(kind: CarPlayFailureKind) = idle.copy(failure = CarPlayFailureUi(kind, false, ""))

    private inner class Fixture(scope: TestScope) {
        val state = MutableStateFlow(playing)
        var gate = Gate.RETRY
        var epoch = 0L
        var calls = 0
        val returns = MutableStateFlow(0)
        var onReconnect: () -> Unit = { state.value = connecting }
        val subject = CarPlayDropReconnect(state, { gate }, { epoch }, {
            epoch++; calls++
            val before = state.value
            onReconnect()
            if (state.value !== before) state.value = state.value.copy(attemptId = calls.toLong())
        }, returns, { scope.currentTime })
        init { scope.backgroundScope.launch { subject.run() } }
    }

    @Test fun aDropReconnectsAndStopsOnceVideoIsBack() = runTest {
        val f = Fixture(this)
        advanceTimeBy(60_000)
        assertEquals("nothing while connected", 0, f.calls)
        f.state.value = dropped
        advanceTimeBy(1_000)
        assertEquals(1, f.subject.attempt.value)
        assertEquals(0, f.calls)
        advanceTimeBy(1_500)
        assertEquals(1, f.calls)
        f.state.value = playing
        advanceTimeBy(300_000)
        assertNull(f.subject.attempt.value)
        assertEquals(1, f.calls)
    }

    @Test fun givesUpAfterTheLastAttempt() = runTest {
        val f = Fixture(this)
        f.onReconnect = { f.state.value = failed(CarPlayFailureKind.BOOTSTRAP_IDENTIFICATION) }
        runCurrent()
        f.state.value = dropped
        advanceTimeBy(1_000_000)
        assertEquals(10, f.calls)
        assertNull(f.subject.attempt.value)
    }

    @Test fun anAttemptThatNeverStartsDoesNotEndTheRetries() = runTest {
        val f = Fixture(this)
        f.onReconnect = {}
        runCurrent()
        f.state.value = dropped
        advanceTimeBy(1_000_000)
        assertEquals(10, f.calls)
    }

    @Test fun anotherCommandEndsIt() = runTest {
        val f = Fixture(this)
        runCurrent()
        f.state.value = dropped
        advanceTimeBy(1_000)
        f.epoch++ // Stop trying, Stop CarPlay, or a phone switch.
        advanceTimeBy(1_000_000)
        assertEquals(0, f.calls)
        assertNull(f.subject.attempt.value)
    }

    @Test fun stoppingDuringAnAttemptEndsIt() = runTest {
        val f = Fixture(this)
        runCurrent()
        f.state.value = dropped
        advanceTimeBy(2_500)
        f.epoch++
        f.state.value = idle
        advanceTimeBy(1_000_000)
        assertEquals(1, f.calls)
        assertNull(f.subject.attempt.value)
    }

    @Test fun waitsForACallWithoutUsingAttempts_andStopsWhenTheCarTurnsOff() = runTest {
        val f = Fixture(this)
        f.gate = Gate.WAIT
        runCurrent()
        f.state.value = dropped
        advanceTimeBy(600_000)
        assertEquals(0, f.calls)
        assertEquals(1, f.subject.attempt.value)
        f.gate = Gate.RETRY
        advanceTimeBy(500)
        assertEquals(1, f.calls)
        f.gate = Gate.STOP
        f.state.value = idle
        advanceTimeBy(1_000_000)
        assertEquals(1, f.calls)
    }

    @Test fun aFailureThatNeedsTheDriverIsNotRetried() = runTest {
        val f = Fixture(this)
        f.onReconnect = { f.state.value = failed(CarPlayFailureKind.ADMISSION_POLICY) }
        runCurrent()
        f.state.value = dropped
        advanceTimeBy(1_000_000)
        assertEquals(1, f.calls)
    }

    @Test fun phoneBluetoothComingBackAfterGivingUpStartsAgain() = runTest {
        val f = Fixture(this)
        f.onReconnect = { f.state.value = failed(CarPlayFailureKind.BOOTSTRAP_IDENTIFICATION) }
        runCurrent()
        f.state.value = dropped
        advanceTimeBy(1_000_000)
        assertEquals(10, f.calls)
        f.onReconnect = { f.state.value = playing }
        f.returns.value++
        advanceTimeBy(5_000)
        assertEquals(11, f.calls)
        assertNull(f.subject.attempt.value)
    }

    @Test fun phoneBluetoothComingBackSkipsALongPause() = runTest {
        val f = Fixture(this)
        f.onReconnect = {
            f.state.value = connecting
            backgroundScope.launch { delay(500); f.state.value = failed(CarPlayFailureKind.BOOTSTRAP_IDENTIFICATION).copy(attemptId = f.state.value.attemptId) }
        }
        runCurrent()
        f.state.value = dropped
        advanceTimeBy(75_000) // Now inside the second 30 second pause.
        val before = f.calls
        f.returns.value++
        advanceTimeBy(3_000)
        assertEquals(before + 1, f.calls)
    }

    @Test fun phoneBluetoothDoesNotUndoStop_norDisturbAWorkingSession() = runTest {
        val f = Fixture(this)
        runCurrent()
        f.returns.value++
        advanceTimeBy(100_000)
        assertEquals("working", 0, f.calls)
        f.state.value = dropped
        advanceTimeBy(1_000)
        f.epoch++
        advanceTimeBy(1_000)
        f.returns.value++
        advanceTimeBy(100_000)
        assertEquals("stopped", 0, f.calls)
    }

    @Test fun aFlappingLinkSharesItsAttempts_butAStableOneStartsFresh() = runTest {
        val f = Fixture(this)
        f.onReconnect = { f.state.value = playing }
        runCurrent()
        repeat(20) { f.state.value = dropped; advanceTimeBy(50_000) }
        assertEquals("shared", 10, f.calls)
        f.state.value = playing // The driver reconnected it.
        advanceTimeBy(5_000)
        f.state.value = dropped
        advanceTimeBy(5_000)
        assertEquals("fresh", 11, f.calls)
    }
}
