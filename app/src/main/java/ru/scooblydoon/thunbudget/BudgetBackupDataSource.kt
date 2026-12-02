package ru.scooblydoon.thunbudget

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

internal data class BudgetBackupRestoreResult(
    val snapshot: BudgetScreenDataSnapshot
)

/** Manual backup contract shared by the legacy migration path and the selected financial backend. */
internal interface BudgetBackupDataSource {
    suspend fun exportBackup(): String
    suspend fun restoreBackup(json: String): BudgetBackupRestoreResult
}

/** Legacy v1 adapter used before the verified first-start Room cutover and while its retry gate is active. */
internal class SharedPreferencesBudgetBackupDataSource(
    private val store: BudgetStore
) : BudgetBackupDataSource {
    override suspend fun exportBackup(): String = withContext(Dispatchers.IO) {
        store.exportBackup()
    }

    override suspend fun restoreBackup(json: String): BudgetBackupRestoreResult =
        withContext(Dispatchers.IO) {
            check(store.restoreBackup(json)) {
                "Файл повреждён или имеет неподдерживаемый формат."
            }
            BudgetBackupRestoreResult(
                snapshot = SharedPreferencesBudgetScreenDataSource(store).load()
            )
        }
}

/**
 * Room-backed manual backup adapter for the post-cutover app.
 * It exports schema v2 and accepts both v2 archives and legacy v1 archives.
 * Every restore first creates and verifies a local rollback snapshot through
 * RoomBackupV2Coordinator; v1 is converted before it reaches the Room writer.
 */
internal class RoomBudgetBackupDataSource(
    context: Context,
    private val provider: RoomBudgetRepositoryProvider,
    private val restoreSafetyDirectory: File? = null,
    private val preferencesFileName: String = "thunbudget"
) : BudgetBackupDataSource {
    private val appContext = context.applicationContext
    private val preferences: SharedPreferences =
        appContext.getSharedPreferences(preferencesFileName, Context.MODE_PRIVATE)

    private fun safetyStore(): RoomBackupV2SafetySnapshotStore =
        RoomBackupV2SafetySnapshotStore(
            directory = restoreSafetyDirectory ?: File(appContext.filesDir, "room-backup-v2-safety"),
            isValidBackup = { json ->
                runCatching { RoomBackupV2Codec.decode(json) }.isSuccess
            }
        )

    private fun coordinator(repository: RoomBudgetRepository): RoomBackupV2Coordinator =
        RoomBackupV2Coordinator(
            repository = repository,
            safetyStore = safetyStore(),
            currentPortablePreferences = {
                RoomBackupV2Codec.capturePortablePreferences(preferences.all)
            }
        )

    fun hasPreviousRestoreBackup(): Boolean = safetyStore().latest() != null

    suspend fun restorePreviousBackup(): BudgetBackupRestoreResult =
        provider.withWriteRepository { repository ->
            val restored = coordinator(repository).restoreLatestSafetyBackup().restored
            applyPortablePreferences(preferences, restored.retainedPreferences)
            BudgetBackupRestoreResult(
                snapshot = BudgetScreenDataMapper.fromRoom(repository.readDomainSnapshot())
            )
        }

    override suspend fun exportBackup(): String =
        provider.withReadyRepository { repository ->
            coordinator(repository).exportBackup()
        }

    override suspend fun restoreBackup(json: String): BudgetBackupRestoreResult =
        provider.withWriteRepository { repository ->
            val root = JSONObject(json)
            require(root.optString("app") == "ThunBudget") {
                "Это не резервная копия ThunBudget."
            }
            val backupCoordinator = coordinator(repository)
            val retainedPreferences = when (root.optInt("schemaVersion", -1)) {
                1 -> {
                    val result = LegacyBackupV1RoomRestoreCoordinator(
                        roomBackupV2Coordinator = backupCoordinator
                    ).restoreV1Backup(json)
                    result.managedRestore.restored.retainedPreferences
                }
                RoomBackupV2Codec.SCHEMA_VERSION -> {
                    backupCoordinator.restoreBackup(json).restored.retainedPreferences
                }
                else -> throw IllegalArgumentException(
                    "Версия резервной копии не поддерживается."
                )
            }

            applyPortablePreferences(preferences, retainedPreferences)
            BudgetBackupRestoreResult(
                snapshot = BudgetScreenDataMapper.fromRoom(repository.readDomainSnapshot())
            )
        }

    private fun applyPortablePreferences(
        target: SharedPreferences,
        restored: Map<String, Any>
    ) {
        require(restored.all { (key, value) ->
            RoomBackupV2Codec.isSupportedPortablePreference(key, value)
        }) { "В резервной копии обнаружена неподдерживаемая настройка устройства." }

        val editor = target.edit()
        val portableKeys = RoomBackupV2Codec.portablePreferenceKeys()
        portableKeys.filterNot(restored::containsKey).forEach(editor::remove)
        restored.forEach { (key, value) ->
            when (value) {
                is String -> editor.putString(key, value)
                is Boolean -> editor.putBoolean(key, value)
                else -> error("Неподдерживаемый тип переносимой настройки: $key")
            }
        }
        check(editor.commit()) {
            "Данные бюджета восстановлены, но настройки интерфейса не удалось сохранить."
        }
    }
}
