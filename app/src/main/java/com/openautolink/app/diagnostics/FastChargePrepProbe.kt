package com.openautolink.app.diagnostics

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Fast Charge Prep (battery preconditioning) reconnaissance — READ ONLY.
 *
 * Derived from static analysis of GM Charge Assist (com.gm.energyassist v182.3)
 * and Google Maps for Automotive (com.google.android.apps.maps 26.11.300005.E).
 *
 * What we learned, and what this probe verifies on the live head unit:
 *
 *  1. Google Maps writes a VehicleEnergyForecast to a GM-owned provider,
 *     content://gm_maps_energy/forecast (read-gated by
 *     com.gm.gas.vem.GM_ENERGY_FORECAST_READ_ACCESS).
 *  2. GM Charge Assist's BevHeatManager reads that forecast + the active route,
 *     requires a charger of >= 40 kW on the route (MINIMUM_FAST_CHARGER_POWER_RATE
 *     = 40000), then publishes the command to the car over VHAL *vendor*
 *     properties:
 *        557908414  NextChargingDestinationCoordinates  (lat, long)
 *        557908415  NextChargingDestinationInformation1 (distance, timeToArrival,
 *                                                        powerLevel, status)
 *     and reads back:
 *        557846912  BatteryPreconditioningStatus        (the heater state)
 *  3. Charge Assist is signed with GM's platform key and gates every VHAL touch
 *     on CarPropertyManager.get{Read,Write}Permission() at runtime — i.e. the
 *     real protection level lives in the car's VHAL config, not the app.
 *
 * So the open question this probe answers definitively, per-property, on YOUR car:
 *   - exact read permission string
 *   - exact write permission string
 *   - whether THIS app's UID holds each
 *   - the permission's protectionLevel (normal / dangerous / signature / privileged)
 *   - the live value, if readable
 *
 * It deliberately never calls setProperty on any of these. Writing
 * NextChargingDestination* would command the traction-battery heater and spoof
 * GM's own charging UI; that is out of scope for a diagnostic and not something a
 * sideloaded app should do. The forecast hand-off instead uses the *documented*
 * google.navigation charging-stop intent (see [buildChargingStopIntentUri] /
 * [sendChargingStopToMaps]), which is the only supported way an outside app
 * influences preconditioning.
 */
object FastChargePrepProbe {

    const val BATTERY_PRECONDITIONING_STATUS = 557846912          // 0x21401180
    const val NEXT_CHARGING_DESTINATION_COORDINATES = 557908414   // 0x214101BE, INT32_VEC
    const val NEXT_CHARGING_DESTINATION_INFORMATION1 = 557908415  // 0x214101BF, INT32_VEC
    const val CHARGER_SYSTEM_STATUS = 557846799                   // 0x2140110F
    const val SYSTEM_POWER_MODE = 557847975                       // 0x214015A7

    /** GM read permission guarding content://gm_maps_energy/forecast. */
    const val GM_ENERGY_FORECAST_READ = "com.gm.gas.vem.GM_ENERGY_FORECAST_READ_ACCESS"

    private val PROPS: List<Pair<Int, String>> = listOf(
        BATTERY_PRECONDITIONING_STATUS to "BatteryPreconditioningStatus",
        NEXT_CHARGING_DESTINATION_COORDINATES to "NextChargingDestinationCoordinates",
        NEXT_CHARGING_DESTINATION_INFORMATION1 to "NextChargingDestinationInformation1",
        CHARGER_SYSTEM_STATUS to "ChargerSystemStatus",
        SYSTEM_POWER_MODE to "SystemPowerMode",
    )

    /** Values of GM's BatteryPreconditioningStatus enum (w3.b in the decompile). */
    fun decodePreconditioningStatus(v: Int): String = when (v) {
        0 -> "NO_ACTION"
        1 -> "INACTIVE"
        2 -> "ACTIVE"                 // heater running — prep is active
        3 -> "PERFORMANCE_LIMITED"
        4 -> "BATTERY_AT_TARGET"
        5 -> "DISABLED"
        else -> "UNKNOWN($v)"
    }

    data class PropProbe(
        val propertyId: Int,
        val name: String,
        val supported: Boolean,
        val readPermission: String?,
        val writePermission: String?,
        val readPermissionHeld: Boolean,
        val writePermissionHeld: Boolean,
        val readProtectionLevel: String?,   // normal / dangerous / signature / privileged / ...
        val writeProtectionLevel: String?,
        val liveValue: String?,              // only if readable
        val note: String,
    )

