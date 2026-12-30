package com.openautolink.app.carplay

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

class WirelessBootstrapFailureContractTest {
    private val source: String = generateSequence(File(System.getProperty("user.dir"))) { it.parentFile }
        .map { File(it, "app/src/main/java/com/openautolink/app/carplay/OalCarPlayRuntime.kt") }
        .first { it.isFile }.readText()

    /** Some phones draw CarPlay without ever finishing accessory setup, then turn Bluetooth off. */
    @Test fun onlyAReadyRuntimeOrTheExactRenderedSessionOutlivesBluetooth() {
        assertTrue(Regex("""fun survivesWithoutBluetooth\(\) = projection\.runtimeReady \|\|\s*deadline\.retain\(projection\.renderedWirelessProjectionOwner\(\)\)""")
            .containsMatchIn(source))
    }

    @Test fun bootstrapIoFailureHandsOffOnlyWhatOutlivesBluetooth() {
        val catch = source.substringAfter("val frame = try { bootstrap.recv(1000) }")
            .substringBefore("if (frame != null")
        assertTrue("A failed Bluetooth link must still end an attempt that has nothing on screen",
            Regex("""catch \(failure: java\.io\.IOException\) \{\s*if \(projection\.renderedSessionEnded\) break\s*if \(!survivesWithoutBluetooth\(\)\) throw failure\s*status\([^)]*\)\s*handOffBootstrap\(\)\s*continue\s*}""").containsMatchIn(catch))
    }

    @Test fun earlyBootstrapCloseKeepsTheOriginalReadinessRequirement() {
        assertTrue("A closed bootstrap with no qualified accessory runtime is not proof of handoff",
            Regex("""if \(bootstrap\.isClosed\) \{\s*check\(survivesWithoutBluetooth\(\)\)\s*\{[^}]*}\s*status\([^)]*\)\s*handOffBootstrap\(\)\s*}""").containsMatchIn(source))
    }
}
