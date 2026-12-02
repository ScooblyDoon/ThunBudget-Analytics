package ru.scooblydoon.thunbudget

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant

/**
 * Post-commit writer installed by the production Room provider. It writes the
 * same six-snapshot v2 archive rotation exposed by the automatic-backup
 * settings contract, but accepts the already-open repository so it does not
 * recursively enter the provider while the write gate is held.
 */
internal class RoomAutomaticBackupWriter(
    context: Context,
    directory: File = File(context.applicationContext.filesDir, "room-automatic-backups"),
    preferencesFileName: String = "thunbudget",
    private val scheduleExternalBackup: (Context) -> Unit = { ExternalBackupSettings.schedule(it) }
) {
    private val appContext = context.applicationContext
    private val preferences = appContext.getSharedPreferences(preferencesFileName, Context.MODE_PRIVATE)
    private val snapshots = RoomBackupV2SafetySnapshotStore(
        directory = directory,
        isValidBackup = { json -> runCatching { RoomBackupV2Codec.decode(json) }.isSuccess },
        maxSnapshots = 6
    )

    suspend fun clearHistory() = withContext(Dispatchers.IO) {
        snapshots.clear()
        Unit
    }

    suspend fun save(
        repository: RoomBudgetRepository,
        scheduleExternal: Boolean = true
    ) = withContext(Dispatchers.IO) {
        val coordinator = RoomBackupV2Coordinator(
            repository = repository,
            safetyStore = snapshots,
            currentPortablePreferences = {
                RoomBackupV2Codec.capturePortablePreferences(preferences.all)
            }
        )
        val json = coordinator.exportBackup()
        snapshots.save(json, Instant.now().toEpochMilli())
        check(
            preferences.edit()
                .putString(LAST_SUCCESS_KEY, Instant.now().toString())
                .remove(LAST_ERROR_KEY)
                .commit()
        ) { "Не удалось сохранить статус автоматической копии Room." }
        if (scheduleExternal) {
            scheduleExternalBackupIfConfigured(appContext, preferences, scheduleExternalBackup)
        }
        Unit
    }

    companion object {
        const val LAST_SUCCESS_KEY = "room_automatic_backup_last_success"
        const val LAST_ERROR_KEY = "room_automatic_backup_last_error"
    }
}

internal interface BudgetAutomaticBackupDataSource {
    suspend fun saveAutomaticBackup(scheduleExternal: Boolean = true)
    suspend fun automaticBackupCount(): Int
    suspend fun hasAutomaticBackup(): Boolean
    suspend fun restoreAutomaticBackup(): BudgetBackupRestoreResult?
    suspend fun hasPreviousRestoreBackup(): Boolean
    suspend fun restorePreviousBackup(): BudgetBackupRestoreResult?
}

internal class SharedPreferencesBudgetAutomaticBackupDataSource(
    private val store: BudgetStore
) : BudgetAutomaticBackupDataSource {
    override suspend fun saveAutomaticBackup(scheduleExternal: Boolean) = withContext(Dispatchers.IO) {
        store.saveAutomaticBackup(scheduleExternal = scheduleExternal)
    }
    override suspend fun automaticBackupCount(): Int = withContext(Dispatchers.IO) { store.automaticBackupCount() }
    override suspend fun hasAutomaticBackup(): Boolean = withContext(Dispatchers.IO) { store.hasAutomaticBackup() }
    override suspend fun restoreAutomaticBackup(): BudgetBackupRestoreResult? = withContext(Dispatchers.IO) {
        if (!store.restoreAutomaticBackup()) null
        else BudgetBackupRestoreResult(SharedPreferencesBudgetScreenDataSource(store).load())
    }
    override suspend fun hasPreviousRestoreBackup(): Boolean = withContext(Dispatchers.IO) { store.hasPreviousRestoreBackup() }
    override suspend fun restorePreviousBackup(): BudgetBackupRestoreResult? = withContext(Dispatchers.IO) {
        if (!store.restorePreviousBackup()) null
        else BudgetBackupRestoreResult(SharedPreferencesBudgetScreenDataSource(store).load())
    }
}

internal class RoomBudgetAutomaticBackupDataSource(
    context: Context,
    private val provider: RoomBudgetRepositoryProvider,
    automaticBackupDirectory: File = File(context.applicationContext.filesDir, "room-automatic-backups"),
    restoreSafetyDirectory: File = File(context.applicationContext.filesDir, "room-backup-v2-safety"),
    preferencesFileName: String = "thunbudget"
) : BudgetAutomaticBackupDataSource {
    private val appContext = context.applicationContext
    private val preferences = appContext.getSharedPreferences(preferencesFileName, Context.MODE_PRIVATE)
    private val backupDataSource = RoomBudgetBackupDataSource(
        context = appContext,
        provider = provider,
        restoreSafetyDirectory = restoreSafetyDirectory,
        preferencesFileName = preferencesFileName
    )
    private val snapshots = RoomBackupV2SafetySnapshotStore(
        directory = automaticBackupDirectory,
        isValidBackup = { json -> runCatching { RoomBackupV2Codec.decode(json) }.isSuccess },
        maxSnapshots = LEGACY_SLOT_COUNT
    )

    override suspend fun saveAutomaticBackup(scheduleExternal: Boolean) = withContext(Dispatchers.IO) {
        val json = backupDataSource.exportBackup()
        snapshots.save(json, Instant.now().toEpochMilli())
        if (scheduleExternal) {
            scheduleExternalBackupIfConfigured(appContext, preferences)
        }
        Unit
    }
    override suspend fun automaticBackupCount(): Int = withContext(Dispatchers.IO) { snapshots.validCount() }
    override suspend fun hasAutomaticBackup(): Boolean = withContext(Dispatchers.IO) { snapshots.latest() != null }
    override suspend fun restoreAutomaticBackup(): BudgetBackupRestoreResult? = withContext(Dispatchers.IO) {
        val latest = snapshots.latest() ?: return@withContext null
        backupDataSource.restoreBackup(snapshots.read(latest))
    }
    override suspend fun hasPreviousRestoreBackup(): Boolean = withContext(Dispatchers.IO) {
        backupDataSource.hasPreviousRestoreBackup()
    }
    override suspend fun restorePreviousBackup(): BudgetBackupRestoreResult? = withContext(Dispatchers.IO) {
        if (!backupDataSource.hasPreviousRestoreBackup()) null
        else backupDataSource.restorePreviousBackup()
    }

    companion object {
        private const val LEGACY_SLOT_COUNT = 6
    }
}

internal object BudgetAutomaticBackupDataSourceFactory {
    fun create(
        context: Context,
        legacyStore: BudgetStore? = null
    ): BudgetAutomaticBackupDataSource {
        val preferences = context.applicationContext.getSharedPreferences("thunbudget", Context.MODE_PRIVATE)
        return when (
            BudgetStorageBackendSelection.resolve(
                preferences.getBoolean(BudgetStorageBackendSelection.ROOM_SELECTED_KEY, false)
            )
        ) {
            BudgetStorageBackendSelection.Backend.SHARED_PREFERENCES ->
                SharedPreferencesBudgetAutomaticBackupDataSource(legacyStore ?: BudgetStore(context.applicationContext))
            BudgetStorageBackendSelection.Backend.ROOM -> RoomBudgetAutomaticBackupDataSource(
                context = context.applicationContext,
                provider = RoomBudgetRepositoryProvider.forContext(context.applicationContext)
            )
        }
    }
}