    /**
     * A standard (non-vendor) EV telemetry reading. These sit behind CAR_ENERGY
     * (protectionLevel: dangerous — runtime-grantable), which this app already
     * requests. If BatteryPreconditioningStatus turns out to be signature-gated,
     * a rising charge rate / power draw while parked and approaching a charger is
     * the observable fingerprint of prep actually running.
     */
    data class EvRead(
        val name: String,
        val resolvedId: Int?,       // null if VehiclePropertyIds doesn't define it here
        val readPermission: String?,
        val readPermissionHeld: Boolean,
        val protectionLevel: String?,
        val value: String?,
    )

    /** Standard VehiclePropertyIds names to resolve + read as prep-activity proxies. */
    private val EV_TELEMETRY_NAMES = listOf(
        "EV_BATTERY_INSTANTANEOUS_CHARGE_RATE",  // float, mW — the clearest prep/charge signal
        "EV_BATTERY_LEVEL",                      // float, Wh
        "EV_CURRENT_BATTERY_CAPACITY",           // float, Wh (API 33+)
        "INFO_EV_BATTERY_CAPACITY",              // float, Wh (nominal)
        "PERF_VEHICLE_SPEED",                    // float, m/s — confirm "parked" context
    )

    data class Result(
        val timestampMs: Long,
        val featureAutomotive: Boolean,
        val carConnected: Boolean,
        val gmForecastReadHeld: Boolean,
        val gmForecastReadProtectionLevel: String?,
        val props: List<PropProbe>,
        val errorOrNull: String?,
        // Last with a default so the early-return error paths don't need to pass it.
        val evReads: List<EvRead> = emptyList(),
    )

    suspend fun run(context: Context): Result = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val featureAutomotive = pm.hasSystemFeature(PackageManager.FEATURE_AUTOMOTIVE)

        val gmForecastHeld =
            context.checkSelfPermission(GM_ENERGY_FORECAST_READ) == PackageManager.PERMISSION_GRANTED
        val gmForecastLevel = protectionLevelOf(pm, GM_ENERGY_FORECAST_READ)

        if (!featureAutomotive) {
            return@withContext Result(
                System.currentTimeMillis(), false, false,
                gmForecastHeld, gmForecastLevel, emptyList(),
                "FEATURE_AUTOMOTIVE not present — not an AAOS head unit",
            )
        }

