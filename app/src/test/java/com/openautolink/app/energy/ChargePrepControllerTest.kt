package com.openautolink.app.energy

import com.openautolink.app.diagnostics.CarPropertyEnumerator.PropertyEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure, VHAL-free coverage of charge-prep candidate selection and request value semantics. */
class ChargePrepControllerTest {

    private fun entry(
        id: Int,
        access: String,
        isVendor: Boolean = false,
        name: String = "0x${id.toString(16)}",
    ) = PropertyEntry(id, name, access, "ON_CHANGE", "GLOBAL", "INT32", isVendor)

    @Test fun requestValuesMatchGmEnum() {
        assertEquals(ChargePrepController.VALUE_ON, ChargePrepController.valueFor(true))
        assertEquals(ChargePrepController.VALUE_OFF, ChargePrepController.valueFor(false))
        assertEquals(2, ChargePrepController.VALUE_ON)
        assertEquals(1, ChargePrepController.VALUE_OFF)
        assertEquals(0, ChargePrepController.VALUE_NO_ACTION)
    }

    @Test fun writableVendorPropertyIsCandidate() {
        val entries = listOf(entry(0x21000001, "READ_WRITE", isVendor = true))
        val got = ChargePrepController.selectWritableCandidates(entries, configuredIds = emptyList())
        assertEquals(1, got.size)
        assertEquals(0x21000001, got.first().propertyId)
    }

    @Test fun readOnlyVendorPropertyIsNotCandidate() {
        val entries = listOf(entry(0x21000001, "READ", isVendor = true))
        assertTrue(ChargePrepController.selectWritableCandidates(entries, emptyList()).isEmpty())
    }

    @Test fun writableKnownEnergyPropertyIsCandidate() {
        // EV_CHARGE_PERCENT_LIMIT, writable
        val entries = listOf(entry(0x11600F40, "READ_WRITE"))
        assertEquals(1, ChargePrepController.selectWritableCandidates(entries, emptyList()).size)
    }

    @Test fun writableUnrelatedNonVendorPropertyIsIgnored() {
        // PERF_VEHICLE_SPEED — writable but neither vendor nor energy-related
        val entries = listOf(entry(0x11600207, "WRITE"))
        assertTrue(ChargePrepController.selectWritableCandidates(entries, emptyList()).isEmpty())
    }

    @Test fun explicitlyConfiguredWritableIdIsCandidateEvenIfUnknown() {
        val custom = 0x15ABCDEF
        val entries = listOf(entry(custom, "WRITE"))
        assertFalse(ChargePrepController.selectWritableCandidates(entries, emptyList()).any { it.propertyId == custom })
        assertEquals(1, ChargePrepController.selectWritableCandidates(entries, listOf(custom)).size)
    }
}
