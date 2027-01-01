package com.tinker.app.modbridge

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Tes JVM Rev G — aset SDK Modbridge (snippet + README + example) tersedia & lengkap. */
class ModbridgeSdkAssetsTest {

    private val dir = File("src/main/assets/modbridge/sdk")

    @Test fun sdkFilesExist() {
        assertTrue(File(dir, "TinkerModBridge.kt").isFile)
        assertTrue(File(dir, "README.md").isFile)
        assertTrue(File(dir, "example/ExampleModbridgeProvider.kt").isFile)
        assertTrue(File(dir, "example/ExampleConsumer.kt").isFile)
    }

    @Test fun readmeCoversManifestProviderObserveAndContract() {
        val readme = File(dir, "README.md").readText()
        assertTrue(readme.contains("com.tinker.permission.MODBRIDGE"))
        assertTrue(readme.contains("com.tinker.modbridge.schema"))
        assertTrue(readme.contains("android:authorities=\"\${applicationId}.tinker.modbridge\""))
        assertTrue(readme.contains("TinkerModBridgeProvider"))
        assertTrue(readme.contains("TinkerModBridge.observe"))
        assertTrue(readme.contains("/ping"))
        assertTrue(readme.contains("/schema"))
        assertTrue(readme.contains("/toggles"))
        assertTrue(readme.contains("signature"))
    }

    @Test fun sdkBaseClassDocumentsThreadSafetyAndObservation() {
        val kt = File(dir, "TinkerModBridge.kt").readText()
        assertTrue(kt.contains("abstract class TinkerModBridgeProvider"))
        assertTrue(kt.contains("synchronized(lock)"))
        assertTrue(kt.contains("notifyChange"))
        assertTrue(kt.contains("StateFlow"))
        assertTrue(kt.contains("fun observe("))
        assertTrue(kt.contains("Thread-safe"))
        // Referensi SDK tidak membuka jalur memory/hooking (hanya disclaimer di komentar).
        assertTrue(!kt.contains("ProcessBuilder"))
        assertTrue(!kt.contains("Runtime.getRuntime"))
    }
}
