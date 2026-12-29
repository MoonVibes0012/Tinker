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
}
