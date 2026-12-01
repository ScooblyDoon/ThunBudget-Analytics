package ru.scooblydoon.thunbudget

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID

/**
 * Metadata for a verified, app-private pre-migration backup.
 *
 * The snapshot contains the exact existing ThunBudget JSON backup (schema v1).
 * It does not contain Room rows and is never written to a cloud or user-selected
 * folder. The original source store is not modified by this class.
 */
internal data class SavedLegacyRoomSafetySnapshot(
    val fileName: String,
    val sourceFingerprint: String,
    val payloadSha256: String,
    val byteCount: Long,
    val createdAtEpochMillis: Long
)

/**
 * Atomic file storage for the exact JSON backup that protects the existing
 * SharedPreferences data before any future Room transaction.
 *
 * A single binary envelope keeps the payload, its SHA-256 and source
 * fingerprint in one atomically-renamed file. No non-atomic fallback is used:
 * when the filesystem cannot perform ATOMIC_MOVE, saving fails closed.
 */
internal class LegacyRoomMigrationSafetySnapshotStore(
    private val directory: File,
    private val isValidBackupSnapshot: (String) -> Boolean
) {
    companion object {
        private const val MAGIC = 0x54424D53 // "TBMS"
        private const val FORMAT_VERSION = 1
        private const val MAX_SNAPSHOT_BYTES = 64L * 1024L * 1024L
        private const val FILE_PREFIX = "room-migration-"
        private const val FILE_SUFFIX = ".tbsnap"
        private val FILE_NAME_PATTERN =
            Regex("""^room-migration-\d+-[0-9a-f]{12}-[0-9a-f-]{36}\.tbsnap$""")
        private val SHA256_PATTERN = Regex("""^[0-9a-f]{64}$""")
    }

    /**
     * Validates the existing JSON, writes it into a temporary file in the same
     * directory, fsyncs the bytes, and atomically renames it to its final name.
     * The final file is reopened and fully verified before success is returned.
     */
    fun save(
        backupJson: String,
        sourceFingerprint: String,
        createdAtEpochMillis: Long
    ): SavedLegacyRoomSafetySnapshot {
        require(backupJson.isNotBlank()) { "Резервная копия пуста." }
        require(SHA256_PATTERN.matches(sourceFingerprint)) {
            "Некорректный отпечаток исходных данных."
        }
        require(createdAtEpochMillis >= 0L)
        require(isValidBackupSnapshot(backupJson)) {
            "Исходная резервная копия не прошла проверку целостности."
        }

        val payload = backupJson.toByteArray(StandardCharsets.UTF_8)
        require(payload.isNotEmpty() && payload.size.toLong() <= MAX_SNAPSHOT_BYTES) {
            "Размер резервной копии выходит за допустимые пределы."
        }
        val payloadHash = sha256(payload)
        val uuid = UUID.randomUUID().toString()
        val fileName = "$FILE_PREFIX$createdAtEpochMillis-${sourceFingerprint.take(12)}-$uuid$FILE_SUFFIX"
        require(FILE_NAME_PATTERN.matches(fileName))

        ensurePrivateDirectory()
        val tempFile = Files.createTempFile(directory.toPath(), ".room-migration-", ".tmp").toFile()
        val finalFile = File(directory, fileName)
        var moved = false

        try {
            FileOutputStream(tempFile).use { fileOutput ->
                DataOutputStream(BufferedOutputStream(fileOutput)).use { output ->
                    output.writeInt(MAGIC)
                    output.writeInt(FORMAT_VERSION)
                    output.writeUTF(sourceFingerprint)
                    output.writeLong(createdAtEpochMillis)
                    output.writeLong(payload.size.toLong())
                    output.writeUTF(payloadHash)
                    output.write(payload)
                    output.flush()
                    fileOutput.fd.sync()
                }
            }

            // Same-directory atomic rename only. Unsupported filesystems must
            // fail closed; a partially copied snapshot is never accepted.
            Files.move(tempFile.toPath(), finalFile.toPath(), StandardCopyOption.ATOMIC_MOVE)
            moved = true

            val metadata = SavedLegacyRoomSafetySnapshot(
                fileName = fileName,
                sourceFingerprint = sourceFingerprint,
                payloadSha256 = payloadHash,
                byteCount = payload.size.toLong(),
                createdAtEpochMillis = createdAtEpochMillis
            )
            val verifiedPayload = read(metadata)
            require(verifiedPayload.toByteArray(StandardCharsets.UTF_8).contentEquals(payload)) {
                "Сохранённая резервная копия не совпадает с исходной."
            }
            return metadata
        } catch (error: Exception) {
            if (moved) runCatching { Files.deleteIfExists(finalFile.toPath()) }
            throw error
        } finally {
            runCatching { Files.deleteIfExists(tempFile.toPath()) }
        }
    }

    /**
     * Reads only a snapshot with the exact metadata returned by [save].
     * Filename/path, envelope version, length, checksum and JSON validator
     * are all checked again before the payload is returned.
     */
    fun read(snapshot: SavedLegacyRoomSafetySnapshot): String {
        require(FILE_NAME_PATTERN.matches(snapshot.fileName)) {
            "Недопустимое имя файла резервной копии."
        }
        require(SHA256_PATTERN.matches(snapshot.sourceFingerprint))
        require(SHA256_PATTERN.matches(snapshot.payloadSha256))
        require(snapshot.byteCount in 1L..MAX_SNAPSHOT_BYTES)
        require(snapshot.createdAtEpochMillis >= 0L)

        val root = directory.canonicalFile
        val file = File(directory, snapshot.fileName).canonicalFile
        require(file.parentFile == root && file.isFile) {
            "Файл защитной резервной копии не найден."
        }
        require(Files.isRegularFile(file.toPath())) {
            "Защитная резервная копия не является обычным файлом."
        }
        require(file.length() <= MAX_SNAPSHOT_BYTES + 256L) {
            "Файл защитной резервной копии слишком велик."
        }

        val envelope = FileInputStream(file).use { fileInput ->
            DataInputStream(BufferedInputStream(fileInput)).use { input ->
                require(input.readInt() == MAGIC) { "Неизвестный формат защитной копии." }
                require(input.readInt() == FORMAT_VERSION) { "Версия защитной копии не поддерживается." }
                val fingerprint = input.readUTF()
                val createdAt = input.readLong()
                val payloadLength = input.readLong()
                val digest = input.readUTF()
                require(payloadLength in 1L..MAX_SNAPSHOT_BYTES) {
                    "Некорректная длина резервной копии."
                }
                require(SHA256_PATTERN.matches(digest))
                val bytes = ByteArray(payloadLength.toInt())
                input.readFully(bytes)
                require(input.read() == -1) { "В файле резервной копии обнаружены лишние данные." }
                SnapshotEnvelope(fingerprint, createdAt, payloadLength, digest, bytes)
            }
        }

        require(envelope.sourceFingerprint == snapshot.sourceFingerprint) {
            "Отпечаток исходных данных защитной копии не совпадает."
        }
        require(envelope.createdAtEpochMillis == snapshot.createdAtEpochMillis)
        require(envelope.payloadLength == snapshot.byteCount)
        require(envelope.payloadSha256 == snapshot.payloadSha256)
        require(sha256(envelope.payload) == envelope.payloadSha256) {
            "Контрольная сумма защитной резервной копии не совпадает."
        }

        val payload = String(envelope.payload, StandardCharsets.UTF_8)
        require(payload.toByteArray(StandardCharsets.UTF_8).contentEquals(envelope.payload)) {
            "Резервная копия содержит некорректную кодировку."
        }
        require(isValidBackupSnapshot(payload)) {
            "Содержимое защитной резервной копии не прошло проверку."
        }
        return payload
    }

    private fun ensurePrivateDirectory() {
        if (!directory.exists()) {
            require(directory.mkdirs() || directory.isDirectory) {
                "Не удалось создать каталог защитной резервной копии."
            }
        }
        require(directory.isDirectory) {
            "Путь защитной резервной копии не является каталогом."
        }
    }

    private data class SnapshotEnvelope(
        val sourceFingerprint: String,
        val createdAtEpochMillis: Long,
        val payloadLength: Long,
        val payloadSha256: String,
        val payload: ByteArray
    )

    private fun sha256(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
    }
}
