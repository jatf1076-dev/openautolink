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
 * left the car is not chased; its Bluetooth coming back starts a new set of tries. Stop, a phone switch or any other connection command ends it, because
 * each of those changes [commandEpoch].
 */
internal class CarPlayDropReconnect(
    private val state: StateFlow<CarPlayUiState>,
    private val gate: () -> Gate,
    private val commandEpoch: () -> Long,
    private val reconnect: () -> Unit,
    private val phoneReturns: StateFlow<Int>,
    private val now: () -> Long,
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
            if (!pause(DELAYS_MS[used], command)) return Result.STOPPED
            used++
            log("CarPlay reconnect attempt $used of ${DELAYS_MS.size}")
            reconnect()
            command = commandEpoch()
            if (awaitVideo()) return Result.RECOVERED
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
        while (true) {
            val current = state.value
            if (commandEpoch() != command || !current.selected || current.busy) return false
            if (phoneReturns.value != seenReturns) return true
            delay(IDLE_POLL_MS)
        }
    }

    private suspend fun pause(delayMs: Long, command: Long): Boolean {
        var left = delayMs
        while (true) {
            val gate = if (commandEpoch() != command) Gate.STOP else gate()
            if (gate == Gate.STOP) return false
            if (takePhoneReturn()) { left = DELAYS_MS[0]; _attempt.value = 1 }
            if (left <= 0 && gate == Gate.RETRY) return true
            delay(POLL_MS)
            left -= POLL_MS
        }
    }

    private suspend fun awaitVideo(): Boolean {
        // An attempt that was never admitted leaves the state idle.
        withTimeoutOrNull(START_MS) { state.first { it.busy && !it.endedUnexpectedly || !it.selected } } ?: run {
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
        val DELAYS_MS = longArrayOf(2_000, 5_000, 10_000, 20_000, 30_000, 30_000, 30_000, 30_000, 60_000, 60_000)
        const val STABLE_MS = 60_000L
        const val POLL_MS = 250L
        const val IDLE_POLL_MS = 1_000L
        const val START_MS = 10_000L
        /** Longer than the receiver's own startup limits, which normally end an attempt first. */
        const val ATTEMPT_MS = 180_000L
    }
}
