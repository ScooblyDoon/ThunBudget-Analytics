package ru.scooblydoon.thunbudget

import android.content.Context
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.database.sqlite.SQLiteException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant

/**
 * A structural failure in an already-selected Room database. It is distinct
 * from ordinary storage I/O errors, which must never trigger deletion/rebuild.
 */
internal class RoomDatabaseIntegrityException(
    message: String,
    cause: Throwable? = null
) : IllegalStateException(message, cause)

internal class RoomDatabaseRecoveryException(
    message: String,
    cause: Throwable? = null
) : IllegalStateException(message, cause)

internal object RoomDatabaseCorruptionClassifier {
    private val corruptionMessages = listOf(
        "database disk image is malformed",
        "file is not a database",
        "not a database",
        "malformed database schema",
        "database corruption",
        "database is corrupt",
        "no such table",
        "no such column",
        "malformed"
    )

    fun isCorruption(error: Throwable): Boolean {
        var current: Throwable? = error
        val seen = mutableSetOf<Throwable>()
        while (current != null && seen.add(current)) {
            if (current is RoomDatabaseIntegrityException ||
                current is SQLiteDatabaseCorruptException
            ) return true
            val message = current.message.orEmpty().lowercase()
            if (current is SQLiteException && corruptionMessages.any(message::contains)) return true
            if (current is IllegalStateException &&
                message.contains("room cannot verify the data integrity")
            ) return true
            current = current.cause
        }
        return false
    }

    fun requireCorruption(error: Throwable) {
        check(isCorruption(error)) {
            "Автоматическое пересоздание Room разрешено только при подтверждённом повреждении базы."
        }
    }
}

/**
 * Restores a corrupt, already-selected Room database from the newest verified
 * app-private Room v2 snapshot. It validates all candidate files before asking
 * the caller to delete/recreate the database, and never reads the stale legacy
 * SharedPreferences migration snapshot as a post-cutover recovery source.
 */
internal class RoomDatabaseCorruptionRecovery(
    context: Context,
    private val recreateDatabase: () -> ThunBudgetDatabase,
    private val automaticBackupDirectory: File =
        File(context.applicationContext.filesDir, "room-automatic-backups"),
    private val restoreSafetyDirectory: File =
        File(context.applicationContext.filesDir, "room-backup-v2-safety"),
    private val actionUndoDirectory: File =
        File(context.applicationContext.filesDir, "room-action-undo"),
    private val preferencesFileName: String = "thunbudget",
    private val nowEpochMillis: () -> Long = System::currentTimeMillis
) {
    private val appContext = context.applicationContext
    private val localPreferences =
        appContext.getSharedPreferences(preferencesFileName, Context.MODE_PRIVATE)

    private data class Candidate(
        val label: String,
        val json: String,
        val createdAtEpochMillis: Long
    )

    suspend fun recover(cause: Throwable): ThunBudgetDatabase = withContext(Dispatchers.IO) {
        RoomDatabaseCorruptionClassifier.requireCorruption(cause)
        check(localPreferences.getBoolean(BudgetStorageBackendSelection.ROOM_SELECTED_KEY, false)) {
            "Room не выбрана активным хранилищем. Исходные данные SharedPreferences не затрагиваются."
        }

        // Every file is read, checksummed and decoded before the destructive
        // database rebuild is allowed to begin.
        val candidate = listOfNotNull(
            readLatestCandidate(automaticBackupDirectory, 6, "automatic"),
            readLatestCandidate(
                restoreSafetyDirectory,
                RoomBackupV2SafetySnapshotStore.DEFAULT_MAX_SNAPSHOTS,
                "restore-safety"
            ),
            readLatestCandidate(actionUndoDirectory, 1, "action-undo")
        ).maxByOrNull { it.createdAtEpochMillis }
            ?: throw RoomDatabaseRecoveryException(
                "База Room повреждена, но проверенная внутренняя копия не найдена. " +
                    "Автоматическое восстановление остановлено; приложение не запускает пересоздание без копии. " +
                    "Потребуется ручное восстановление из внешнего JSON-файла.",
                cause
            )

        val freshDatabase = try {
            recreateDatabase()
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            throw RoomDatabaseRecoveryException(
                "Не удалось безопасно пересоздать базу Room. Проверенная копия «${candidate.label}» сохранена.",
                error
            )
        }

        try {
            val repository = RoomBudgetRepository(freshDatabase)
            repository.restoreVerifiedBackupIntoEmptyDatabase(
                json = candidate.json,
                restoredAtEpochMillis = nowEpochMillis()
            )

            verifyRoomDatabaseQuickCheck(freshDatabase)
            val restored = repository.readSnapshot()
            check(repository.isMigrationComplete()) {
                "Маркер миграции отсутствует после восстановления Room."
            }
            RoomBackupV2Codec.encode(restored, emptyMap())
            check(restored.budgetSettings != null && restored.categories.isNotEmpty()) {
                "В восстановленной базе Room отсутствуют обязательные настройки или категории."
            }

            localPreferences.edit()
                .putString(LAST_RECOVERY_SOURCE_KEY, candidate.label)
                .putString(LAST_RECOVERY_AT_KEY, Instant.now().toString())
                .remove(LAST_RECOVERY_ERROR_KEY)
                .commit()

            freshDatabase
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            // Keep the new connection open but uncached by the repository
            // provider. The next attempt re-runs quick_check and can retry
            // from the still-preserved snapshot after a transient I/O failure.
            localPreferences.edit()
                .putString(
                    LAST_RECOVERY_ERROR_KEY,
                    error.message ?: "Не удалось проверить восстановленную базу Room."
                )
                .commit()
            throw RoomDatabaseRecoveryException(
                "Проверенная копия найдена, но восстановленная база Room не прошла проверку. " +
                    "Исходная копия не удалена; повторное восстановление можно выполнить после диагностики.",
                error
            )
        }
    }

    private fun readLatestCandidate(
        directory: File,
        maxSnapshots: Int,
        label: String
    ): Candidate? = runCatching {
        val store = RoomBackupV2SafetySnapshotStore(
            directory = directory,
            isValidBackup = { json -> runCatching { RoomBackupV2Codec.decode(json) }.isSuccess },
            maxSnapshots = maxSnapshots
        )
        val metadata = store.latest() ?: return@runCatching null
        val json = store.read(metadata)
        val payload = RoomBackupV2Codec.decode(json)
        require(payload.snapshot.budgetSettings != null)
        require(payload.snapshot.categories.isNotEmpty())
        Candidate(label, json, metadata.createdAtEpochMillis)
    }.getOrNull()

    companion object {
        const val LAST_RECOVERY_SOURCE_KEY = "room_recovery_last_source"
        const val LAST_RECOVERY_AT_KEY = "room_recovery_last_at"
        const val LAST_RECOVERY_ERROR_KEY = "room_recovery_last_error"
    }
}

/** Runs SQLite's structural consistency check before a recovered or cached Room DB is trusted. */
internal fun verifyRoomDatabaseQuickCheck(database: ThunBudgetDatabase) {
    val cursor = database.openHelper.writableDatabase.query("PRAGMA quick_check")
    cursor.use {
        val results = mutableListOf<String>()
        while (it.moveToNext()) results += it.getString(0)
        check(results == listOf("ok")) {
            "SQLite quick_check вернул ошибку: ${results.joinToString("; ")}"
        }
    }
}
