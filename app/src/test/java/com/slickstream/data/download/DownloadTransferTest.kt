package com.slickstream.data.download

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class DownloadTransferTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun `a matching partial response is appended with the full size as total`() {
        // Content-Length is only the remainder here; using it as the size would reject the file.
        assertEquals(
            TransferPlan.Append(1000),
            planTransfer(206, have = 900, knownTotal = 1000, contentRange = "bytes 900-999/1000", contentLength = 100),
        )
    }

    @Test
    fun `a partial response with no stated total adds up what it can`() {
        assertEquals(
            TransferPlan.Append(1000),
            planTransfer(206, have = 900, knownTotal = 0, contentRange = "bytes 900-999/*", contentLength = 100),
        )
    }

    @Test
    fun `bytes that no longer belong to the file are dropped`() {
        assertEquals(TransferPlan.StartOver, planTransfer(206, 900, 1000, "bytes 900-1999/2000", 1100))
        assertEquals(TransferPlan.StartOver, planTransfer(206, 900, 1000, "bytes 0-999/1000", 1000))
        assertEquals(TransferPlan.StartOver, planTransfer(206, 900, 1000, null, 100))
        assertEquals(TransferPlan.StartOver, planTransfer(416, 900, 1000, "bytes */500", 0))
        assertEquals(TransferPlan.StartOver, planTransfer(416, 900, 1000, null, 0))
    }

    @Test
    fun `a server that ignores ranges restarts the file`() {
        assertEquals(TransferPlan.WriteFromStart(1000), planTransfer(200, 900, 1000, null, 1000))
        assertEquals(TransferPlan.WriteFromStart(0), planTransfer(200, 0, 0, null, -1))
    }

    @Test
    fun `nothing left to fetch counts as complete`() {
        assertEquals(TransferPlan.AlreadyComplete, planTransfer(416, 1000, 1000, "bytes */1000", 0))
    }

    @Test
    fun `server trouble is retried and a dead link is not`() {
        assertTrue(planTransfer(503, 0, 0, null, 0) is TransferPlan.Retry)
        assertTrue(planTransfer(429, 0, 0, null, 0) is TransferPlan.Retry)
        assertTrue(planTransfer(404, 900, 1000, null, 0) is TransferPlan.Reject)
        assertTrue(planTransfer(416, 0, 0, null, 0) is TransferPlan.Reject)
    }

    @Test
    fun `partial info survives a round trip`() {
        val withValidator = PartialInfo("https://host/a.mkv?x=1", 5_000_000_000, "\"abc\"")
        val without = PartialInfo("https://host/a.mkv", 0, null)
        assertEquals(withValidator, PartialInfo.decode(withValidator.encode()))
        assertEquals(without, PartialInfo.decode(without.encode()))
        assertNull(PartialInfo.decode(""))
        assertNull(PartialInfo.decode("https://host/a.mkv\nnot a number\n"))
    }

    @Test
    fun `weak etags are not used to resume`() {
        assertEquals("\"abc\"", rangeValidator("\"abc\"", "Mon"))
        assertEquals("Mon", rangeValidator("W/\"abc\"", "Mon"))
        assertNull(rangeValidator(null, null))
    }

    @Test
    fun `one volume needs room for the download and its copy together`() {
        assertEquals(0, storageShortfall(5, 5, 12, 12, sameVolume = true, margin = 2))
        assertEquals(4, storageShortfall(5, 5, 8, 8, sameVolume = true, margin = 2))
        assertEquals(0, storageShortfall(5, 5, 8, 8, sameVolume = false, margin = 2))
        assertEquals(3, storageShortfall(5, 5, 4, 8, sameVolume = false, margin = 2))
    }

    @Test
    fun `a full disk is recognised through wrapped causes`() {
        assertTrue(isOutOfSpace(IOException("write failed: ENOSPC (No space left on device)")))
        assertTrue(isOutOfSpace(IOException("copy failed", IOException("No space left on device"))))
        assertFalse(isOutOfSpace(IOException("connection reset")))
        assertFalse(isOutOfSpace(IOException()))
    }

    @Test
    fun `only our own files without a row are orphans`() {
        val files = listOf(
            "1_MOVIE_-1_-1.mkv", "2_TV_1_1.mp4", "2_TV_1_10.mp4", "2_TV_1_10.partial", "3_MOVIE_-1_-1.mp4", "notes.txt",
        ).map { File(temp.root, it) }
        val orphans = orphanedDownloadFiles(
            files, keys = setOf("1_MOVIE_-1_-1", "2_TV_1_1"), keepPaths = setOf(files[4].absolutePath),
        )
        assertEquals(listOf("2_TV_1_10.mp4", "2_TV_1_10.partial"), orphans.map { it.name })
    }

    @Test
    fun `copy is exact`() = runTest {
        val src = temp.newFile().apply { writeBytes(ByteArray(1_300_000) { (it % 251).toByte() }) }
        val dest = File(temp.root, "copy")
        copyCancellable(src, dest)
        assertArrayEquals(src.readBytes(), dest.readBytes())
    }

    @Test
    fun `copy stops when cancelled`() = runTest {
        val src = temp.newFile().apply { writeBytes(ByteArray(1_300_000)) }
        val dest = File(temp.root, "copy")
        val job = Job()
        var cancelled = false
        try {
            withContext(job) {
                job.cancel()
                copyCancellable(src, dest)
            }
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
        assertEquals(0L, dest.length())
    }
}
