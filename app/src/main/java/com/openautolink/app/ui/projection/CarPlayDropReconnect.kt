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
 * left the car is not chased. Stop, a phone switch or any other connection command ends it, because
 * each of those changes [commandEpoch].
 */
internal class CarPlayDropReconnect(
    private val state: StateFlow<CarPlayUiState>,
    private val gate: () -> Gate,
    private val commandEpoch: () -> Long,
    private val reconnect: () -> Unit,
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

    suspend fun run() {
        var used = 0
        var recoveredAt: Long? = null
        while (true) {
            state.first { it.endedUnexpectedly }
            // A link that keeps dropping right after it returns shares one set of attempts.
            if (recoveredAt?.let { now() - it < STABLE_MS } != true) used = 0
            recoveredAt = null
            try {
                val command = longArrayOf(commandEpoch())
                while (used < DELAYS_MS.size && isRetryable(state.value)) {
                    _attempt.value = used + 1
                    if (!pause(DELAYS_MS[used], command[0])) break
                    used++
                    log("CarPlay dropped; reconnect attempt $used of ${DELAYS_MS.size}")
                    reconnect()
                    command[0] = commandEpoch()
                    if (awaitVideo()) { recoveredAt = now(); break }
                    if (commandEpoch() != command[0]) break
                }
            } finally {
                _attempt.value = null
            }
            log("CarPlay reconnect ${if (recoveredAt != null) "succeeded" else "ended"} attempts=$used")
            if (recoveredAt == null) state.first { !it.endedUnexpectedly }
        }
    }

    private suspend fun pause(delayMs: Long, command: Long): Boolean {
        var left = delayMs
        while (true) {
            val gate = if (commandEpoch() != command) Gate.STOP else gate()
            if (gate == Gate.STOP) return false
            if (left <= 0 && gate == Gate.RETRY) return true
            delay(POLL_MS)
            left -= POLL_MS
        }
    }

    private suspend fun awaitVideo(): Boolean {
        // An attempt that was never admitted leaves the state idle.
        withTimeoutOrNull(START_MS) { state.first { it.busy || !it.selected } } ?: return false
        return withTimeoutOrNull(ATTEMPT_MS) {
            state.first { it.evidence.videoRendered || !it.busy }.evidence.videoRendered
        } == true
    }

    /** Failures that waiting cannot fix, such as rejected credentials, are left for the driver. */
    private fun isRetryable(state: CarPlayUiState): Boolean = state.selected && when (state.failure?.kind) {
        null, CarPlayFailureKind.RUNTIME_TRANSPORT, CarPlayFailureKind.RUNTIME_STARTUP_TIMEOUT,
        CarPlayFailureKind.WIRELESS_REQUEST_TIMEOUT, CarPlayFailureKind.BOOTSTRAP_IDENTIFICATION,
        CarPlayFailureKind.NETWORK_SELECTION, CarPlayFailureKind.LISTENER_BIND -> true
        else -> false
    }

    companion object {
        val DELAYS_MS = longArrayOf(2_000, 5_000, 10_000, 20_000, 30_000)
        const val STABLE_MS = 60_000L
        const val POLL_MS = 250L
        const val START_MS = 10_000L
        /** Longer than the receiver's own startup limits, which normally end an attempt first. */
        const val ATTEMPT_MS = 180_000L
    }
}
