package ru.scooblydoon.thunbudget

import android.content.Context
import java.io.File
import java.time.Instant

/** Result includes the rollback point written before the selected backup was applied. */
internal data class RoomBackupV2ManagedRestoreResult(
    val restored: RoomBackupV2RestoreResult,
    val safetySnapshot: SavedRoomBackupV2SafetySnapshot
)

/**
 * Coordinates Room backup export and restore without modifying UI preferences.
 *
 * A restore is accepted only after:
 *  1. the incoming v2 document has been fully decoded and validated;
 *  2. the exact current Room snapshot has been encoded as v2;
 *  3. that pre-restore image has been atomically saved and read back from the
 *     app-private safety store;
 *  4. Room has been re-read and confirmed unchanged;
 *  5. the repository performs its own in-transaction stale-snapshot check,
 *     replacement, and post-write reconciliation.
 *
 * The returned portable preferences are applied by the eventual UI adapter
 * only after this method returns successfully. OS permission grants, external
 * backup folder grants, and notification scheduling state stay device-local.
 */
internal class RoomBackupV2Coordinator(
    private val repository: RoomBudgetRepository,
    private val safetyStore: RoomBackupV2SafetySnapshotStore,
    private val currentPortablePreferences: () -> Map<String, Any>,
    private val now: () -> Instant = Instant::now
) {
    suspend fun exportBackup(): String {
        val snapshot = repository.readSnapshot()
        val json = RoomBackupV2Codec.encode(
            snapshot = snapshot,
            retainedPreferences = currentPortablePreferences(),
            createdAt = now()
        )
        check(repository.readSnapshot() == snapshot) {
            "Данные бюджета изменились во время создания резервной копии. Повторите экспорт."
        }
        return json
    }

    /**
     * Validates the external backup before creating a rollback copy, then
     * saves and verifies the current Room state before allowing the restore.
     */
    suspend fun restoreBackup(json: String): RoomBackupV2ManagedRestoreResult {
        RoomBackupV2Codec.decode(json)
        return restoreValidatedBackup(json)
    }

    /**
     * Restores the newest valid pre-restore safety copy. A second safety copy
     * of the current state is created first, so undo itself is reversible.
     */
    suspend fun restoreLatestSafetyBackup(): RoomBackupV2ManagedRestoreResult {
        val latest = safetyStore.latest()
            ?: throw IllegalStateException("Нет проверенной защитной копии Room v2.")
        val rollbackJson = safetyStore.read(latest)
        RoomBackupV2Codec.decode(rollbackJson)
        return restoreValidatedBackup(rollbackJson)
    }

    private suspend fun restoreValidatedBackup(
        json: String
    ): RoomBackupV2ManagedRestoreResult {
        val currentSnapshot = repository.readSnapshot()
        val safetyCreatedAt = now()
        val safetyJson = RoomBackupV2Codec.encode(
            snapshot = currentSnapshot,
            retainedPreferences = currentPortablePreferences(),
            createdAt = safetyCreatedAt
        )
        val savedSafetySnapshot = safetyStore.save(
            backupJson = safetyJson,
            createdAtEpochMillis = safetyCreatedAt.toEpochMilli()
        )

        // Protect against an app/background write that landed while the safety
        // file was being encoded and persisted. Repository checks again inside
        // the transaction to close the remaining race window.
        check(repository.readSnapshot() == currentSnapshot) {
            "Данные Room изменились при создании защитной копии. Восстановление остановлено."
        }

        val restored = repository.restoreBackupV2(
            json = json,
            expectedCurrentSnapshot = currentSnapshot,
            restoredAtEpochMillis = now().toEpochMilli()
        )
        return RoomBackupV2ManagedRestoreResult(
            restored = restored,
            safetySnapshot = savedSafetySnapshot
        )
    }
}

/** Production factory keeps every rollback copy under Context.filesDir. */
internal fun createRoomBackupV2Coordinator(
    context: Context,
    repository: RoomBudgetRepository,
    currentPortablePreferences: () -> Map<String, Any>
): RoomBackupV2Coordinator {
    val appContext = context.applicationContext
    val safetyStore = RoomBackupV2SafetySnapshotStore(
        directory = File(appContext.filesDir, "room-backup-v2-safety"),
        isValidBackup = { json ->
            runCatching { RoomBackupV2Codec.decode(json) }.isSuccess
        }
    )
    return RoomBackupV2Coordinator(
        repository = repository,
        safetyStore = safetyStore,
        currentPortablePreferences = currentPortablePreferences
    )
}
