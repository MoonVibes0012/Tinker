package com.tinker.app.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ApkReportTest {

    @Test
    fun `new report starts empty`() {
        val report = ApkReport()

        assertEquals("", report.packageName)
        assertEquals(0L, report.dexSizeBytes)
        assertTrue(report.nativeLibs.isEmpty())
        assertEquals(0, report.classCount)
        assertTrue(report.hotPaths.isEmpty())
        assertEquals(0f, report.portabilityScore)
    }

    @Test
    fun `hot path keeps call count default`() {
        val hotPath = HotPath(className = "com.example.Main", methodName = "run")

        assertEquals(0L, hotPath.callCount)
    }

    @Test
    fun `new T1 report starts with empty heuristics`() {
        val report = ApkReport()

        assertTrue(report.dexes.isEmpty())
        assertTrue(report.candidates.isEmpty())
        assertTrue(report.portability.isEmpty())
        assertEquals(0, report.dexCount)
        assertEquals(0, report.nativeLibCount)
    }

    @Test
    fun `selection key prefers canonical descriptor and falls back to full name`() {
        val withDescriptor = AppClassCandidate(
            descriptor = "Lcom/example/Outer\$Inner;",
            fullName = "com.example.Outer\$Inner",
            category = "plain",
        )
        assertEquals("Lcom/example/Outer\$Inner;", withDescriptor.selectionKey)
        assertTrue(withDescriptor.selectable)

        val legacy = AppClassCandidate(fullName = "com.example.Legacy", category = "plain")
        assertEquals("", legacy.descriptor)
        assertEquals("Lcom/example/Legacy;", legacy.selectionKey)
        assertTrue(legacy.selectable)

        val framework = AppClassCandidate(fullName = "androidx.foo.Bar", category = "framework")
        assertEquals(false, framework.selectable)

        val defaultPackage = HotCandidate(className = "Loader", fullName = "Loader")
        assertEquals("LLoader;", defaultPackage.selectionKey)
        val portability = PortabilityEntry(className = "Loader", fullName = "Loader")
        assertEquals("LLoader;", portability.selectionKey)
        val descriptorWithNoPackage = PortabilityEntry(
            className = "Loader",
            fullName = "Loader",
            descriptor = "LLoader;",
        )
        assertEquals("LLoader;", descriptorWithNoPackage.selectionKey)
    }
}
