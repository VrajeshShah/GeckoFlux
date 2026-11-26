package com.geckoflux.diagnostics

import android.app.ApplicationExitInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.StringReader
import java.nio.file.Files

class DiagnosticsManagerTest {

    @Test
    fun testExitReasonNameMapping() {
        assertEquals("ANR", DiagnosticsManager.exitReasonName(ApplicationExitInfo.REASON_ANR))
        assertEquals("CRASH", DiagnosticsManager.exitReasonName(ApplicationExitInfo.REASON_CRASH))
        assertEquals("CRASH_NATIVE", DiagnosticsManager.exitReasonName(ApplicationExitInfo.REASON_CRASH_NATIVE))
        assertEquals("LOW_MEMORY", DiagnosticsManager.exitReasonName(ApplicationExitInfo.REASON_LOW_MEMORY))
        assertEquals("FREEZER", DiagnosticsManager.exitReasonName(ApplicationExitInfo.REASON_FREEZER))
    }

    @Test
    fun testNoticeWorthyExitFiltering() {
        val pkg = "com.geckoflux.music"
        // Main process abnormal exits trigger notice
        assertTrue(DiagnosticsManager.isNoticeWorthyExit(pkg, pkg, ApplicationExitInfo.REASON_ANR))
        assertTrue(DiagnosticsManager.isNoticeWorthyExit(pkg, pkg, ApplicationExitInfo.REASON_LOW_MEMORY))
        assertTrue(DiagnosticsManager.isNoticeWorthyExit(pkg, pkg, ApplicationExitInfo.REASON_FREEZER))
        assertFalse(DiagnosticsManager.isNoticeWorthyExit(pkg, pkg, ApplicationExitInfo.REASON_USER_REQUESTED))

        // Child process crashes/ANRs trigger notice, routine trims/freezes do not
        val tabProc = "$pkg:tab_disable_art_image_0"
        assertTrue(DiagnosticsManager.isNoticeWorthyExit(tabProc, pkg, ApplicationExitInfo.REASON_CRASH_NATIVE))
        assertTrue(DiagnosticsManager.isNoticeWorthyExit(tabProc, pkg, ApplicationExitInfo.REASON_CRASH))
        assertTrue(DiagnosticsManager.isNoticeWorthyExit(tabProc, pkg, ApplicationExitInfo.REASON_ANR))
        assertFalse(DiagnosticsManager.isNoticeWorthyExit(tabProc, pkg, ApplicationExitInfo.REASON_LOW_MEMORY))
        assertFalse(DiagnosticsManager.isNoticeWorthyExit(tabProc, pkg, ApplicationExitInfo.REASON_FREEZER))
        assertFalse(DiagnosticsManager.isNoticeWorthyExit(tabProc, pkg, ApplicationExitInfo.REASON_SIGNALED))
    }

    @Test
    fun testReadTailSkipsPartialFirstLine() {
        val tempDir = Files.createTempDirectory("diag_tail_test").toFile()
        try {
            val file = File(tempDir, "events.log")
            file.writeText("line-one-very-long\nline-two\nline-three\n")
            val tail = DiagnosticsManager.readTail(file, 20)
            assertTrue(tail.startsWith("...\n"))
            assertFalse(tail.contains("one-very-long"))
            assertTrue(tail.contains("line-three"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testAppendToFileSyncRotatesWhenExceedingMaxBytes() {
        val tempDir = Files.createTempDirectory("diag_rotate_test").toFile()
        try {
            val file = File(tempDir, "events.log")
            repeat(15) { idx ->
                DiagnosticsManager.appendToFileSync(file, "event-entry-$idx-padding-text", maxBytes = 120L)
            }
            val content = file.readText()
            assertTrue(content.contains("--- rotated ---"))
            assertTrue(content.contains("event-entry-14-padding-text"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testPendingNoticeFileWriteAndConsume() {
        val tempDir = Files.createTempDirectory("diag_notice_test").toFile()
        try {
            assertNull(DiagnosticsManager.consumePendingNoticeFromDir(tempDir))
            DiagnosticsManager.writePendingNoticeSync(tempDir, "ANR detected", overwrite = false)
            DiagnosticsManager.writePendingNoticeSync(tempDir, "Secondary", overwrite = false)
            assertEquals("ANR detected", DiagnosticsManager.consumePendingNoticeFromDir(tempDir))
            assertNull(DiagnosticsManager.consumePendingNoticeFromDir(tempDir))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testReadBoundedCharsTruncatesCleanly() {
        assertEquals("hello", DiagnosticsManager.readBoundedChars(StringReader("hello"), 10))
        assertEquals("hello\n...(truncated)", DiagnosticsManager.readBoundedChars(StringReader("hello world"), 5))
    }
}