        var car: Any? = null
        try {
            val carClass = Class.forName("android.car.Car")
            car = carClass.getMethod("createCar", Context::class.java).invoke(null, context)
                ?: return@withContext Result(
                    System.currentTimeMillis(), true, false,
                    gmForecastHeld, gmForecastLevel, emptyList(),
                    "Car.createCar returned null",
                )

            var connected = false
            repeat(20) {
                try {
                    if (carClass.getMethod("isConnected").invoke(car) as? Boolean == true) {
                        connected = true
                    }
                } catch (_: Exception) { /* ignore */ }
                if (!connected) Thread.sleep(100)
            }

            val propertyService = carClass.getField("PROPERTY_SERVICE").get(null) as String
            val cpm = carClass.getMethod("getCarManager", String::class.java)
                .invoke(car, propertyService)
                ?: return@withContext Result(
                    System.currentTimeMillis(), true, connected,
                    gmForecastHeld, gmForecastLevel, emptyList(),
                    "CarPropertyManager is null (no VHAL read perms granted to this UID?)",
                )

            val probes = PROPS.map { (id, name) -> probeOne(context, pm, cpm, id, name) }
            val evReads = EV_TELEMETRY_NAMES.map { readEvTelemetry(context, pm, cpm, it) }

            Result(
                System.currentTimeMillis(), true, connected,
                gmForecastHeld, gmForecastLevel, probes, null, evReads,
            )
        } catch (e: Exception) {
            Result(
                System.currentTimeMillis(), featureAutomotive, false,
                gmForecastHeld, gmForecastLevel, emptyList(),
                "${e.javaClass.simpleName}: ${e.message}",
            )
        } finally {
            try { car?.let { it.javaClass.getMethod("disconnect").invoke(it) } } catch (_: Exception) {}
        }
    }

    private fun probeOne(
        context: Context,
        pm: PackageManager,
        cpm: Any,
        propertyId: Int,
        name: String,
    ): PropProbe {
        // getReadPermission/getWritePermission read the permission string straight
        // from the VHAL CarPropertyConfig. If the prop isn't exposed to us at all,
        // they typically return null or throw — we treat that as "unsupported".
        val readPerm = callPermGetter(cpm, "getReadPermission", propertyId)
        val writePerm = callPermGetter(cpm, "getWritePermission", propertyId)
        val supported = readPerm != null || writePerm != null ||
            configExists(cpm, propertyId)

        val readHeld = readPerm?.let {
            context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
        } ?: false
        val writeHeld = writePerm?.let {
            context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
        } ?: false

        var live: String? = null
        var note = ""
        if (supported && readHeld) {
            live = if (isInt32Vec(propertyId)) {
                readIntArrayProperty(cpm, propertyId)?.contentToString()
            } else {
                readIntProperty(cpm, propertyId)?.let { v ->
                    if (propertyId == BATTERY_PRECONDITIONING_STATUS)
                        "$v → ${decodePreconditioningStatus(v)}" else v.toString()
                }
            } ?: "(readable but value fetch failed)"
        } else if (supported && !readHeld) {
            note = "supported but read permission not held"
        } else {
            note = "not exposed to this UID"
        }

        return PropProbe(
            propertyId = propertyId,
            name = name,
            supported = supported,
            readPermission = readPerm,
            writePermission = writePerm,
            readPermissionHeld = readHeld,
            writePermissionHeld = writeHeld,
            readProtectionLevel = readPerm?.let { protectionLevelOf(pm, it) },
            writeProtectionLevel = writePerm?.let { protectionLevelOf(pm, it) },
            liveValue = live,
            note = note,
        )
    }

    /** Resolve a VehiclePropertyIds constant name to its int id (device-dependent). */
    private fun resolveVehiclePropertyId(name: String): Int? = try {
        Class.forName("android.car.VehiclePropertyIds").getField(name).getInt(null)
    } catch (_: Exception) {
        null
    }

    private fun readEvTelemetry(
        context: Context,
        pm: PackageManager,
        cpm: Any,
        name: String,
    ): EvRead {
        val id = resolveVehiclePropertyId(name)
            ?: return EvRead(name, null, null, false, null, null)
        val perm = callPermGetter(cpm, "getReadPermission", id)
        val held = perm?.let {
            context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
        } ?: false
        val value = if (held) {
            // Most EV telemetry is FLOAT; fall back to Int for anything that isn't.
            readFloatProperty(cpm, id)?.toString()
                ?: readIntProperty(cpm, id)?.toString()
                ?: "(readable, value fetch failed)"
        } else null
        return EvRead(name, id, perm, held, perm?.let { protectionLevelOf(pm, it) }, value)
    }

    private fun readFloatProperty(cpm: Any, propertyId: Int): Float? = try {
        cpm.javaClass
            .getMethod("getFloatProperty", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            .invoke(cpm, propertyId, 0) as? Float
    } catch (_: Exception) {
        null
    }

    private fun callPermGetter(cpm: Any, method: String, propertyId: Int): String? = try {
        cpm.javaClass.getMethod(method, Int::class.javaPrimitiveType)
            .invoke(cpm, propertyId) as? String
    } catch (_: Exception) {
        null
    }

    private fun configExists(cpm: Any, propertyId: Int): Boolean = try {
        cpm.javaClass.getMethod("getCarPropertyConfig", Int::class.javaPrimitiveType)
            .invoke(cpm, propertyId) != null
    } catch (_: Exception) {
        false
    }

    private fun readIntProperty(cpm: Any, propertyId: Int): Int? = try {
        cpm.javaClass
            .getMethod("getIntProperty", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            .invoke(cpm, propertyId, 0) as? Int   // area 0 = GLOBAL
    } catch (_: Exception) {
        null
    }

    /** VHAL property ids encode their value type in bits 16-23; 0x41 is INT32_VEC. */
    internal fun isInt32Vec(propertyId: Int): Boolean =
        propertyId and 0x00FF0000 == 0x00410000

    internal fun readIntArrayProperty(cpm: Any, propertyId: Int): IntArray? = try {
        cpm.javaClass
            .getMethod("getIntArrayProperty", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            .invoke(cpm, propertyId, 0) as? IntArray
    } catch (_: Exception) {
        null
    }

    /** Resolve a permission's protectionLevel to a human string via PackageManager. */
    private fun protectionLevelOf(pm: PackageManager, permission: String): String? = try {
        val info = pm.getPermissionInfo(permission, 0)
        // getProtection()/getProtectionFlags() are the non-deprecated split (API 28+).
        val baseStr = when (info.protection) {
            android.content.pm.PermissionInfo.PROTECTION_NORMAL -> "normal"
            android.content.pm.PermissionInfo.PROTECTION_DANGEROUS -> "dangerous"
            android.content.pm.PermissionInfo.PROTECTION_SIGNATURE -> "signature"
            android.content.pm.PermissionInfo.PROTECTION_INTERNAL -> "internal"
            else -> "base=0x${info.protection.toString(16)}"
        }
        val flags = info.protectionFlags
        val extras = buildString {
            if (flags and android.content.pm.PermissionInfo.PROTECTION_FLAG_PRIVILEGED != 0) append("|privileged")
            if (flags and android.content.pm.PermissionInfo.PROTECTION_FLAG_DEVELOPMENT != 0) append("|development")
            if (flags and android.content.pm.PermissionInfo.PROTECTION_FLAG_APPOP != 0) append("|appop")
            if (flags and android.content.pm.PermissionInfo.PROTECTION_FLAG_PREINSTALLED != 0) append("|preinstalled")
        }
        baseStr + extras
    } catch (_: PackageManager.NameNotFoundException) {
        "UNDECLARED(not on this device)"
    } catch (_: Exception) {
        null
    }

    // ── The supported hand-off: google.navigation charging-stop intent ──────────
    //
    // Per Google's "Maps for Android Automotive Intents" doc and confirmed in the
    // Maps 26.11 link parser (nag.java / nab.java): a charging waypoint must carry
    // BOTH a name and lat,long. Arrays are '|'-separated (%7C); coords use %2C.
    // A charging stop needs at least one waypoint plus a final destination, and
    // multi-destination trips open on the route-overview screen (the driver starts
    // navigation). Reaching a >=40 kW charger this way is what feeds
    // gm_maps_energy/forecast and wakes BevHeatManager.

    /**
     * Build the raw navigation URI with one charging-station waypoint.
     * Pure + side-effect free so it can be unit-tested.
     *
     * @param finalDestination free-form address or "lat,lng" for the trip end.
     * @param chargerLat,chargerLng the charger's coordinates.
     * @param chargerName required display name for the charging stop.
     * @param powerKw optional rated power in kW; omit (null) if unknown.
     */
    fun buildChargingStopIntentUri(
        finalDestination: String,
        chargerLat: Double,
        chargerLng: Double,
        chargerName: String,
        powerKw: Double? = null,
    ): String {
        require(finalDestination.isNotBlank()) { "finalDestination required" }
        require(chargerName.isNotBlank()) { "charging stops require a name" }
        val dest = Uri.encode(finalDestination).replace("%20", "+")
        val coord = "${fmt(chargerLat)}%2C${fmt(chargerLng)}"
        val nm = Uri.encode(chargerName).replace("%20", "+")
        val sb = StringBuilder("google.navigation:q=$dest")
        sb.append("&waypoints=$coord")
        sb.append("&waypoint_types=1")        // 1 = charging station
        sb.append("&waypoint_names=$nm")
        if (powerKw != null) sb.append("&waypoint_power_outputs_kw=${fmt(powerKw)}")
        return sb.toString()
    }

    private fun fmt(d: Double): String =
        if (d == d.toLong().toDouble()) d.toLong().toString() else d.toString()

    /** Build the actual Intent targeting Maps for Automotive. */
    fun buildChargingStopIntent(
        finalDestination: String,
        chargerLat: Double,
        chargerLng: Double,
        chargerName: String,
        powerKw: Double? = null,
    ): Intent = Intent(
        Intent.ACTION_VIEW,
        Uri.parse(
            buildChargingStopIntentUri(finalDestination, chargerLat, chargerLng, chargerName, powerKw),
        ),
    ).apply { setPackage("com.google.android.apps.maps") }

    /**
     * Launch the charging-stop navigation. Returns (launched, detail). Does nothing
     * destructive — it only asks Maps to plan a route. Call from an explicit UI action.
     */
    fun sendChargingStopToMaps(
        context: Context,
        finalDestination: String,
        chargerLat: Double,
        chargerLng: Double,
        chargerName: String,
        powerKw: Double? = null,
    ): Pair<Boolean, String> {
        val intent = buildChargingStopIntent(
            finalDestination, chargerLat, chargerLng, chargerName, powerKw,
        ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
        val resolved = intent.resolveActivity(context.packageManager)
        if (resolved == null) {
            return false to "No handler for com.google.android.apps.maps " +
                "(Google built-in not present or not the nav default). URI=${intent.data}"
        }
        return try {
            context.startActivity(intent)
            true to "launched ${intent.data} → $resolved"
        } catch (e: Exception) {
            false to "${e.javaClass.simpleName}: ${e.message?.take(140)}"
        }
    }
}
