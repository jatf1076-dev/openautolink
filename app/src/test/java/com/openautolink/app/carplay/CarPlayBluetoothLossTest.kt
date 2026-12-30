package com.openautolink.app.carplay

import android.app.Application
import com.openautolink.app.data.AppPreferences
import com.openautolink.app.transport.ProjectionConnectionPolicy
import com.shilapi.xcertplay.transport.BluetoothRfcommStreamException
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/** The real runtime loop, for a phone that draws CarPlay but never opens the accessory tunnel. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], application = Application::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
class CarPlayBluetoothLossTest {
    /** What the real Bluetooth stream reports; only its own module may construct it. */
    private val linkLost = BluetoothRfcommStreamException::class.java.declaredConstructors
        .first { it.parameterTypes.size == 3 }.newInstance(BluetoothRfcommStreamException.Operation.READ,
            BluetoothRfcommStreamException.Reason.READ_FAILED,
            IOException("bt socket closed, read return: -1")) as BluetoothRfcommStreamException

    private fun WirelessRuntimePolicyFixture.phone(rendering: () -> Boolean, bluetoothLost: Boolean) {
        val owner = Any()
        every { receiver.runtimeReady } answers { iterations.incrementAndGet(); false }
        every { receiver.renderedWirelessProjectionOwner(any()) } answers { if (rendering()) owner else null }
        every { receiver.renderedSessionEnded } returns false
        if (bluetoothLost) {
            every { channel.recv(any()) } throws linkLost
            every { channel.close() } answers { bootstrapRetired.set(true); throw linkLost }
        } else every { channel.recv(any()) } answers { Thread.sleep(5); null }
    }
    private fun WirelessRuntimePolicyFixture.start() = thread { runCatching { runtime.run() } }
    private fun await(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!condition() && System.nanoTime() < deadline) Thread.sleep(5)
        assertTrue(what, condition())
    }
    private fun fixture(test: (WirelessRuntimePolicyFixture) -> Unit) {
        val policy = ProjectionConnectionPolicy().apply { observe(false) }
        mockkObject(AppPreferences.Companion)
        every { AppPreferences.getInstance(any()) } returns mockk { every { projectionConnectionPolicy } returns policy }
        try { WirelessRuntimePolicyFixture(RuntimeEnvironment.getApplication()).use(test) }
        finally { unmockkObject(AppPreferences.Companion) }
    }

    @Test fun losingBluetoothKeepsAPictureThatIsStillPlaying_untilThePhoneItselfLeaves() = fixture { f ->
        f.phone(rendering = { true }, bluetoothLost = true)
        val run = f.start()
        await("Bluetooth link retires: ${f.failure.get()} ${f.lastStatus.get()}") { f.bootstrapRetired.get() }
        run.join(1_000)
        assertNull(f.failure.get())
        assertTrue("CarPlay keeps running over Wi-Fi", run.isAlive)
        every { f.receiver.renderedSessionEnded } returns true
        run.join(5_000)
        assertFalse(run.isAlive)
        assertNull(f.failure.get())
    }

    @Test fun losingBluetoothBeforeAnyPictureStillFails() = fixture { f ->
        f.phone(rendering = { false }, bluetoothLost = true)
        val run = f.start()
        run.join(10_000)
        assertFalse(run.isAlive)
        assertSame(linkLost, f.failure.get())
    }

    @Test fun aPhoneThatLeavesWifiEndsTheSessionInsteadOfWaitingForTheStartupLimit() = fixture { f ->
        f.phone(rendering = { true }, bluetoothLost = false)
        val run = f.start()
        await("loop runs: ${f.failure.get()} ${f.lastStatus.get()}") { f.iterations.get() > 5 }
        every { f.receiver.renderedSessionEnded } returns true
        run.join(5_000)
        assertFalse(run.isAlive)
        assertNull(f.failure.get())
    }

    @Test fun finishingAfterBluetoothIsLostReturnsLikeADropAndNamesThePhoneToRedial() = fixture { f ->
        f.phone(rendering = { true }, bluetoothLost = true)
        val run = f.start()
        await("Bluetooth link retires: ${f.failure.get()} ${f.lastStatus.get()}") { f.bootstrapRetired.get() }
        assertEquals("AA:BB:CC:DD:EE:10", f.runtime.phoneBluetoothAddress)
        f.runtime.finish()
        run.join(5_000)
        assertFalse(run.isAlive)
        assertNull(f.failure.get())
    }
}
