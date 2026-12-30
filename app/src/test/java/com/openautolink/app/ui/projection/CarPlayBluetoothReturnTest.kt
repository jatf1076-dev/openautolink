package com.openautolink.app.ui.projection

import com.openautolink.app.carplay.CARPLAY_BLUETOOTH_ENDED
import com.openautolink.app.carplay.CarPlayEvidence
import com.openautolink.app.carplay.CarPlayUiState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CarPlayBluetoothReturnTest {
    private val playing = CarPlayUiState(selected = true, busy = true, attemptId = 1,
        evidence = CarPlayEvidence(videoRendered = true))
    private fun CarPlayUiState.saw(status: String) = copy(evidence = evidence.accept(status))
    private val withoutBluetooth = playing.saw(CARPLAY_BLUETOOTH_ENDED)

    private inner class Fixture(private val scope: TestScope) {
        val state = MutableStateFlow(playing)
        val returns = MutableStateFlow(0)
        var answers = false
        /** Paging a phone whose Bluetooth is off takes about this long to fail. */
        var dialMs = 5_000L
        var allowed = true
        var openLinks = 0
        var dials = 0
        val ended = mutableListOf<Long>()
        val endedAt = mutableListOf<Long>()
        val log = mutableListOf<String>()
        val subject = CarPlayBluetoothReturn(state, returns, { allowed }, {
            dials++
            delay(if (answers) 300 else dialMs)
            if (answers) { openLinks++; AutoCloseable { openLinks-- } } else null
        }, { id ->
            assertEquals("the test link is closed first", 0, openLinks)
            ended += id; endedAt += scope.currentTime
            state.value = CarPlayUiState(selected = true, endedUnexpectedly = true, attemptId = id)
        }, { scope.currentTime }, { log += it })
        init { scope.backgroundScope.launch { subject.run() } }
    }

    @Test fun carPlayKeepsPlayingWhileBluetoothIsOff_thenRestartsOnceItAnswers() = runTest {
        val f = Fixture(this)
        f.state.value = withoutBluetooth
        advanceTimeBy(60_000)
        assertEquals("still off", emptyList<Long>(), f.ended)
        assertTrue(f.dials > 3)
        f.answers = true
        advanceTimeBy(15_000)
        assertEquals(listOf(1L), f.ended)
        assertEquals("time to rejoin before the next connection", CarPlayBluetoothReturn.SETTLE_MS, f.subject.settleMs())
        assertEquals(1L, f.subject.restartedAttempt.value)
        f.state.value = playing.copy(attemptId = 2)
        assertEquals("only for that one", 0L, f.subject.settleMs())
        advanceTimeBy(600_000)
        assertEquals("once", listOf(1L), f.ended)
    }

    @Test fun aPhoneThatRejoinsTheCarByItselfIsLeftAlone() = runTest {
        for (whileOff in listOf(true, false)) {
            val f = Fixture(this)
            f.state.value = withoutBluetooth
            advanceTimeBy(20_000)
            if (whileOff) f.returns.value++ else {
                f.answers = true
                while (f.openLinks == 0) advanceTimeBy(100)
                advanceTimeBy(1_000)
                f.returns.value++
            }
            advanceTimeBy(600_000)
            assertEquals("whileOff=$whileOff ${f.log}", emptyList<Long>(), f.ended)
            assertEquals(0, f.openLinks)
        }
    }

    @Test fun aQuickOffAndOnStillRestarts_everyTime() = runTest {
        val f = Fixture(this)
        repeat(3) { round ->
            f.answers = false; f.dialMs = 2_500
            f.state.value = withoutBluetooth.copy(attemptId = round + 1L)
            advanceTimeBy(1_000)
            f.answers = true
            advanceTimeBy(20_000)
            assertEquals(round + 1, f.ended.size)
        }
    }

    @Test fun aPhoneThatAlwaysClosesItsOwnLinkIsNotRestartedAgainAndAgain() = runTest {
        val f = Fixture(this)
        f.answers = true
        repeat(5) { round ->
            f.state.value = withoutBluetooth.copy(attemptId = round + 1L)
            advanceTimeBy(30_000)
        }
        assertEquals(listOf(1L), f.ended)
    }

    @Test fun waitsForACallToFinish() = runTest {
        val call = "media stage=audio-focus-owner purpose=call action=%s usage=2 content=1 gain=2 revision=7"
        val f = Fixture(this)
        f.answers = true
        f.state.value = withoutBluetooth.saw(call.format("request"))
        advanceTimeBy(120_000)
        assertEquals(emptyList<Long>(), f.ended)
        f.allowed = false // Such as a call through the car itself.
        f.state.value = f.state.value.saw(call.format("abandon"))
        advanceTimeBy(120_000)
        assertEquals(emptyList<Long>(), f.ended)
        f.allowed = true
        advanceTimeBy(1_000)
        assertEquals(listOf(1L), f.ended)
    }

    @Test fun stoppingOrLosingCarPlayEndsTheWatch() = runTest {
        val f = Fixture(this)
        f.state.value = withoutBluetooth
        advanceTimeBy(20_000)
        f.state.value = CarPlayUiState(selected = true)
        val dials = f.dials
        f.answers = true
        advanceTimeBy(600_000)
        assertEquals(dials, f.dials)
        assertEquals(emptyList<Long>(), f.ended)
        assertNull(f.subject.restartedAttempt.value)
    }

    @Test fun aPhoneThatDropsBluetoothOnPurposeIsNotDialed() = runTest {
        val f = Fixture(this)
        f.answers = true
        f.state.value = playing.saw("media stage=runtime-authentication-accepted").saw(CARPLAY_BLUETOOTH_ENDED)
        advanceTimeBy(600_000)
        assertEquals(0, f.dials)
        assertFalse(f.log.toString(), f.log.any { "restarting" in it })
    }
}
