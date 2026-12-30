package com.openautolink.app.ui.projection

import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.pm.PackageManager
import android.net.VpnService
import androidx.lifecycle.viewModelScope
import com.openautolink.app.carplay.*
import com.openautolink.app.data.AppPreferences
import com.openautolink.app.data.CarPlaySettings
import com.openautolink.app.input.IgnitionMonitor
import com.openautolink.app.session.SessionManager
import com.openautolink.app.session.SessionState
import com.openautolink.app.transport.PhoneDiscovery
import com.openautolink.app.transport.bluetooth.AaWirelessBtControl
import com.openautolink.app.ui.settings.CarPlayMfiAssetBootstrap
import com.openautolink.carplaylab.SavedWifiPassword
import com.shilapi.xcertplay.media.CarPlayVideoQualification
import com.shilapi.xcertplay.media.VideoDecoderProbe
import com.shilapi.xcertplay.mfi.LocalMfiAuthenticationClient
import io.mockk.*
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/** A dropped session through the real ViewModel, coordinator and reconnect admission. Only the platform,
 * Android Auto and the first phone runtime are fixtures. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], manifest = Config.NONE, application = Application::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@OptIn(ExperimentalCoroutinesApi::class)
class CarPlayDropReconnectWiringTest {
    @get:org.junit.Rule val temp = org.junit.rules.TemporaryFolder()
    private val main = StandardTestDispatcher()
    private val storeJob = SupervisorJob()
    private val log = CopyOnWriteArrayList<String>()
    /** A phone with Bluetooth off: dialing it hangs until the socket is closed. */
    @Volatile private var dialing: () -> Unit = {}
    @Volatile private var phoneBluetoothOn = false
    private lateinit var vm: ProjectionViewModel
    private val coordinator get() = ProjectionViewModel::class.java.getDeclaredField("carPlayCoordinator")
        .apply { isAccessible = true }.get(vm) as CarPlayCoordinator

    /** [step] is how much retry time passes every 2 ms; the runtime threads work in real time. */
    private fun await(what: String, step: Long = 100, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (!condition() && System.nanoTime() < deadline) {
            main.scheduler.advanceTimeBy(step)
            main.scheduler.runCurrent()
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(2)
        }
        assertTrue("$what state=${vm.carPlayState.value} log=$log", condition())
    }

    private fun setup() = runBlocking {
        Dispatchers.setMain(main)
        val phone = mockk<BluetoothDevice>(relaxed = true) {
            every { address } returns "AA:BB:CC:DD:EE:10"
            every { bondState } returns BluetoothDevice.BOND_BONDED
            every { createRfcommSocketToServiceRecord(any()) } answers {
                val closed = CountDownLatch(1)
                mockk<BluetoothSocket>(relaxed = true) {
                    val open = phoneBluetoothOn
                    every { isConnected } returns open
                    every { connect() } answers {
                        dialing()
                        if (open) return@answers
                        closed.await(30, TimeUnit.SECONDS)
                        throw java.io.IOException("read failed, socket might closed or timeout")
                    }
                    every { close() } answers { closed.countDown() }
                }
            }
        }
        val adapter = mockk<BluetoothAdapter>(relaxed = true) {
            every { isEnabled } returns true
            every { bondedDevices } returns setOf(phone)
            every { getRemoteDevice(any<String>()) } returns phone
        }
        val bluetooth = mockk<BluetoothManager>(relaxed = true) { every { this@mockk.adapter } returns adapter }
        val app = spyk(RuntimeEnvironment.getApplication()) {
            every { getSystemService(BluetoothManager::class.java) } returns bluetooth
            every { checkSelfPermission(any()) } returns PackageManager.PERMISSION_GRANTED
        }
        val store = androidx.datastore.preferences.core.PreferenceDataStoreFactory.create(
            scope = CoroutineScope(Dispatchers.IO + storeJob),
            produceFile = { java.io.File(temp.root, "settings.preferences_pb") })
        val preferences = AppPreferences::class.java.getDeclaredConstructor(androidx.datastore.core.DataStore::class.java)
            .apply { isAccessible = true }.newInstance(store)
        mockkObject(AppPreferences.Companion, SessionManager.Companion, PhoneDiscovery.Companion,
            CarPlaySessionLeases.Companion, AaWirelessBtControl, IgnitionMonitor,
            com.openautolink.app.diagnostics.DiagnosticLog)
        mockkConstructor(SavedWifiPassword::class, CarPlayMfiAssetBootstrap::class)
        mockkObject(LocalMfiAuthenticationClient.Companion)
        every { LocalMfiAuthenticationClient.load(any(), any()) } returns mockk(relaxed = true)
        every { anyConstructed<CarPlayMfiAssetBootstrap>().install() } returns CarPlayMfiAssetBootstrap.Result.NOT_BUNDLED
        every { anyConstructed<SavedWifiPassword>().load() } returns "fixture-password"
        every { com.openautolink.app.diagnostics.DiagnosticLog.i("carplay", any()) } answers { log.add(secondArg()); Unit }
        every { AppPreferences.getInstance(any()) } returns preferences
        preferences.setDirectTransport(AppPreferences.DIRECT_TRANSPORT_WPP)
        val nic = java.net.NetworkInterface.getNetworkInterfaces().toList().first { n ->
            n.isUp && !n.isLoopback && n.inetAddresses.toList().any { it is java.net.Inet4Address }
        }
        preferences.setCarPlaySettings(CarPlaySettings(interfaceName = nic.name, networkFamily = "ipv4", enabled = true, connectionMode = "wireless",
            phoneAddress = "AA:BB:CC:DD:EE:10", receiverAddress = "A4:B1:C2:D3:E4:F5", ssid = "fixture",
            autoScale = false, autoResolution = false, fitToWindow = false, resolution = "720p", videoCodec = "h264"))
        val owner = mockk<AndroidAutoOwnerReceipt> { every { matches(any()) } returns true }
        val session = mockk<SessionManager>(relaxed = true) {
            every { sessionState } returns MutableStateFlow(SessionState.IDLE)
            every { transportMode } returns MutableStateFlow(AppPreferences.DIRECT_TRANSPORT_WPP)
            every { reconnectAttempt } returns MutableStateFlow(0)
            every { wakeEvents } returns MutableSharedFlow()
            every { callState } returns null
            every { externalUsbTransport } returns false
            every { admittedWppPeer() } returns null
            every { projectionOwnerReceipt() } returns owner
            coEvery { stopForAutomaticCarPlay(any()) } answers { firstArg<() -> Boolean>().invoke() }
        }
        every { SessionManager.getInstance(any(), any(), any()) } returns session
        val discovery = mockk<PhoneDiscovery>(relaxed = true) {
            every { phones } returns MutableStateFlow(emptyList())
            every { isSweeping } returns MutableStateFlow(false)
            every { sweepProgress } returns MutableStateFlow("")
        }
        every { PhoneDiscovery.getInstance(any()) } returns discovery
        // The car reports lost protection while OAL stops its own service.
        every { CarPlaySessionLeases.forContext(any()) } returns CarPlaySessionLeaseSource {
            object : CarPlaySessionLease {
                private var lost: () -> Unit = {}
                override fun onProtectionLost(callback: () -> Unit) { lost = callback }
                override fun releaseAndAwait() = lost()
            }
        }
        every { IgnitionMonitor.isOffOrLocked() } returns false
        coEvery { AaWirelessBtControl.retireForCarPlay() } just Runs
        every { AaWirelessBtControl.currentAdvertiserForAutomaticRetirement() } returns null
        mockkObject(CarPlayVideoQualification)
        every { CarPlayVideoQualification.androidProbe() } returns VideoDecoderProbe { "fixture-avc" }
        mockkStatic(VpnService::class)
        every { VpnService.prepare(any()) } returns null
        vm = ProjectionViewModel(app)
        vm.onCarPlaySurfaceAvailable(mockk { every { isValid } returns true })
    }

    @Volatile private var loseBluetooth: () -> Unit = {}

    /** One working session that ends when released. */
    private fun play(): CountDownLatch {
        val drop = CountDownLatch(1)
        assertTrue(coordinator.connect(true) { report ->
            object : CarPlayRuntime {
                override val phoneBluetoothAddress = "AA:BB:CC:DD:EE:10"
                override fun run() {
                    report("media stage=video-first-frame-confirmed count=1")
                    loseBluetooth = { report(CARPLAY_BLUETOOTH_ENDED) }
                    drop.await()
                }
                override fun finish() { drop.countDown() }
                override fun cancel() {}
                override fun close() { drop.countDown() }
            }
        })
        await("CarPlay plays") { vm.carPlayState.value.evidence.videoRendered }
        return drop
    }

    @Test fun aDroppedSessionReallyStartsANewConnection() {
        setup()
        val drop = play()
        val first = vm.carPlayState.value.attemptId
        drop.countDown()
        await("a new connection starts") { vm.carPlayState.value.attemptId > first }
        assertTrue(log.toString(), log.any { it.startsWith("CarPlay reconnect attempt 1 of") })
    }

    @Test fun aTryThatHangsIsReplacedByTheNextOne() {
        val dialed = java.util.concurrent.atomic.AtomicInteger()
        dialing = { dialed.incrementAndGet() }
        setup()
        play().countDown()
        await("try 1 reaches the phone", step = 10) { dialed.get() == 1 }
        val hanging = vm.carPlayState.value
        assertTrue(hanging.toString(), hanging.busy)
        await("try 2 reaches the phone", step = 10) { dialed.get() == 2 }
        assertTrue(vm.carPlayState.value.attemptId > hanging.attemptId)
        assertTrue(log.toString(), log.any { it.startsWith("CarPlay reconnect attempt 2 of") })
        assertFalse(log.toString(), log.any { it.contains("result=stopped") })
    }

    @Test fun turningThePhonesBluetoothOffAndOnKeepsCarPlayUntilItIsBack_thenReconnects() {
        val dialed = java.util.concurrent.atomic.AtomicInteger()
        dialing = { dialed.incrementAndGet() }
        setup()
        play()
        val first = vm.carPlayState.value.attemptId
        loseBluetooth()
        await("the missing phone is dialed again") { dialed.get() == 3 }
        assertTrue("CarPlay plays on", vm.carPlayState.value.evidence.videoRendered)
        assertEquals(first, vm.carPlayState.value.attemptId)
        phoneBluetoothOn = true
        await("CarPlay makes room") { vm.carPlayBluetoothRestart.value == first && vm.carPlayReconnectAttempt.value == 1 }
        await("a new connection starts") { vm.carPlayState.value.attemptId > first }
        assertTrue(log.toString(), log.any { it.startsWith("CarPlay reconnect attempt 1 of") })
    }

    @Test fun stopIsNotUndone() {
        setup()
        play()
        val first = vm.carPlayState.value.attemptId
        vm.stopCarPlay()
        await("stops") { !vm.carPlayState.value.busy }
        repeat(100) { main.scheduler.advanceTimeBy(100); main.scheduler.runCurrent(); Thread.sleep(1) }
        assertEquals(first, vm.carPlayState.value.attemptId)
        assertFalse(log.toString(), log.any { it.contains("reconnect attempt") })
    }

    @After fun cleanup() {
        if (::vm.isInitialized) {
            val job = vm.viewModelScope.coroutineContext[Job]!!
            job.cancel()
            await("ViewModel retires") { job.isCompleted }
            val retired = CountDownLatch(1)
            if (vm.carPlayState.value.selected) coordinator.returnToAndroidAuto { retired.countDown() } else retired.countDown()
            assertTrue(retired.await(15, TimeUnit.SECONDS))
            coordinator.close()
        }
        runBlocking { storeJob.cancelAndJoin() }
        unmockkAll(); Dispatchers.resetMain()
    }
}
