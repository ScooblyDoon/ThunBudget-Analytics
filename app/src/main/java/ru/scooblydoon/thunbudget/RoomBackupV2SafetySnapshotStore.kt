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
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID

/** Metadata for one verified app-private Room v2 rollback copy. */
internal data class SavedRoomBackupV2SafetySnapshot(
    val fileName: String,
    val payloadSha256: String,
    val byteCount: Long,
    val createdAtEpochMillis: Long
)

/**
 * Durable, app-private storage for a verified Room v2 backup made immediately
 * before a restore. The binary envelope and JSON payload are written to a
 * same-directory temporary file, fsynced, and atomically renamed.
 *
 * The safety copy is not a user export and never leaves the app-private files
 * directory. No non-atomic fallback is used: unsupported atomic moves fail
 * closed instead of leaving a partial rollback point.
 */
internal class RoomBackupV2SafetySnapshotStore(
    private val directory: File,
    private val isValidBackup: (String) -> Boolean,
    private val maxSnapshots: Int = DEFAULT_MAX_SNAPSHOTS
) {
    companion object {
        private const val MAGIC = 0x54425632 // "TBV2"
        private const val FORMAT_VERSION = 1
        private const val MAX_SNAPSHOT_BYTES = 64L * 1024L * 1024L
        private const val FILE_PREFIX = "room-backup-v2-safety-"
        private const val FILE_SUFFIX = ".tbsnap"
        private val FILE_NAME_PATTERN =
            Regex("""^room-backup-v2-safety-(\d+)-([0-9a-f-]{36})\.tbsnap$""")
        private val SHA256_PATTERN = Regex("""^[0-9a-f]{64}$""")
        private val TEMP_FILE_PATTERN = Regex("""^\\.room-backup-v2-[A-Za-z0-9-]+\\.tmp$""")
        const val DEFAULT_MAX_SNAPSHOTS = 5
    }

    init {
        require(maxSnapshots in 1..50) { "Недопустимое количество защитных копий." }
    }

    /**
     * Validates the JSON before touching disk; writes and fsyncs a temporary
     * envelope; atomically renames it; then reopens and validates the exact
     * saved bytes before returning a handle.
     */
    fun save(
        backupJson: String,
        createdAtEpochMillis: Long
    ): SavedRoomBackupV2SafetySnapshot {
        require(backupJson.isNotBlank()) { "Защитная копия Room пуста." }
        require(createdAtEpochMillis >= 0L)
        require(isValidBackup(backupJson)) {
            "Резервная копия Room v2 не прошла проверку целостности."
        }

        val payload = backupJson.toByteArray(StandardCharsets.UTF_8)
        require(payload.isNotEmpty() && payload.size.toLong() <= MAX_SNAPSHOT_BYTES) {
            "Размер защитной копии Room v2 выходит за допустимые пределы."
        }
        val payloadHash = sha256(payload)
        val fileName = "$FILE_PREFIX$createdAtEpochMillis-${UUID.randomUUID()}$FILE_SUFFIX"
        require(FILE_NAME_PATTERN.matches(fileName))

        ensurePrivateDirectory()
        val tempFile = Files.createTempFile(directory.toPath(), ".room-backup-v2-", ".tmp").toFile()
        val finalFile = File(directory, fileName)
        var moved = false

        try {
            FileOutputStream(tempFile).use { fileOutput ->
                DataOutputStream(BufferedOutputStream(fileOutput)).use { output ->
                    output.writeInt(MAGIC)
                    output.writeInt(FORMAT_VERSION)
                    output.writeLong(createdAtEpochMillis)
                    output.writeLong(payload.size.toLong())
                    output.writeUTF(payloadHash)
                    output.write(payload)
                    output.flush()
                    fileOutput.fd.sync()
                }
            }

            Files.move(tempFile.toPath(), finalFile.toPath(), StandardCopyOption.ATOMIC_MOVE)
            moved = true

            val metadata = SavedRoomBackupV2SafetySnapshot(
                fileName = fileName,
                payloadSha256 = payloadHash,
                byteCount = payload.size.toLong(),
                createdAtEpochMillis = createdAtEpochMillis
            )
            val verified = read(metadata)
            require(
                verified.toByteArray(StandardCharsets.UTF_8).contentEquals(payload)
            ) { "Сохранённая защитная копия Room v2 не совпадает с исходной." }

            pruneOldSnapshots(keepFileName = fileName)
            return metadata
        } catch (error: Exception) {
            if (moved) runCatching { Files.deleteIfExists(finalFile.toPath()) }
            throw error
        } finally {
            runCatching { Files.deleteIfExists(tempFile.toPath()) }
        }
    }

    /** Reads only a snapshot identified by metadata returned from save/latest. */
    fun read(snapshot: SavedRoomBackupV2SafetySnapshot): String {
        require(FILE_NAME_PATTERN.matches(snapshot.fileName)) {
            "Недопустимое имя файла защитной копии Room v2."
        }
        require(SHA256_PATTERN.matches(snapshot.payloadSha256))
        require(snapshot.byteCount in 1L..MAX_SNAPSHOT_BYTES)
        require(snapshot.createdAtEpochMillis >= 0L)

        val root = directory.canonicalFile
        val file = File(directory, snapshot.fileName)
        require(Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            "Файл защитной копии Room v2 не найден или является ссылкой."
        }
        val canonicalFile = file.canonicalFile
        require(canonicalFile.parentFile == root && canonicalFile.isFile) {
            "Файл защитной копии Room v2 находится вне локального каталога."
        }
        require(file.length() <= MAX_SNAPSHOT_BYTES + 256L) {
            "Файл защитной копии Room v2 слишком велик."
        }

        val envelope = FileInputStream(file).use { fileInput ->
            DataInputStream(BufferedInputStream(fileInput)).use { input ->
                require(input.readInt() == MAGIC) { "Неизвестный формат защитной копии Room v2." }
                require(input.readInt() == FORMAT_VERSION) { "Версия защитной копии Room v2 не поддерживается." }
                val createdAt = input.readLong()
                val payloadLength = input.readLong()
                val digest = input.readUTF()
                require(payloadLength in 1L..MAX_SNAPSHOT_BYTES) {
                    "Некорректная длина защитной копии Room v2."
                }
                require(SHA256_PATTERN.matches(digest))
                val bytes = ByteArray(payloadLength.toInt())
                input.readFully(bytes)
                require(input.read() == -1) {
                    "В защитной копии Room v2 обнаружены лишние данные."
                }
                SnapshotEnvelope(createdAt, payloadLength, digest, bytes)
            }
        }

        require(envelope.createdAtEpochMillis == snapshot.createdAtEpochMillis)
        require(envelope.payloadLength == snapshot.byteCount)
        require(envelope.payloadSha256 == snapshot.payloadSha256)
        require(sha256(envelope.payload) == envelope.payloadSha256) {
            "Контрольная сумма защитной копии Room v2 не совпадает."
        }

        val payload = String(envelope.payload, StandardCharsets.UTF_8)
        require(payload.toByteArray(StandardCharsets.UTF_8).contentEquals(envelope.payload)) {
            "Защитная копия Room v2 содержит некорректную кодировку."
        }
        require(isValidBackup(payload)) {
            "Содержимое защитной копии Room v2 не прошло проверку."
        }
        return payload
    }

    /**
     * Deletes one exact validated snapshot handle. The content is verified
     * before deletion so a caller cannot use this API for arbitrary file paths.
     */
    fun delete(snapshot: SavedRoomBackupV2SafetySnapshot) {
        read(snapshot)
        val file = File(directory, snapshot.fileName)
        check(Files.deleteIfExists(file.toPath())) {
            "Не удалось удалить использованную защитную копию Room v2."
        }
        check(!file.exists()) {
            "Защитная копия Room v2 всё ещё доступна после удаления."
        }
    }

    /**
     * Removes only files owned by this store, including interrupted temporary writes.
     * Unrelated files in the same directory are left untouched.
     */
    fun clear() {
        if (!directory.exists()) return
        val files = directory.listFiles()
            ?: error("Не удалось прочитать каталог защитных копий Room v2.")
        val ownedFiles = files.filter {
            FILE_NAME_PATTERN.matches(it.name) || TEMP_FILE_PATTERN.matches(it.name)
        }
        ownedFiles.forEach { file ->
            require(Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                "Каталог защитных копий содержит небезопасный файловый объект."
            }
            check(Files.deleteIfExists(file.toPath())) {
                "Не удалось удалить локальную копию Room v2."
            }
            check(!file.exists()) {
                "Локальная копия Room v2 осталась после удаления."
            }
        }
        val remaining = directory.listFiles()
            ?: error("Не удалось проверить очистку каталога Room v2.")
        check(remaining.none {
            FILE_NAME_PATTERN.matches(it.name) || TEMP_FILE_PATTERN.matches(it.name)
        }) {
            "Не все локальные копии Room v2 удалось удалить."
        }
    }

    /**
     * Returns the number of valid snapshots currently retained by this store.
     * Corrupt, incomplete and unrelated files are ignored.
     */
    fun validCount(): Int {
        val files = directory.listFiles() ?: return 0
        return files.asSequence()
            .filter { FILE_NAME_PATTERN.matches(it.name) }
            .count { file ->
                runCatching {
                    val metadata = readMetadata(file)
                    read(metadata)
                    true
                }.getOrDefault(false)
            }
    }

    /**
     * Returns the newest valid safety copy. A damaged newer file is skipped;
     * it is never returned as a rollback candidate.
     */
    fun latest(): SavedRoomBackupV2SafetySnapshot? {
        val files = directory.listFiles() ?: return null
        return files.asSequence()
            .filter { FILE_NAME_PATTERN.matches(it.name) }
            .sortedWith(
                compareByDescending<File> {
                    FILE_NAME_PATTERN.matchEntire(it.name)?.groupValues?.get(1)?.toLongOrNull() ?: -1L
                }.thenByDescending { it.lastModified() }
            )
            .mapNotNull { file ->
                runCatching {
                    val metadata = readMetadata(file)
                    read(metadata)
                    metadata
                }.getOrNull()
            }
            .firstOrNull()
    }

    private fun readMetadata(file: File): SavedRoomBackupV2SafetySnapshot {
        val match = FILE_NAME_PATTERN.matchEntire(file.name)
            ?: throw IllegalArgumentException("Недопустимое имя защитной копии Room v2.")
        val fileCreatedAt = match.groupValues[1].toLongOrNull()
            ?: throw IllegalArgumentException("Некорректное время защитной копии Room v2.")

        val root = directory.canonicalFile
        require(Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS))
        require(file.canonicalFile.parentFile == root)
        require(file.length() <= MAX_SNAPSHOT_BYTES + 256L)

        val metadata = FileInputStream(file).use { fileInput ->
            DataInputStream(BufferedInputStream(fileInput)).use { input ->
                require(input.readInt() == MAGIC)
                require(input.readInt() == FORMAT_VERSION)
                val createdAt = input.readLong()
                val byteCount = input.readLong()
                val digest = input.readUTF()
                require(byteCount in 1L..MAX_SNAPSHOT_BYTES)
                require(SHA256_PATTERN.matches(digest))
                SavedRoomBackupV2SafetySnapshot(
                    fileName = file.name,
                    payloadSha256 = digest,
                    byteCount = byteCount,
                    createdAtEpochMillis = createdAt
                )
            }
        }
        require(metadata.createdAtEpochMillis == fileCreatedAt)
        return metadata
    }

    private fun pruneOldSnapshots(keepFileName: String) {
        val files = directory.listFiles() ?: return
        val candidates = files.filter { FILE_NAME_PATTERN.matches(it.name) }
            .sortedWith(
                compareByDescending<File> {
                    FILE_NAME_PATTERN.matchEntire(it.name)?.groupValues?.get(1)?.toLongOrNull() ?: -1L
                }.thenByDescending { it.lastModified() }
            )
        // Always retain the file just committed, even if the device clock moved
        // backwards and its timestamp sorts before older snapshots.
        candidates.filterNot { it.name == keepFileName }
            .drop((maxSnapshots - 1).coerceAtLeast(0))
            .forEach { file -> runCatching { Files.deleteIfExists(file.toPath()) } }
    }

    private fun ensurePrivateDirectory() {
        if (!directory.exists()) {
            require(directory.mkdirs() || directory.isDirectory) {
                "Не удалось создать каталог защитных копий Room v2."
            }
        }
        require(directory.isDirectory) {
            "Путь защитных копий Room v2 не является каталогом."
        }
    }

    private data class SnapshotEnvelope(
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
