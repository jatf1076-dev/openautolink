package com.openautolink.app.chargeprep

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.openautolink.app.data.AppPreferences
import com.openautolink.app.navigation.ChargingStationDetails
import com.openautolink.app.navigation.EnergyAtDistance
import com.openautolink.app.navigation.VehicleEnergyForecast
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32, 34], application = Application::class, qualifiers = "w1200dp-h800dp-land-mdpi")
class ChargePrepReminderTest {
    @get:Rule val compose = createComposeRule()
    private val app = ApplicationProvider.getApplicationContext<Application>()

    @After fun reset() = runBlocking {
        ChargePrepReminder.reset()
        ChargePrepMute.endRoute()
        CarNavigationFocus.setManagerForTest(null)
        AppPreferences.getInstance(app).setChargePrepReminder(false)
    }

    private fun forecast(minutes: Int, watts: Int = 150_000, at: Long = 1_000) = VehicleEnergyForecast(
        energyAtNextStop = EnergyAtDistance(50_000, 20_000, minutes * 60),
        nextChargingStop = ChargingStationDetails(0, watts, 0), receivedAtElapsedMs = at)

    private fun show(tempC: () -> Float? = { 0f }, forecast: () -> VehicleEnergyForecast?) {
        runBlocking { AppPreferences.getInstance(app).setChargePrepReminder(true) }
        compose.setContent {
            ChargePrepReminderBanner("1 Main St", forecast(), now = { 2_000 }, outsideTempC = tempC, drive = { 1 })
        }
        // The setting loads asynchronously, and the wait for it uses the same clock.
        repeat(5) {
            Thread.sleep(50)
            compose.waitForIdle()
        }
    }

    private fun advance(ms: Long) {
        compose.mainClock.advanceTimeBy(ms)
        compose.waitForIdle()
    }

    @Test
    fun coldWeatherRemindsAnHourAhead() {
        assertEquals(3_600, ChargePrepReminder.leadSeconds(-20f))
        assertEquals("20°F", 3_600, ChargePrepReminder.leadSeconds(-6.67f))
        assertEquals("21°F", 1_800, ChargePrepReminder.leadSeconds(-6.1f))
        assertEquals(1_800, ChargePrepReminder.leadSeconds(25f))
        assertEquals(1_800, ChargePrepReminder.leadSeconds(null))
        assertEquals(1_800, ChargePrepReminder.leadSeconds(Float.NaN))
    }

    @Test
    fun onlyAFreshFastChargerWithAnArrivalTimeCounts() {
        assertEquals(1_200, ChargePrepReminder.secondsToCharger(forecast(20), 2_000))
        assertEquals(1_200, ChargePrepReminder.secondsToCharger(forecast(20, watts = 40_000), 2_000))
        assertNull(ChargePrepReminder.secondsToCharger(forecast(20, watts = 19_200), 2_000))
        assertNull(ChargePrepReminder.secondsToCharger(forecast(20), 500_000))
        assertNull(ChargePrepReminder.secondsToCharger(forecast(0), 2_000))
        assertNull(ChargePrepReminder.secondsToCharger(null, 2_000))
    }

    @Test
    fun anAnswerLastsUntilTheNextCharger() {
        assertFalse(ChargePrepReminder.isDue("a", 1_900, 1_800))
        assertTrue(ChargePrepReminder.isDue("a", 1_800, 1_800))
        assertFalse("too close to matter", ChargePrepReminder.isDue("a", 200, 1_800))
        ChargePrepReminder.answer("a", 1_800)
        assertFalse(ChargePrepReminder.isDue("a", 1_750, 1_800))
        assertFalse("traffic", ChargePrepReminder.isDue("a", 2_000, 3_600))
        assertFalse(ChargePrepReminder.isDue("a", 30, 1_800))
        assertTrue("next charger on the same trip", ChargePrepReminder.isDue("a", 1_500, 1_800))
        ChargePrepReminder.answer("a", 1_500)
        assertTrue("another route or drive", ChargePrepReminder.isDue("b", 1_500, 1_800))
    }

    @Test
    fun appearsOnceTheChargerIsCloseEnoughAndOpensTheChargingApp() {
        var minutes by mutableStateOf(45)
        show { forecast(minutes) }
        advance(20_000)
        compose.onNodeWithTag("chargePrepReminder").assertDoesNotExist()
        minutes = 29
        advance(20_000)
        compose.onNodeWithText("Fast charger in 29 min. Start fast charge prep?").assertIsDisplayed()
        compose.onNodeWithTag("chargePrepReminderOpen").performClick()
        assertEquals(CarChargingLaunchActivity::class.java.name,
            shadowOf(app).nextStartedActivity.component?.className)
        minutes = 27
        advance(20_000)
        compose.onNodeWithTag("chargePrepReminder").assertDoesNotExist()
    }

    @Test
    fun coldReminderStaysThroughAGapAndCanBeDismissed() {
        var current by mutableStateOf<VehicleEnergyForecast?>(forecast(45))
        show(tempC = { -10f }) { current }
        advance(20_000)
        compose.onNodeWithTag("chargePrepReminder").assertIsDisplayed()
        current = null
        advance(20_000)
        compose.onNodeWithTag("chargePrepReminder").assertIsDisplayed()
        compose.onNodeWithTag("chargePrepReminderDismiss").performClick()
        current = forecast(40)
        advance(20_000)
        compose.onNodeWithTag("chargePrepReminder").assertDoesNotExist()
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test
    fun staysQuietWhileTheCarsMapsNavigates() {
        val focus = FakeFocus(listOf(ChargePrepHandoff.MAPS_PACKAGE))
        CarNavigationFocus.setManagerForTest(focus)
        show { forecast(20) }
        advance(20_000)
        compose.onNodeWithTag("chargePrepReminder").assertDoesNotExist()
        // Opening another route planner, for example, closes the car's route.
        focus.owners = emptyList()
        advance(5_000)
        compose.onNodeWithTag("chargePrepReminder").assertIsDisplayed()
    }

    @Test
    fun staysOffUnlessTurnedOn() {
        compose.setContent {
            ChargePrepReminderBanner("1 Main St", forecast(20), now = { 2_000 }, outsideTempC = { 0f }, drive = { 1 })
        }
        advance(30_000)
        compose.onNodeWithTag("chargePrepReminder").assertDoesNotExist()
    }
}
