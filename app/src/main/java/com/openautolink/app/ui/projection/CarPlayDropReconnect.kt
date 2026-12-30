package com.openautolink.app.ui.projection

import com.openautolink.app.carplay.CarPlayFailureKind
import com.openautolink.app.carplay.CarPlayUiState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Brings wireless CarPlay back after a working session drops on its own. Bounded, so a phone that has
 * left the car is not chased; its Bluetooth coming back starts a new set of tries. Stop, a phone switch or
 * any other connection command ends it, because each of those changes [commandEpoch].
 */
internal class CarPlayDropReconnect(
    private val state: StateFlow<CarPlayUiState>,
    private val gate: () -> Gate,
    private val commandEpoch: () -> Long,
    private val reconnect: () -> Unit,
    private val phoneReturns: StateFlow<Int>,
    private val now: () -> Long,
    /** Longer first pause while the phone rejoins the car's Bluetooth, which it does not do during CarPlay. */
    private val settleMs: () -> Long = { 0L },
    private val log: (String) -> Unit = {},
) {
    enum class Gate {
        RETRY,
        /** Blocked for now, such as by a phone call. Waiting does not use up an attempt. */
        WAIT,
        STOP,
    }

    private val _attempt = MutableStateFlow<Int?>(null)
    /** Attempt number while reconnecting, else null. */
    val attempt = _attempt.asStateFlow()

    private enum class Result { RECOVERED, EXHAUSTED, STOPPED }
    private var used = 0
    private var seenReturns = 0

    suspend fun run() {
        var recoveredAt: Long? = null
        while (true) {
            state.first { it.endedUnexpectedly }
            // A link that keeps dropping right after it returns shares one set of attempts.
            if (recoveredAt?.let { now() - it < STABLE_MS } != true) used = 0
            recoveredAt = null
            seenReturns = phoneReturns.value
            log("CarPlay dropped; reconnecting")
            while (true) {
                val result = try { tryToRecover() } finally { _attempt.value = null }
                log("CarPlay reconnect result=${result.name.lowercase()} attempts=$used failure=${state.value.failure?.kind}")
                if (result == Result.RECOVERED) recoveredAt = now()
                if (result != Result.EXHAUSTED || !awaitPhoneReturn()) break
            }
            if (recoveredAt == null) state.first { !it.endedUnexpectedly }
        }
    }

    private suspend fun tryToRecover(): Result {
        var command = commandEpoch()
        while (true) {
            if (!isRetryable(state.value)) return Result.STOPPED
            takePhoneReturn()
            if (used >= DELAYS_MS.size) return Result.EXHAUSTED
            _attempt.value = used + 1
            if (!pause(maxOf(DELAYS_MS[used], settleMs()), command)) return Result.STOPPED
            if (state.value.evidence.videoRendered) return Result.RECOVERED // A slow try got there meanwhile.
            used++
            log("CarPlay reconnect attempt $used of ${DELAYS_MS.size}")
            val previous = state.value.attemptId
            reconnect()
            command = commandEpoch()
            if (awaitVideo(previous)) return Result.RECOVERED
            if (commandEpoch() != command) return Result.STOPPED
        }
    }

    /** The phone's Bluetooth coming back is the best moment to try, so it earns a fresh set of attempts. */
    private fun takePhoneReturn(): Boolean {
        val returns = phoneReturns.value
        if (returns == seenReturns) return false
        seenReturns = returns
        used = 0
        log("CarPlay phone Bluetooth reconnected")
        return true
    }

    /** After giving up, a returning phone starts again unless anything else took over meanwhile. */
    private suspend fun awaitPhoneReturn(): Boolean {
        val command = commandEpoch()
        val last = state.value.attemptId
        while (true) {
            val current = state.value
            if (commandEpoch() != command || !current.selected || current.attemptId != last ||
                current.evidence.videoRendered) return false
            if (phoneReturns.value != seenReturns) return true
            delay(IDLE_POLL_MS)
        }
    }

    private suspend fun pause(delayMs: Long, command: Long): Boolean {
        var left = delayMs
        while (true) {
            val gate = if (commandEpoch() != command) Gate.STOP else gate()
            if (gate == Gate.STOP) return false
            if (state.value.evidence.videoRendered) return true
            if (takePhoneReturn()) { left = DELAYS_MS[0]; _attempt.value = 1 }
            if (left <= 0 && gate == Gate.RETRY) return true
            delay(POLL_MS)
            left -= POLL_MS
        }
    }

    private suspend fun awaitVideo(previous: Long): Boolean {
        // An attempt that was never admitted leaves the previous one in place.
        withTimeoutOrNull(START_MS) { state.first { it.attemptId != previous || !it.selected } } ?: run {
            log("CarPlay reconnect attempt did not start")
            return false
        }
        return withTimeoutOrNull(ATTEMPT_MS) {
            state.first { it.evidence.videoRendered || !it.busy }.evidence.videoRendered
        } == true
    }

    /** The phone worked moments ago, so any wireless failure may be the same dropout. */
    private fun isRetryable(state: CarPlayUiState): Boolean = state.selected && state.failure?.kind.let {
        it == null || it != CarPlayFailureKind.ADMISSION_POLICY && !it.name.startsWith("USB_")
    }

    companion object {
        val DELAYS_MS = longArrayOf(2_000, 3_000, 5_000, 5_000, 10_000, 10_000, 15_000, 15_000, 30_000, 30_000)
        const val STABLE_MS = 60_000L
        const val POLL_MS = 250L
        const val IDLE_POLL_MS = 1_000L
        /** The try being replaced has to close first, which can take several seconds. */
        const val START_MS = 20_000L
        /**
         * A phone that could not join Wi-Fi when it was invited does not come back to that invitation, and
         * the receiver would wait two minutes for it. A new try invites it again.
         */
        const val ATTEMPT_MS = 40_000L
    }
}
