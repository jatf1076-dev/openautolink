package com.openautolink.app.energy

import android.content.Context
import android.content.pm.PackageManager
import com.openautolink.app.diagnostics.CarPropertyEnumerator
import com.openautolink.app.diagnostics.CarPropertyEnumerator.PropertyEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Charge-prep (battery preconditioning / "DC fast charge soon") trigger for GM AAOS EVs.
 *
 * See docs/reference/gminfo/battery-preconditioning.md for the full reverse-engineering
 * notes. In short, the shipping GM Energy app triggers preconditioning two ways, both of
 * which need privileged/signature access OAL cannot hold as a Play-Console–installed app:
 *
 *   1. uProtocol/uBus RPC to entity "app.iv_bev" v1, method "StartBatteryPreconditioning"
 *      (needs gm.ultifi.permission.ACCESS_IV_BEV_SERVICE + uBus permissionLevel 4).
 *   2. A GM VHAL *vendor* request property carrying NO_ACTION=0 / OFF=1 / ON=2, which GM's
 *      vendor VHAL bridges to (1). Vendor writes normally require CAR_VENDOR_EXTENSION
 *      (signature|privileged).
 *
 * OAL reads EV telemetry over CarPropertyManager with *normal* CAR_ENERGY-class permissions
 * only. The one trigger path reachable without signature perms is a writable charge-prep
 * property, IF this vehicle's VHAL exposes one at an access level OAL is granted — an
 * empirical question this controller answers with [probe] rather than assuming.
 *
 * All android.car access is via reflection, matching [CarPropertyEnumerator] and
 * VehicleDataForwarderImpl, so this module needs no compile-time android.car dependency.
 */
object ChargePrepController {

    /** GM request-property value semantics (reverse-engineered; INT32). */
    const val VALUE_NO_ACTION = 0
    const val VALUE_OFF = 1
    const val VALUE_ON = 2

    /**
     * Candidate charge-prep request property IDs to write, most-specific first.
     *
     * 0x2140117B is the default propId of the GM app's HighVoltageDCFastChargeSoonRequest
     * (decompiled: default 557846907). It is a GM VENDOR property (group nibble 0x2), so a
     * write very likely needs CAR_VENDOR_EXTENSION, which OAL does not hold — [probe]
     * confirms on-vehicle whether it is actually visible/writable. Add further confirmed IDs
     * here. When none is writable, [requestChargePrep] refuses unless given an explicit id.
     */
    val CANDIDATE_REQUEST_PROPERTY_IDS: List<Int> = listOf(
        0x2140117B, // HighVoltageDCFastChargeSoonRequest (charge-soon / BEV heat request)
    )

    /**
     * GM HighVoltageBatteryPreconditioningStatus VHAL property (decompiled: default
     * 557846912 = 0x21401180). Read-only status; value maps to BatteryPreconditioningStatus.
     */
    const val PRECONDITIONING_STATUS_PROPERTY_ID = 0x21401180

    /**
     * EV property IDs OAL already reads (see VehicleDataForwarderImpl). Used to flag a
     * writable property as "energy-related" and to observe preconditioning effect.
     */
    private const val EV_BATTERY_AVERAGE_TEMPERATURE = 0x1160030E
    private val KNOWN_ENERGY_PROPERTY_IDS = setOf(
        0x11400F41, // EV_CHARGE_STATE
        0x11600309, // EV_BATTERY_LEVEL
        0x11600106, // INFO_EV_BATTERY_CAPACITY
        0x1160030C, // EV_BATTERY_INSTANTANEOUS_CHARGE_RATE
        0x1160030D, // EV_CURRENT_BATTERY_CAPACITY
        0x1160030E, // EV_BATTERY_AVERAGE_TEMPERATURE
        0x1120030A, // EV_CHARGE_PORT_OPEN
        0x1120030B, // EV_CHARGE_PORT_CONNECTED
        0x11400F43, // EV_CHARGE_TIME_REMAINING
        0x11600F40, // EV_CHARGE_PERCENT_LIMIT
        0x11600F3F, // EV_CHARGE_CURRENT_DRAW_LIMIT
    )

    data class Candidate(
        val propertyId: Int,
        val name: String,
        val access: String,
        val areaType: String,
        val valueType: String,
        val isVendor: Boolean,
    )

    data class Capability(
        val carConnected: Boolean,
        /** Writable (WRITE/READ_WRITE) properties that could plausibly drive charge prep. */
        val writableCandidates: List<Candidate>,
        /** True if any CANDIDATE_REQUEST_PROPERTY_IDS entry is present and writable. */
        val hasConfiguredWritable: Boolean,
        /** Whether the GM preconditioning-status property is visible for read-back. */
        val canReadStatus: Boolean,
        /** Whether battery temperature is readable, to observe preconditioning effect. */
        val canObserveBatteryTemp: Boolean,
        val note: String,
        val errorOrNull: String?,
    )

    sealed interface PrepResult {
        /** Write was accepted by the VHAL. Not proof the battery began conditioning — read status to confirm. */
        data class Sent(val propertyId: Int, val value: Int) : PrepResult
        /** No writable charge-prep property is configured or was supplied. */
        data class NoWritablePathAvailable(val detail: String) : PrepResult
        /** A write was attempted and the VHAL/permission layer rejected it. */
        data class Failed(val propertyId: Int?, val detail: String) : PrepResult
    }

