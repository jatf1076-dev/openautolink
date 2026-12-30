package com.openautolink.app.ui.projection

import com.openautolink.app.carplay.CarPlayUiState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withTimeoutOrNull

/**
 * CarPlay can outlive the iPhone's Bluetooth, but in the car the iPhone then stayed off the car's Bluetooth for as
 * long as CarPlay was open. So once its Bluetooth answers again, this ends CarPlay as if it had dropped, and
 * [CarPlayDropReconnect] brings it back with Bluetooth connected. Not every car reports the phone's own
 * connection, so OAL also asks the phone directly.
 */
internal class CarPlayBluetoothReturn(
    private val state: StateFlow<CarPlayUiState>,
    private val phoneReturns: StateFlow<Int>,
    private val canRestart: () -> Boolean,
    /** Connects to the phone of this attempt over Bluetooth; null while it does not answer. */
    private val dial: suspend (attemptId: Long) -> AutoCloseable?,
    private val endCarPlay: (attemptId: Long) -> Unit,
    private val now: () -> Long,
    private val log: (String) -> Unit = {},
) {
    private val _restartedAttempt = MutableStateFlow<Long?>(null)
    /** The session this ended, until the next one starts under another number. */
    val restartedAttempt = _restartedAttempt.asStateFlow()

    fun settleMs(): Long = if (_restartedAttempt.value == state.value.attemptId) SETTLE_MS else 0L

    private var restartedAt: Long? = null

    suspend fun run() = state.map(::attemptWithoutBluetooth).distinctUntilChanged()
        .collectLatest { if (it != null) awaitPhone(it) }

    /** A phone that finished accessory setup drops Bluetooth on purpose, so only the others are watched. */
    private fun attemptWithoutBluetooth(state: CarPlayUiState): Long? = state.attemptId.takeIf {
        state.selected && state.evidence.bluetoothEnded && state.evidence.videoRendered &&
            !state.evidence.runtimeAuthenticated
    }

    private suspend fun awaitPhone(attemptId: Long) {
        log("CarPlay is playing without the iPhone's Bluetooth; waiting for it to come back")
        val returns = phoneReturns.value
        val lostAt = now()
        var wentAway = false
        var link: AutoCloseable?
        while (true) {
            val dialedAt = now()
            link = dial(attemptId)
            // A phone that was there all along answers at once.
            if (link == null || now() - dialedAt >= PROMPT_ANSWER_MS) wentAway = true
            if (link != null || phoneReturns.value != returns) break
            delay(if (now() - lostAt < EAGER_MS) EAGER_PAUSE_MS else PAUSE_MS)
        }
        val rejoined = link.use {
            log("CarPlay iPhone Bluetooth answers again")
            withTimeoutOrNull(REJOIN_MS) { phoneReturns.first { it != returns } } != null
        }
        if (rejoined) return log("CarPlay iPhone rejoined the car's Bluetooth; CarPlay kept playing")
        // A phone that closes its own Bluetooth link soon after every start must not be restarted forever.
        if (!wentAway && restartedAt?.let { now() - it < REPEAT_MS } == true)
            return log("CarPlay iPhone Bluetooth never went off; leaving CarPlay alone")
        while (state.value.evidence.callAudio || !canRestart()) delay(POLL_MS)
        log("CarPlay restarting so the iPhone can rejoin the car's Bluetooth")
        restartedAt = now()
        _restartedAttempt.value = attemptId
        endCarPlay(attemptId)
    }

    companion object {
        const val PROMPT_ANSWER_MS = 1_500L
        const val EAGER_MS = 120_000L
        const val EAGER_PAUSE_MS = 3_000L
        const val PAUSE_MS = 30_000L
        /** The open link may be all the phone needs. */
        const val REJOIN_MS = 4_000L
        const val SETTLE_MS = 8_000L
        const val REPEAT_MS = 300_000L
        const val POLL_MS = 250L
    }
}
