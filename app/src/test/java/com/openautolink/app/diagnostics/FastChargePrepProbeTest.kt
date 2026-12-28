package com.openautolink.app.diagnostics

import android.app.Application
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Pure-logic tests for FastChargePrepProbe. These run in CI with no head unit:
 * they cover the google.navigation charging-stop URI contract and the GM
 * BatteryPreconditioningStatus enum decode. The live VHAL probe (run()) needs a
 * real car and is exercised from the Debug tab, not here.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32, 34], manifest = Config.NONE, application = Application::class)
class FastChargePrepProbeTest {

    @Test
    fun chargingStopUri_hasNameCoordAndType_perGoogleContract() {
        val uri = FastChargePrepProbe.buildChargingStopIntentUri(
            finalDestination = "Port Macquarie NSW",
            chargerLat = -32.9599188,
            chargerLng = 151.6240806,
            chargerName = "ChargePoint Charging Station",
            powerKw = 150.0,
        )
        // final destination, space encoded as '+'
        assertTrue(uri.startsWith("google.navigation:q=Port+Macquarie+NSW"))
        // coordinates comma-encoded as %2C
        assertTrue(uri.contains("&waypoints=-32.9599188%2C151.6240806"))
        // type 1 marks a charging station, and the name is mandatory + encoded
        assertTrue(uri.contains("&waypoint_types=1"))
        assertTrue(uri.contains("&waypoint_names=ChargePoint+Charging+Station"))
        // power in kW
        assertTrue(uri.contains("&waypoint_power_outputs_kw=150"))
    }

    @Test
    fun chargingStopUri_omitsPower_whenUnknown() {
        val uri = FastChargePrepProbe.buildChargingStopIntentUri(
            finalDestination = "Home",
            chargerLat = 42.33,
            chargerLng = -83.04,
            chargerName = "EVgo",
            powerKw = null,
        )
        assertFalse(uri.contains("waypoint_power_outputs_kw"))
        assertTrue(uri.contains("&waypoint_types=1"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun chargingStopUri_rejectsBlankChargerName() {
        // A charging waypoint with no name is a malformed intent per the Maps parser.
        FastChargePrepProbe.buildChargingStopIntentUri(
            finalDestination = "Home",
            chargerLat = 1.0, chargerLng = 2.0, chargerName = "   ",
        )
    }

    @Test
    fun builtIntent_targetsMapsPackageAndActionView() {
        val intent = FastChargePrepProbe.buildChargingStopIntent(
            finalDestination = "Home",
            chargerLat = 1.0, chargerLng = 2.0, chargerName = "EVgo", powerKw = 50.0,
        )
        assertEquals(android.content.Intent.ACTION_VIEW, intent.action)
        assertEquals("com.google.android.apps.maps", intent.`package`)
        assertTrue(intent.dataString!!.startsWith("google.navigation:q=Home"))
    }

    @Test
    fun preconditioningStatus_decodesGmEnum() {
        // Values from w3.b in Charge Assist (com.gm.energyassist).
        assertEquals("NO_ACTION", FastChargePrepProbe.decodePreconditioningStatus(0))
        assertEquals("INACTIVE", FastChargePrepProbe.decodePreconditioningStatus(1))
        assertEquals("ACTIVE", FastChargePrepProbe.decodePreconditioningStatus(2))
        assertEquals("PERFORMANCE_LIMITED", FastChargePrepProbe.decodePreconditioningStatus(3))
        assertEquals("BATTERY_AT_TARGET", FastChargePrepProbe.decodePreconditioningStatus(4))
        assertEquals("DISABLED", FastChargePrepProbe.decodePreconditioningStatus(5))
        assertTrue(FastChargePrepProbe.decodePreconditioningStatus(9).startsWith("UNKNOWN"))
    }

    @Test
    fun statusProperty_isVendorGroup() {
        // 0x2xxxxxxx = VENDOR group → needs CAR_VENDOR_EXTENSION unless GM remapped it.
        val group = (FastChargePrepProbe.BATTERY_PRECONDITIONING_STATUS.toLong() and 0xF0000000L) ushr 28
        assertEquals(0x2L, group)
    }

    @Test
    fun chargingDestinationProperties_areIntVectors_othersAreScalar() {
        assertTrue(FastChargePrepProbe.isInt32Vec(FastChargePrepProbe.NEXT_CHARGING_DESTINATION_COORDINATES))
        assertTrue(FastChargePrepProbe.isInt32Vec(FastChargePrepProbe.NEXT_CHARGING_DESTINATION_INFORMATION1))
        assertFalse(FastChargePrepProbe.isInt32Vec(FastChargePrepProbe.BATTERY_PRECONDITIONING_STATUS))
        assertFalse(FastChargePrepProbe.isInt32Vec(FastChargePrepProbe.CHARGER_SYSTEM_STATUS))
        assertFalse(FastChargePrepProbe.isInt32Vec(FastChargePrepProbe.SYSTEM_POWER_MODE))
    }

    class FakePropertyManager {
        fun getIntArrayProperty(propertyId: Int, areaId: Int): IntArray {
            check(propertyId == FastChargePrepProbe.NEXT_CHARGING_DESTINATION_COORDINATES && areaId == 0)
            return intArrayOf(12, -34)
        }
    }

    @Test
    fun readIntArrayProperty_returnsAllElements_andNullOnFailure() {
        val cpm = FakePropertyManager()
        assertArrayEquals(
            intArrayOf(12, -34),
            FastChargePrepProbe.readIntArrayProperty(cpm, FastChargePrepProbe.NEXT_CHARGING_DESTINATION_COORDINATES),
        )
        assertNull(FastChargePrepProbe.readIntArrayProperty(cpm, FastChargePrepProbe.SYSTEM_POWER_MODE))
    }
}