    /** Request value for the GM charge-soon property. */
    fun valueFor(on: Boolean): Int = if (on) VALUE_ON else VALUE_OFF

    /**
     * Pure candidate-selection used by [probe]; a writable property is a candidate if it is a
     * vendor property, a known energy property, or an explicitly configured request id. Kept
     * separate so it is unit-testable without a live VHAL.
     */
    internal fun selectWritableCandidates(
        entries: List<PropertyEntry>,
        configuredIds: List<Int> = CANDIDATE_REQUEST_PROPERTY_IDS,
    ): List<PropertyEntry> = entries.filter { e ->
        val writable = e.access == "WRITE" || e.access == "READ_WRITE"
        writable && (e.isVendor || e.propertyId in KNOWN_ENERGY_PROPERTY_IDS || e.propertyId in configuredIds)
    }

    /**
     * Discover, on the real vehicle, whether OAL can reach a charge-prep trigger. Reuses the
     * existing [CarPropertyEnumerator] so we report what the VHAL actually grants, not a guess.
     */
    suspend fun probe(context: Context): Capability = withContext(Dispatchers.IO) {
        val enum = CarPropertyEnumerator.enumerate(context)
        if (enum.entries.isEmpty()) {
            return@withContext Capability(
                carConnected = enum.carConnected,
                writableCandidates = emptyList(),
                hasConfiguredWritable = false,
                canReadStatus = false,
                canObserveBatteryTemp = false,
                note = "Property enumeration returned nothing.",
                errorOrNull = enum.errorOrNull,
            )
        }
        val candidates = selectWritableCandidates(enum.entries).map {
            Candidate(it.propertyId, it.name, it.access, it.areaType, it.valueType, it.isVendor)
        }
        val hasConfigured = enum.entries.any {
            it.propertyId in CANDIDATE_REQUEST_PROPERTY_IDS &&
                (it.access == "WRITE" || it.access == "READ_WRITE")
        }
        val canStatus = enum.entries.any { it.propertyId == PRECONDITIONING_STATUS_PROPERTY_ID }
        val canTemp = enum.entries.any { it.propertyId == EV_BATTERY_AVERAGE_TEMPERATURE }
        val note = buildString {
            if (candidates.isEmpty()) {
                append(
                    "No writable charge-prep candidate visible to OAL. Triggering preconditioning " +
                        "likely needs GM signature/privileged access (uBus app.iv_bev or " +
                        "CAR_VENDOR_EXTENSION) that this app does not hold. "
                )
            } else {
                append(
                    "${candidates.size} writable candidate(s) found — inspect each on-vehicle to " +
                        "find which drives charge prep, then add its ID to " +
                        "CANDIDATE_REQUEST_PROPERTY_IDS. "
                )
            }
            if (canStatus) append("Preconditioning status property is visible for read-back. ")
            if (!canTemp) append("Battery temperature not readable, so prep effect can't be observed via temp.")
        }.trim()
        Capability(enum.carConnected, candidates, hasConfigured, canStatus, canTemp, note, null)
    }

    /**
     * Attempt to start/stop charge prep by writing the GM request property. Writes NO-op-safe
     * values (ON=2 / OFF=1). Returns a typed result and never claims an effect it can't see; a
     * [PrepResult.Sent] means only that the VHAL accepted the write.
     *
     * @param propertyId explicit property to write; defaults to the first confirmed id.
     */
    suspend fun requestChargePrep(
        context: Context,
        on: Boolean,
        propertyId: Int? = null,
    ): PrepResult = withContext(Dispatchers.IO) {
        val target = propertyId
            ?: CANDIDATE_REQUEST_PROPERTY_IDS.firstOrNull()
            ?: return@withContext PrepResult.NoWritablePathAvailable(
                "No charge-prep request property configured or supplied. Run probe() and pass a confirmed ID."
            )
        val value = valueFor(on)
        try {
            if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_AUTOMOTIVE)) {
                return@withContext PrepResult.Failed(target, "FEATURE_AUTOMOTIVE not available")
            }
            val carClass = Class.forName("android.car.Car")
            val car = carClass.getMethod("createCar", Context::class.java).invoke(null, context)
                ?: return@withContext PrepResult.Failed(target, "Car.createCar returned null")
            try { carClass.getMethod("connect").invoke(car) } catch (_: Exception) { /* may auto-connect */ }
            val propertyService = carClass.getField("PROPERTY_SERVICE").get(null) as String
            val pm = carClass.getMethod("getCarManager", String::class.java).invoke(car, propertyService)
                ?: return@withContext PrepResult.Failed(target, "CarPropertyManager null (no grant?)")
            // CarPropertyManager.setProperty(Class<E> clazz, int propId, int areaId, E value)
            val setProperty = pm.javaClass.getMethod(
                "setProperty",
                Class::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Any::class.java,
            )
            setProperty.invoke(pm, Integer::class.java, target, 0, Integer.valueOf(value))
            PrepResult.Sent(target, value)
        } catch (e: java.lang.reflect.InvocationTargetException) {
            val t = e.targetException
            PrepResult.Failed(target, "${t?.javaClass?.simpleName}: ${t?.message}")
        } catch (e: Exception) {
            PrepResult.Failed(target, "${e.javaClass.simpleName}: ${e.message}")
        }
    }
}
