package com.openautolink.app.chargeprep

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Silences the phone's directions for one handed-off destination; any other route is audible. */
internal object ChargePrepMute {
    private val _destination = MutableStateFlow<String?>(null)
    val destination: StateFlow<String?> = _destination.asStateFlow()

    /** The destination last handed to the car's Maps, so its mute can be changed afterwards. */
    private val _sent = MutableStateFlow<String?>(null)
    val sent: StateFlow<String?> = _sent.asStateFlow()

    private var sentDrive = 0L

    fun markSent(destination: String, drive: Long) { sentDrive = drive; _sent.value = destination }

    /** The car's Maps lost the route with the car, so the phone's directions must be audible again. */
    fun onDrive(drive: Long) { if (_sent.value != null && drive != sentDrive) endRoute() }

    fun mute(destination: String) { _destination.value = destination }
    fun clear() { _destination.value = null }
    fun endRoute() { clear(); _sent.value = null }
    fun covers(current: String?): Boolean = current != null && current == _destination.value
}
