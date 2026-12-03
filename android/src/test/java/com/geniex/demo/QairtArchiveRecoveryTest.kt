package com.geniex.demo

import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class QairtArchiveRecoveryTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun truncatedResponseCanResumeFromThePersistedOffset() = runBlocking {
        val archive = folder.newFile()
        val progress = mutableListOf<Long>()
        val failed = runCatching {
            QairtArchiveDownloader.appendResponse(archive, 6, ByteArrayInputStream(byteArrayOf(1, 2, 3))) { done, _, _ ->
                progress.add(done)
            }
        }
        assertTrue(failed.exceptionOrNull() is IOException)
        assertArrayEquals(byteArrayOf(1, 2, 3), archive.readBytes())
        assertEquals(listOf(3L), progress)

        val restoredPath = archive.absoluteFile
        val received = restoredPath.length()
        QairtArchiveDownloader.validateResume(206, "\"same\"", "\"same\"", "bytes 3-5/6", received, 6)
        QairtArchiveDownloader.appendResponse(restoredPath, 6, ByteArrayInputStream(byteArrayOf(4, 5, 6))) { _, _, _ -> }
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6), restoredPath.readBytes())
    }

    @Test fun pauseKeepsWrittenBytesAndChangedServerResponseCannotResume() = runBlocking {
        val archive = folder.newFile()
        withTimeout(2000) {
            val written = CompletableDeferred<Unit>()
            val transfer = async {
                QairtArchiveDownloader.appendResponse(archive, 6, ByteArrayInputStream(byteArrayOf(1, 2, 3))) { _, _, _ ->
                    written.complete(Unit)
                    awaitCancellation()
                }
            }
            written.await()
            transfer.cancelAndJoin()
        }
        val saved = archive.readBytes()
        assertArrayEquals(byteArrayOf(1, 2, 3), saved)
        for ((status, tag) in listOf(200 to "\"same\"", 206 to "\"changed\"", 206 to null)) {
            assertTrue(runCatching {
                QairtArchiveDownloader.validateResume(status, tag, "\"same\"", "bytes 3-5/6", archive.length(), 6)
            }.isFailure)
            assertArrayEquals(saved, archive.readBytes())
        }
    }

    @Test fun onlyAnArchiveWithMatchingEntryCrcCanFinishExtraction() = runBlocking {
        val archive = folder.newFile()
        val metadata = "{}".encodeToByteArray()
        val weights = "unique-test-weight".encodeToByteArray()
        ZipOutputStream(archive.outputStream()).use { zip ->
            for ((name, bytes) in listOf("metadata.json" to metadata, "weights.bin" to weights)) {
                zip.putNextEntry(ZipEntry(name).apply {
                    method = ZipEntry.STORED
                    size = bytes.size.toLong()
                    compressedSize = size
                    crc = CRC32().apply { update(bytes) }.value
                })
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        val extracted = folder.root.resolve("extracted")
        QairtArchiveDownloader.extractVerifiedArchive(archive, extracted) { _, _, _ -> }
        assertArrayEquals(weights, extracted.resolve("weights.bin").readBytes())

        val broken = archive.readBytes()
        val start = (0..broken.size - weights.size).first { offset ->
            broken.copyOfRange(offset, offset + weights.size).contentEquals(weights)
        }
        broken[start] = 0
        archive.writeBytes(broken)
        val rejected = runCatching { QairtArchiveDownloader.extractVerifiedArchive(archive, extracted) { _, _, _ -> } }
        assertTrue(rejected.exceptionOrNull()?.message.orEmpty().contains("ZIP integrity check failed"))
        assertTrue(archive.isFile)
    }
}
