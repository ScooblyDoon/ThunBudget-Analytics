package ru.scooblydoon.thunbudget

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class LegacyRoomMigrationSafetySnapshotStoreTest {

    private val payload = """{"app":"ThunBudget","schemaVersion":1,"data":{"expenses":"[]"}}"""
    private val fingerprint = "b".repeat(64)

    private fun withTempDirectory(block: (File) -> Unit) {
        val directory = Files.createTempDirectory("thunbudget-room-snapshot-test").toFile()
        try {
            block(directory)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun savesAtomicallyAndReadsBackTheExactVerifiedJson() = withTempDirectory { root ->
        val directory = File(root, "migration-safety")
        val store = LegacyRoomMigrationSafetySnapshotStore(directory) { it == payload }

        val saved = store.save(payload, fingerprint, createdAtEpochMillis = 1234L)

        assertTrue(saved.fileName.endsWith(".tbsnap"))
        assertTrue(File(directory, saved.fileName).isFile)
        assertEquals(payload.toByteArray(Charsets.UTF_8).size.toLong(), saved.byteCount)
        assertEquals(1234L, saved.createdAtEpochMillis)
        assertEquals(fingerprint, saved.sourceFingerprint)
        assertEquals(payload, store.read(saved))
    }

    @Test
    fun refusesAnInvalidBackupBeforeCreatingAnySnapshotFile() = withTempDirectory { root ->
        val directory = File(root, "not-created")
        val store = LegacyRoomMigrationSafetySnapshotStore(directory) { false }

        assertThrows(IllegalArgumentException::class.java) {
            store.save(payload, fingerprint, createdAtEpochMillis = 1234L)
        }

        assertFalse(directory.exists())
    }

    @Test
    fun detectsPayloadTamperingByChecksum() = withTempDirectory { directory ->
        val store = LegacyRoomMigrationSafetySnapshotStore(directory) { it == payload }
        val saved = store.save(payload, fingerprint, createdAtEpochMillis = 1234L)
        val file = File(directory, saved.fileName)
        val bytes = file.readBytes()
        bytes[bytes.lastIndex] = (bytes.last().toInt() xor 0x01).toByte()
        file.writeBytes(bytes)

        assertThrows(IllegalArgumentException::class.java) {
            store.read(saved)
        }
    }

    @Test
    fun rejectsMetadataThatDoesNotMatchTheStoredEnvelope() = withTempDirectory { directory ->
        val store = LegacyRoomMigrationSafetySnapshotStore(directory) { it == payload }
        val saved = store.save(payload, fingerprint, createdAtEpochMillis = 1234L)

        assertThrows(IllegalArgumentException::class.java) {
            store.read(saved.copy(payloadSha256 = "c".repeat(64)))
        }
    }

    @Test
    fun rejectsPathTraversalInSnapshotMetadata() = withTempDirectory { directory ->
        val store = LegacyRoomMigrationSafetySnapshotStore(directory) { it == payload }
        val saved = store.save(payload, fingerprint, createdAtEpochMillis = 1234L)

        assertThrows(IllegalArgumentException::class.java) {
            store.read(saved.copy(fileName = "../${saved.fileName}"))
        }
    }

    @Test
    fun revalidatesTheBackupPayloadWhenReadingItBack() = withTempDirectory { directory ->
        val writer = LegacyRoomMigrationSafetySnapshotStore(directory) { it == payload }
        val saved = writer.save(payload, fingerprint, createdAtEpochMillis = 1234L)
        val strictReader = LegacyRoomMigrationSafetySnapshotStore(directory) { false }

        assertThrows(IllegalArgumentException::class.java) {
            strictReader.read(saved)
        }
    }
}
