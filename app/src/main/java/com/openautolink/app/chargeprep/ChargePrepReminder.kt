package com.openautolink.app.chargeprep

import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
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
import com.openautolink.app.data.AppPreferences
import com.openautolink.app.diagnostics.DiagnosticLog
import com.openautolink.app.input.ProcessVehicleDataRuntime
import com.openautolink.app.navigation.VehicleEnergyForecast
import com.openautolink.app.navigation.VehicleEnergyForecastPolicy
import com.openautolink.app.ui.components.DraggableOverlay
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/** Decides when to remind the driver to warm the battery themselves before a fast charger. */
internal object ChargePrepReminder {
    private const val COLD_FAHRENHEIT = 20
    const val COLD_LEAD_SECONDS = 60 * 60
    const val LEAD_SECONDS = 30 * 60
    /** Too close for warming the battery to make much difference. */
    const val MIN_SECONDS = 5 * 60
    /** Traffic moves the arrival time by less than this; a bigger jump is the trip to another charger. */
    private const val NEXT_CHARGER_SECONDS = 10 * 60
    /** Lets automatic sending go first, which makes the reminder unnecessary. */
    const val SETTLE_MS = 10_000L
    const val POLL_MS = 2_000L

    private var answeredStop: String? = null
    private var closestSeconds = Int.MAX_VALUE

    /** Rounded like the car's own display. A car that doesn't share the temperature counts as warmer. */
    fun leadSeconds(outsideC: Float?): Int {
        val fahrenheit = outsideC?.takeIf { it.isFinite() }?.let { (it * 9 / 5 + 32).roundToInt() }
        return if (fahrenheit != null && fahrenheit <= COLD_FAHRENHEIT) COLD_LEAD_SECONDS else LEAD_SECONDS
    }

    /** Null when the next stop is not known to be a fast charger, or its arrival time is unknown. */
    fun secondsToCharger(forecast: VehicleEnergyForecast?, nowMs: Long): Int? {
        if (forecast == null || !VehicleEnergyForecastPolicy.isFresh(forecast, nowMs)) return null
        val watts = forecast.nextChargingStop?.maximumRatedPowerWatts ?: return null
        if (watts < ChargePrepAuto.MIN_FAST_CHARGER_WATTS) return null
        return forecast.energyAtNextStop?.timeToArrivalSeconds?.takeIf { it > 0 }
    }

    @Synchronized
    fun isDue(stop: String, seconds: Int, leadSeconds: Int): Boolean {
        if (stop == answeredStop) {
            if (seconds - NEXT_CHARGER_SECONDS <= closestSeconds) {
                closestSeconds = minOf(closestSeconds, seconds)
                return false
            }
            answeredStop = null
        }
        return seconds in MIN_SECONDS..leadSeconds
    }

    /** One answer lasts until the next charger. */
    @Synchronized
    fun answer(stop: String, seconds: Int) { answeredStop = stop; closestSeconds = seconds }

    @Synchronized
    internal fun reset() { answeredStop = null; closestSeconds = Int.MAX_VALUE }
}

/** Android Auto only: CarPlay shares neither the charger nor the time to it. */
@Composable
internal fun ChargePrepReminderBanner(
    destination: String?,
    forecast: VehicleEnergyForecast?,
    modifier: Modifier = Modifier,
    now: () -> Long = SystemClock::elapsedRealtime,
    outsideTempC: () -> Float? = { ProcessVehicleDataRuntime.latestVehicleData()?.value?.ambientTempC },
    drive: () -> Long = ChargePrepAuto::drive,
) {
    val context = LocalContext.current
    val enabled by remember(context) { AppPreferences.getInstance(context).chargePrepReminder }
        .collectAsStateWithLifecycle(false)
    if (!enabled) return
    val lifecycleOwner = LocalLifecycleOwner.current
    val currentForecast by rememberUpdatedState(forecast)
    // Turning the car off also ends its battery warming, so each drive is reminded separately.
    fun stop() = "${drive()}|${destination.orEmpty()}"
    var shownSeconds by remember(destination) { mutableStateOf<Int?>(null) }
    LaunchedEffect(destination, lifecycleOwner) {
        CarNavigationFocus.start(context)
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            delay(ChargePrepReminder.SETTLE_MS)
            while (isActive) {
                // With a route in its own Maps, the car warms the battery by itself.
                val carHandlesIt = CarNavigationFocus.mapsNavigating()
                    ?: (destination != null && destination == ChargePrepMute.sent.value)
                val seconds = ChargePrepReminder.secondsToCharger(currentForecast, now())
                if (carHandlesIt) {
                    shownSeconds = null
                } else if (seconds != null) { // A short gap in the phone's updates must not make it flicker.
                    val outside = outsideTempC()
                    val due = ChargePrepReminder.isDue(stop(), seconds, ChargePrepReminder.leadSeconds(outside))
                    if (due && shownSeconds == null) {
                        DiagnosticLog.i("chargeprep", "reminder minutes=${seconds / 60} outsideC=$outside")
                    }
                    shownSeconds = seconds.takeIf { due }
                }
                delay(ChargePrepReminder.POLL_MS)
            }
        }
    }
    val seconds = shownSeconds ?: return
    fun answer() {
        ChargePrepReminder.answer(stop(), seconds)
        shownSeconds = null
    }

    DraggableOverlay("overlay_prep_reminder", Alignment.BottomCenter, modifier) {
        Surface(Modifier.testTag("chargePrepReminder"), shape = RoundedCornerShape(20.dp), shadowElevation = 6.dp,
            color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Row(Modifier.padding(horizontal = 20.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Fast charger in ${(seconds + 30) / 60} min. Start fast charge prep?",
                    style = MaterialTheme.typography.titleMedium)
                FilledTonalButton(onClick = { answer(); CarChargingScreen.open(context) },
                    modifier = Modifier.testTag("chargePrepReminderOpen")) { Text("Open") }
                TextButton(onClick = ::answer, modifier = Modifier.testTag("chargePrepReminderDismiss")) { Text("Dismiss") }
            }
        }
    }
}
