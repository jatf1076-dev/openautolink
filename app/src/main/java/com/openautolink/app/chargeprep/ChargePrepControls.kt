package com.openautolink.app.chargeprep

import android.os.SystemClock
import android.widget.Toast
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.openautolink.app.diagnostics.DiagnosticLog
import com.openautolink.app.input.IgnitionMonitor
import com.openautolink.app.input.ProcessVehicleDataRuntime
import com.openautolink.app.navigation.VehicleEnergyForecast
import com.openautolink.app.ui.components.DraggableOverlay
import com.openautolink.app.ui.components.OalAlertDialog
import com.openautolink.app.ui.diagnostics.MicrophoneDiagnosticPark
import com.openautolink.app.ui.settings.SettingsToggleRow
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Button and confirmation for one phone route. Stays available for a resend until hidden for that destination. */
@Composable
internal fun ChargePrepControls(
    destination: String?,
    powerKw: Int?,
    modifier: Modifier = Modifier,
    autoSend: @Composable () -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // Google Maps shares an address; apps such as Waze and ABRP don't.
    val address = destination?.takeIf { it.isNotBlank() } ?: return
    var handled by rememberSaveable { mutableStateOf<String?>(null) }
    var network by remember(address) {
        mutableStateOf(ChargerNetwork.forAddress(context, address))
    }
    var open by remember(address) { mutableStateOf(false) }
    var locating by remember(address) { mutableStateOf(false) }
    var notFound by remember(address) { mutableStateOf(false) }
    val mutedDestination by ChargePrepMute.destination.collectAsStateWithLifecycle()
    val muted = address == mutedDestination
    val sentDestination by ChargePrepMute.sent.collectAsStateWithLifecycle()
    val sent = address == sentDestination
    LaunchedEffect(Unit) { IgnitionMonitor.ignitionState.collect { ChargePrepMute.onDrive(ChargePrepAuto.drive()) } }
    var muteOnSend by rememberSaveable { mutableStateOf(true) }
    if (handled == address && !muted) return

    DraggableOverlay("overlay_charge_prep", Alignment.TopCenter, modifier) {
        FilledTonalButton(onClick = { open = true }, modifier = Modifier.testTag("chargePrepButton")) {
            Text(if (muted) "Directions muted" else "Charge prep")
        }
    }
    if (!open) {
        autoSend()
        return
    }

    OalAlertDialog(
        modifier = Modifier.testTag("chargePrepDialog"),
        onDismissRequest = { open = false },
        title = { Text("Send route to car Maps?") },
        text = {
            Column {
                Text(address, style = MaterialTheme.typography.titleMedium)
                powerKw?.let { Text("Next charging stop: up to $it kW", Modifier.padding(top = 4.dp)) }
                Text("Charging network at this stop", Modifier.padding(top = 12.dp))
                ChargerNetworkChips(network) { network = it }
                Text("OpenAutoLink opens the car's Maps, then returns within about 9 seconds. If Send route picks " +
                    "the wrong place, try Send as charger and tap Start in Maps if it asks.",
                    Modifier.padding(top = 12.dp))
                SettingsToggleRow(
                    label = "Mute Android Auto directions",
                    checked = if (muted || sent) muted else muteOnSend,
                    onCheckedChange = {
                        muteOnSend = it
                        if (!it) ChargePrepMute.clear() else if (sent) ChargePrepMute.mute(address)
                    },
                    controlModifier = Modifier.testTag("chargePrepMute"),
                ) { Text("Mute Android Auto directions") }
                if (notFound) Text("The car couldn't find this address. Try Send route.",
                    Modifier.padding(top = 12.dp), color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            TextButton(
                enabled = !locating,
                modifier = Modifier.testTag("chargePrepSendCharger"),
                onClick = {
                    ChargerNetwork.remember(context, address, network)
                    locating = true
                    notFound = false
                    scope.launch {
                        val sent = ChargePrepHandoff.sendAsCharger(context, address, network, powerKw, muteOnSend)
                        locating = false
                        if (sent) open = false else notFound = true
                    }
                },
            ) { Text(if (locating) "Finding…" else "Send as charger") }
            TextButton(
                enabled = !locating,
                modifier = Modifier.testTag("chargePrepSendRoute"),
                onClick = {
                    ChargerNetwork.remember(context, address, network)
                    ChargePrepHandoff.sendRoute(context, address, network, muteOnSend)
                    open = false
                },
            ) { Text("Send route") }
        },
        dismissButton = {
            TextButton(
                modifier = Modifier.testTag("chargePrepHide"),
                onClick = { handled = address },
            ) { Text("Hide for this route") }
        },
    )
}

@Composable
private fun ChargerNetworkChips(selected: ChargerNetwork, onSelect: (ChargerNetwork) -> Unit) {
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ChargerNetwork.entries.forEach {
            FilterChip(selected = selected == it, onClick = { onSelect(it) },
                label = { Text(it.label) }, modifier = Modifier.testTag("chargePrepNetwork_${it.name}"))
        }
    }
}

/**
 * Sends a fast-charger route once, and again if the car was turned off and on since, with projection in front.
 * The button stays for everything else.
 */
@Composable
internal fun ChargePrepAutoSend(
    destination: String?,
    destinationDistanceMeters: Int?,
    forecast: VehicleEnergyForecast?,
    now: () -> Long = SystemClock::elapsedRealtime,
    parked: () -> Boolean = { MicrophoneDiagnosticPark.isFreshPark() },
    whileDriving: Boolean = false,
    nextTurnMeters: Int? = null,
    speedKmh: () -> Float? = { ProcessVehicleDataRuntime.latestVehicleData()?.value?.speedKmh },
    drive: () -> Long = ChargePrepAuto::drive,
    carOff: () -> Boolean = IgnitionMonitor::isOffOrLocked,
) {
    val address = destination?.takeIf { it.isNotBlank() } ?: return
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val currentForecast by rememberUpdatedState(forecast)
    val currentDistance by rememberUpdatedState(destinationDistanceMeters)
    val currentWhileDriving by rememberUpdatedState(whileDriving)
    val currentTurn by rememberUpdatedState(nextTurnMeters)
    val since = remember(address) { now() }
    LaunchedEffect(address, lifecycleOwner) {
        CarNavigationFocus.start(context)
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            delay(ChargePrepAuto.SETTLE_MS)
            var restartSeenMs: Long? = null
            while (isActive) {
                val drive = drive()
                ChargePrepMute.onDrive(drive)
                val restarted = !carOff() && ChargePrepAuto.sentBeforeRestart(address, drive)
                restartSeenMs = if (restarted) restartSeenMs ?: now() else null
                // After a restart the car may still name Maps as navigating although its route is gone.
                val mapsFree = restartSeenMs?.let { now() - it >= ChargePrepAuto.RESTART_SETTLE_MS }
                    ?: (CarNavigationFocus.mapsNavigating() != true)
                val arrived = restarted && (currentDistance ?: Int.MAX_VALUE) < ChargePrepAuto.MIN_RESEND_METERS
                if (!carOff() && ChargePrepMute.sent.value != address && mapsFree && !arrived &&
                    (parked() || currentWhileDriving && ChargePrepAuto.isClearAhead(currentTurn, speedKmh())) &&
                    ChargePrepAuto.isFastCharger(currentForecast, currentDistance, since, now()) &&
                    ChargePrepAuto.canSend(address, now(), drive)) {
                    DiagnosticLog.i("chargeprep", "automatic handoff parked=${parked()} restarted=$restarted")
                    Toast.makeText(context, "Sending route to the car's Maps for charge prep", Toast.LENGTH_LONG).show()
                    ChargePrepHandoff.sendRoute(context, address,
                        ChargerNetwork.forAddress(context, address), mute = true, drive)
                }
                delay(ChargePrepAuto.POLL_MS)
            }
        }
    }
}
