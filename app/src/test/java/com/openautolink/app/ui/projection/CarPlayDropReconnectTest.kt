package com.openautolink.app.ui.projection

import com.openautolink.app.carplay.CarPlayEvidence
import com.openautolink.app.carplay.CarPlayFailureKind
import com.openautolink.app.carplay.CarPlayFailureUi
import com.openautolink.app.carplay.CarPlayUiState
import com.openautolink.app.ui.projection.CarPlayDropReconnect.Gate
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
        var onReconnect: () -> Unit = { state.value = connecting }
        val subject = CarPlayDropReconnect(state, { gate }, { epoch }, { epoch++; calls++; onReconnect() }, { scope.currentTime })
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

    @Test fun givesUpAfterFiveFailedAttempts() = runTest {
        val f = Fixture(this)
        f.onReconnect = { f.state.value = failed(CarPlayFailureKind.BOOTSTRAP_IDENTIFICATION) }
        runCurrent()
        f.state.value = dropped
        advanceTimeBy(1_000_000)
        assertEquals(5, f.calls)
        assertNull(f.subject.attempt.value)
    }

    @Test fun anAttemptThatNeverStartsDoesNotEndTheRetries() = runTest {
        val f = Fixture(this)
        f.onReconnect = {}
        runCurrent()
        f.state.value = dropped
        advanceTimeBy(1_000_000)
        assertEquals(5, f.calls)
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
        f.onReconnect = { f.state.value = failed(CarPlayFailureKind.RUNTIME_AUTHENTICATION) }
        runCurrent()
        f.state.value = dropped
        advanceTimeBy(1_000_000)
        assertEquals(1, f.calls)
    }

    @Test fun aFlappingLinkSharesItsAttempts_butAStableOneStartsFresh() = runTest {
        val f = Fixture(this)
        f.onReconnect = { f.state.value = playing }
        runCurrent()
        repeat(8) { f.state.value = dropped; advanceTimeBy(40_000) }
        assertEquals(5, f.calls)
        f.state.value = playing
        runCurrent()
        f.state.value = dropped
        advanceTimeBy(40_000)
        assertEquals("a later connection starts fresh", 6, f.calls)
        advanceTimeBy(60_000)
        repeat(5) { f.state.value = dropped; advanceTimeBy(100_000) }
        assertEquals(11, f.calls)
    }
}
