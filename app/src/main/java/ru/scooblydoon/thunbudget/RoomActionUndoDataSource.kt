package ru.scooblydoon.thunbudget

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant

/** One-shot action undo source shared by the selected legacy or Room-backed UI. */
internal interface BudgetActionUndoDataSource {
    suspend fun hasUndo(): Boolean
    suspend fun undo(): BudgetScreenDataSnapshot?
}

/**
 * Legacy counterpart to the Room one-shot undo adapter. It preserves the
 * existing SharedPreferences snapshot format while returning the common screen DTO.
 */
internal class SharedPreferencesBudgetActionUndoDataSource(
    private val store: BudgetStore
) : BudgetActionUndoDataSource {
    override suspend fun hasUndo(): Boolean = withContext(Dispatchers.IO) {
        store.hasUndoSnapshot()
    }

    override suspend fun undo(): BudgetScreenDataSnapshot? = withContext(Dispatchers.IO) {
        if (!store.restoreUndoSnapshot()) null
        else SharedPreferencesBudgetScreenDataSource(store).load()
    }
}

/**
 * Persists exactly one verified pre-action Room snapshot. It uses a directory
 * separate from automatic rotations and backup-restore safety images.
 */
internal class RoomActionUndoWriter(
    context: Context,
    private val directory: File = File(context.applicationContext.filesDir, "room-action-undo"),
    private val preferencesFileName: String = "thunbudget"
) {
    private val preferences = context.applicationContext.getSharedPreferences(
        preferencesFileName,
        Context.MODE_PRIVATE
    )
    private val snapshots = RoomBackupV2SafetySnapshotStore(
        directory = directory,
        isValidBackup = { json -> runCatching { RoomBackupV2Codec.decode(json) }.isSuccess },
        maxSnapshots = 1
    )

    suspend fun save(snapshot: RoomBudgetSnapshot) = withContext(Dispatchers.IO) {
        val createdAt = Instant.now()
        val json = RoomBackupV2Codec.encode(
            snapshot = snapshot,
            retainedPreferences = RoomBackupV2Codec.capturePortablePreferences(preferences.all),
            createdAt = createdAt
        )
        snapshots.save(json, createdAt.toEpochMilli())
        check(
            preferences.edit()
                .remove(LAST_ERROR_KEY)
                .remove(RESET_CUTOFF_KEY)
                .commit()
        ) {
            "Не удалось обновить состояние отмены последнего действия."
        }
        Unit
    }

    companion object {
        const val LAST_ERROR_KEY = "room_action_undo_last_error"
        const val RESET_CUTOFF_KEY = "room_action_undo_reset_cutoff_epoch_ms"
    }
}

/**
 * Restores the exact pre-action Room snapshot once. Undo is serialized with
 * normal writes and independently creates a pre-restore safety point before
 * replacing the financial database.
 */
internal class RoomActionUndoDataSource(
    context: Context,
    private val provider: RoomBudgetRepositoryProvider,
    undoDirectory: File = File(context.applicationContext.filesDir, "room-action-undo"),
    restoreSafetyDirectory: File = File(context.applicationContext.filesDir, "room-backup-v2-safety"),
    automaticBackupDirectory: File = File(context.applicationContext.filesDir, "room-automatic-backups"),
    preferencesFileName: String = "thunbudget"
) : BudgetActionUndoDataSource {
    private val appContext = context.applicationContext
    private val preferences: SharedPreferences =
        appContext.getSharedPreferences(preferencesFileName, Context.MODE_PRIVATE)
    private val undoSnapshots = RoomBackupV2SafetySnapshotStore(
        directory = undoDirectory,
        isValidBackup = { json -> runCatching { RoomBackupV2Codec.decode(json) }.isSuccess },
        maxSnapshots = 1
    )
    private val restoreSafetyStore = RoomBackupV2SafetySnapshotStore(
        directory = restoreSafetyDirectory,
        isValidBackup = { json -> runCatching { RoomBackupV2Codec.decode(json) }.isSuccess }
    )
    private val automaticBackupWriter = RoomAutomaticBackupWriter(
        context = appContext,
        directory = automaticBackupDirectory,
        preferencesFileName = preferencesFileName
    )

    override suspend fun hasUndo(): Boolean = withContext(Dispatchers.IO) {
        latestUsableUndo() != null
    }

    override suspend fun undo(): BudgetScreenDataSnapshot? = withContext(Dispatchers.IO) {
        val undoPoint = latestUsableUndo() ?: return@withContext null
        val json = undoSnapshots.read(undoPoint)
        val payload = RoomBackupV2Codec.decode(json)

        provider.withExclusiveRepository { repository ->
            val coordinator = RoomBackupV2Coordinator(
                repository = repository,
                safetyStore = restoreSafetyStore,
                currentPortablePreferences = {
                    RoomBackupV2Codec.capturePortablePreferences(preferences.all)
                }
            )
            val restored = coordinator.restoreBackup(json).restored
            applyPortablePreferences(restored.retainedPreferences)

            // The one-shot action undo is intentionally consumed, not replaced
            // by the state that existed immediately before pressing Undo.
            runCatching { undoSnapshots.delete(undoPoint) }.onFailure { error ->
                preferences.edit()
                    .putString(UNDO_DELETE_ERROR_KEY, error.message ?: "Не удалось очистить использованную отмену.")
                    .commit()
            }

            // The restore coordinator already created a safety point. Refresh
            // the normal automatic rotation as a separate best-effort operation.
            runCatching { automaticBackupWriter.save(repository) }.onFailure { error ->
                preferences.edit()
                    .putString(RoomAutomaticBackupWriter.LAST_ERROR_KEY, error.message ?: "Не удалось обновить автокопию после отмены.")
                    .commit()
            }

            BudgetScreenDataMapper.fromRoom(repository.readDomainSnapshot())
        }
    }

    private fun latestUsableUndo(): SavedRoomBackupV2SafetySnapshot? {
        val latest = undoSnapshots.latest() ?: return null
        val resetCutoff = preferences.getLong(
            RoomActionUndoWriter.RESET_CUTOFF_KEY,
            Long.MIN_VALUE
        )
        return latest.takeIf { it.createdAtEpochMillis > resetCutoff }
    }

    private fun applyPortablePreferences(restored: Map<String, Any>) {
        require(restored.all { (key, value) ->
            RoomBackupV2Codec.isSupportedPortablePreference(key, value)
        }) { "В снимке отмены обнаружена неподдерживаемая настройка устройства." }

        val editor = preferences.edit()
        val allowed = RoomBackupV2Codec.portablePreferenceKeys()
        allowed.filterNot(restored::containsKey).forEach(editor::remove)
        restored.forEach { (key, value) ->
            when (value) {
                is String -> editor.putString(key, value)
                is Boolean -> editor.putBoolean(key, value)
                else -> error("Неподдерживаемый тип настройки устройства: $key")
            }
        }
        check(editor.commit()) { "Данные восстановлены, но настройки интерфейса не удалось вернуть." }
    }

    companion object {
        const val UNDO_DELETE_ERROR_KEY = "room_action_undo_delete_error"
    }
}
