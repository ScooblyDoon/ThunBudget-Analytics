package ru.scooblydoon.thunbudget

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RoomBackupV2SafetySnapshotStoreTest {

    private val payload = """{"app":"ThunBudget","schemaVersion":2,"dataSha256":"${"a".repeat(64)}","data":{}}"""

    private fun withTempDirectory(block: (File) -> Unit) {
        val directory = Files.createTempDirectory("thunbudget-room-v2-safety-test").toFile()
        try {
            block(directory)
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun store(directory: File, maxSnapshots: Int = 5) =
        RoomBackupV2SafetySnapshotStore(
            directory = directory,
            isValidBackup = { it == payload },
            maxSnapshots = maxSnapshots
        )

    @Test
    fun savesAtomicallyAndReadsBackTheExactVerifiedJson() = withTempDirectory { root ->
        val directory = File(root, "room-v2-safety")
        val store = store(directory)

        val saved = store.save(payload, createdAtEpochMillis = 1234L)

        assertTrue(saved.fileName.endsWith(".tbsnap"))
        assertTrue(File(directory, saved.fileName).isFile)
        assertEquals(payload.toByteArray(Charsets.UTF_8).size.toLong(), saved.byteCount)
        assertEquals(1234L, saved.createdAtEpochMillis)
        assertEquals(payload, store.read(saved))
        assertEquals(saved, store.latest())
    }

    @Test
    fun refusesInvalidBackupBeforeCreatingAnySnapshotFile() = withTempDirectory { root ->
        val directory = File(root, "not-created")
        val strict = RoomBackupV2SafetySnapshotStore(directory, { false })

        assertThrows(IllegalArgumentException::class.java) {
            strict.save(payload, createdAtEpochMillis = 1234L)
        }

        assertFalse(directory.exists())
    }

    @Test
    fun detectsPayloadTamperingByChecksumAndDoesNotReturnCorruptLatestCopy() =
        withTempDirectory { directory ->
            val store = store(directory)
            val older = store.save(payload, createdAtEpochMillis = 1000L)
            val newer = store.save(payload, createdAtEpochMillis = 2000L)

            val file = File(directory, newer.fileName)
            val bytes = file.readBytes()
            bytes[bytes.lastIndex] = (bytes.last().toInt() xor 0x01).toByte()
            file.writeBytes(bytes)

            assertThrows(IllegalArgumentException::class.java) { store.read(newer) }
            assertEquals(older, store.latest())
        }

    @Test
    fun rejectsMetadataThatDoesNotMatchTheStoredEnvelope() = withTempDirectory { directory ->
        val store = store(directory)
        val saved = store.save(payload, createdAtEpochMillis = 1234L)

        assertThrows(IllegalArgumentException::class.java) {
            store.read(saved.copy(payloadSha256 = "c".repeat(64)))
        }
    }

    @Test
    fun rejectsPathTraversalInSnapshotMetadata() = withTempDirectory { directory ->
        val store = store(directory)
        val saved = store.save(payload, createdAtEpochMillis = 1234L)

        assertThrows(IllegalArgumentException::class.java) {
            store.read(saved.copy(fileName = "../${saved.fileName}"))
        }
    }

    @Test
    fun keepsOnlyTheConfiguredNumberOfNewestSafetyCopies() = withTempDirectory { directory ->
        val store = store(directory, maxSnapshots = 2)
        val first = store.save(payload, createdAtEpochMillis = 1000L)
        store.save(payload, createdAtEpochMillis = 2000L)
        val third = store.save(payload, createdAtEpochMillis = 3000L)

        val files = directory.listFiles().orEmpty().filter { it.name.endsWith(".tbsnap") }
        assertEquals(2, files.size)
        assertEquals(third, store.latest())
        assertThrows(IllegalArgumentException::class.java) { store.read(first) }
    }

    @Test
    fun validCountIgnoresCorruptAndUnrelatedFiles() = withTempDirectory { directory ->
        val store = store(directory)
        store.save(payload, createdAtEpochMillis = 1000L)
        val corrupt = store.save(payload, createdAtEpochMillis = 2000L)
        File(directory, corrupt.fileName).writeText("corrupt")
        File(directory, "unrelated.tmp").writeText("ignored")

        assertEquals(1, store.validCount())
    }

    @Test
    fun returnsNullWhenNoValidSafetySnapshotExists() = withTempDirectory { directory ->
        val store = store(directory)
        assertNull(store.latest())
    }

    @Test
    fun rejectsNegativeTimestampAndInvalidRetentionLimit() = withTempDirectory { directory ->
        val store = store(directory)

        assertThrows(IllegalArgumentException::class.java) {
            store.save(payload, createdAtEpochMillis = -1L)
        }
        assertThrows(IllegalArgumentException::class.java) {
            RoomBackupV2SafetySnapshotStore(directory, { it == payload }, maxSnapshots = 0)
        }
        assertNotNull(store)
    }
}
