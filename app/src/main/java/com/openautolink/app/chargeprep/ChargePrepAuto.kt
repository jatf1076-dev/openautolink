package com.openautolink.app.chargeprep

import com.openautolink.app.input.IgnitionMonitor
import com.openautolink.app.navigation.VehicleEnergyForecast
import com.openautolink.app.navigation.VehicleEnergyForecastPolicy
import kotlin.math.abs
import kotlin.math.max

/** Decides when a phone route is certain enough to hand off without a tap. */
internal object ChargePrepAuto {
    /** Leaves out AC chargers, which top out near 22 kW. */
    const val MIN_FAST_CHARGER_WATTS = 40_000
    /** Lets a newly picked route settle before Maps covers the screen. */
    const val SETTLE_MS = 3_000L
    const val POLL_MS = 1_000L
    /** A phone that drops and comes back with the same route must not interrupt again right away. */
    const val REPEAT_MS = 2 * 60_000L
    /** The car's Maps is still starting up when the car has just been turned on. */
    const val RESTART_SETTLE_MS = 10_000L
    /** Closer than this after a restart, the car is at the charger and has nothing left to prepare for. */
    const val MIN_RESEND_METERS = 1_000

    /** Maps covers the phone's directions for up to 8.5 s, so leave time to look again before a turn. */
    private const val CLEAR_SECONDS = 20
    const val MIN_CLEAR_METERS = 500
    /** Used when the car doesn't report its speed. */
    private const val ASSUMED_KMH = 130f

    private var lastDestination: String? = null
    private var lastSentMs = 0L
    private var lastDrive = 0L

    /** Counts the times the car has been turned off. */
    fun drive(): Long = IgnitionMonitor.gmProjectionEpoch().generation

    /** True only when the fast charger in the forecast is the stop the address belongs to. */
    fun isFastCharger(
        forecast: VehicleEnergyForecast?,
        destinationDistanceMeters: Int?,
        destinationSinceMs: Long,
        nowMs: Long,
    ): Boolean {
        if (forecast == null || !VehicleEnergyForecastPolicy.isFresh(forecast, nowMs)) return false
        val watts = forecast.nextChargingStop?.maximumRatedPowerWatts ?: return false
        if (watts < MIN_FAST_CHARGER_WATTS) return false
        val stopMeters = forecast.energyAtNextStop?.distanceMeters?.takeIf { it >= 0 }
        if (stopMeters == null || destinationDistanceMeters == null) {
            return forecast.receivedAtElapsedMs >= destinationSinceMs
        }
        // Both describe the same route from about the same place.
        return abs(stopMeters - destinationDistanceMeters) <= max(500, destinationDistanceMeters / 10)
    }

    /** While driving, an unknown next turn counts as a close one. */
    fun isClearAhead(nextTurnMeters: Int?, speedKmh: Float?): Boolean {
        if (nextTurnMeters == null) return false
        val speed = speedKmh?.takeIf { it.isFinite() }?.let(::abs) ?: ASSUMED_KMH
        return nextTurnMeters >= max(MIN_CLEAR_METERS.toFloat(), speed / 3.6f * CLEAR_SECONDS)
    }

    /** The car's Maps drops its route when the car is turned off, while the phone resumes the same one. */
    @Synchronized
    fun sentBeforeRestart(destination: String, drive: Long): Boolean =
        destination == lastDestination && drive != lastDrive

    @Synchronized
    fun canSend(destination: String, nowMs: Long, drive: Long): Boolean =
        destination != lastDestination || drive != lastDrive || nowMs - lastSentMs >= REPEAT_MS

    @Synchronized
    fun markSent(destination: String, nowMs: Long, drive: Long) {
        lastDestination = destination
        lastSentMs = nowMs
        lastDrive = drive
    }

    @Synchronized
    internal fun reset() { lastDestination = null; lastSentMs = 0L; lastDrive = 0L }
}
