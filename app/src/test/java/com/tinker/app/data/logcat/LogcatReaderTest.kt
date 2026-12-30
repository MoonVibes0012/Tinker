package com.tinker.app.data.logcat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File

class LogcatReaderTest {

    @Test
    fun `logcat command is threadtime filtered by pid`() {
        assertEquals(
            listOf("logcat", "-v", "threadtime", "--pid=1234"),
            LogcatReader.logcatCommand(1234),
        )
    }

    @Test
    fun `logcat diagnostic lines are not ingested as log`() {
        assertTrue(LogcatReader.isLogcatProcessMessage("logcat: Permission denied"))
        assertTrue(LogcatReader.isLogcatProcessMessage("java.lang.SecurityException: Permission Denial: reading logs"))
        assertFalse(LogcatReader.isLogcatProcessMessage("12-30 10:00:00.001 1 1 I Tag : fine"))
    }

    @Test
    fun `ps output parser tolerates headers and junk lines`() {
        val out = """
            USER PID PPID VSZ RSS WCHAN ADDR S NAME
            u0_a123 4120 301 123 456 0 0 S com.tinker.app
            garbage line
            u0_a124 5300 301 123 456 0 0 S com.android.chrome
            u0_a125 6210 301 123 456 0 0 S com.example.foo
        """.trimIndent()
        val list = LogcatReader.parsePsOutput(out, limit = 10)
        assertEquals(3, list.size)
        assertEquals(4120, list[0].pid)
        assertEquals("com.tinker.app", list[0].name)
        assertEquals("com.example.foo", list[2].name)
    }

    @Test
    fun `copyStream copies bytes and rejects empty file`() {
        val dir = File(System.getProperty("java.io.tmpdir"), "tinker_fastlog_test_" + System.nanoTime())
        dir.mkdirs()
        val target = File(dir, "dump.txt")
        val n = LogcatReader.copyStream(ByteArrayInputStream("abc\n".toByteArray()), target, maxBytes = 100)
        assertEquals(4L, n)
        assertEquals("abc\n", target.readText())

        val empty = File(dir, "empty.txt")
        var threw = false
        try {
            LogcatReader.copyStream(ByteArrayInputStream(ByteArray(0)), empty, maxBytes = 100)
        } catch (e: Exception) {
            threw = true
        }
        assertTrue(threw)
        assertFalse(empty.exists())
        dir.deleteRecursively()
    }

    @Test
    fun `copyStream rejects file over limit and deletes partial target`() {
        val dir = File(System.getProperty("java.io.tmpdir"), "tinker_fastlog_test_" + System.nanoTime())
        dir.mkdirs()
        val target = File(dir, "big.txt")
        var message = ""
        try {
            LogcatReader.copyStream(ByteArrayInputStream(ByteArray(50)), target, maxBytes = 10)
        } catch (e: Exception) {
            message = e.message ?: ""
        }
        assertTrue(message.contains("melebihi batas"))
        assertFalse(target.exists())
        dir.deleteRecursively()
    }

    @Test
    fun `naive kotlin baseline parses threadtime line`() {
        val entries = LogcatReader.naiveParse("12-30 10:00:00.001  1234  5678 I MyTag     : hello world\ngarbage\n")
        assertEquals(2, entries.size)
        assertEquals(1234, entries[0].pid)
        assertEquals(5678, entries[0].tid)
        assertEquals("I", entries[0].level)
        assertEquals("MyTag", entries[0].tag)
        assertEquals("hello world", entries[0].message)
        assertEquals("garbage", entries[1].raw)
    }

    @Test
    fun `ps output parser drops ps sh logcat helper processes`() {
        val out = """
            USER PID PPID VSZ RSS WCHAN ADDR S NAME
            u0_a123 4120 301 123 456 0 0 S com.tinker.app
            u0_a123 10341 301 123 456 0 0 R ps
            u0_a123 10342 301 123 456 0 0 S sh
            u0_a123 10343 301 123 456 0 0 S logcat
            u0_a123 10344 301 123 456 0 0 S logcatd
            u0_a124 5300 301 123 456 0 0 S com.android.chrome
        """.trimIndent()
        val list = LogcatReader.parsePsOutput(out, limit = 10)
        assertEquals(listOf("com.tinker.app", "com.android.chrome"), list.map { it.name })
        assertTrue(list.none { it.name == "ps" || it.name == "sh" || it.name == "logcat" })
    }

    @Test
    fun `probe requires a real threadtime line not just buffer boundary`() {
        assertFalse(LogcatReader.hasThreadtimeLine(""))
        assertFalse(LogcatReader.hasThreadtimeLine("--------- beginning of main\n"))
        assertFalse(LogcatReader.hasThreadtimeLine("logcat: Permission denied"))
        assertTrue(
            LogcatReader.hasThreadtimeLine(
                "--------- beginning of main\n12-30 10:22:37.450 11860 11860 I Tinker  : halo\n",
            ),
        )
    }
}
