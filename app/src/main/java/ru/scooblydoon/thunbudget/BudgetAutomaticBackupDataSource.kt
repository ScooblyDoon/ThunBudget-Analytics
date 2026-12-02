package ru.scooblydoon.thunbudget

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant

internal interface BudgetAutomaticBackupDataSource {
    suspend fun saveAutomaticBackup()
    suspend fun automaticBackupCount(): Int
    suspend fun hasAutomaticBackup(): Boolean
    suspend fun restoreAutomaticBackup(): BudgetBackupRestoreResult?
    suspend fun hasPreviousRestoreBackup(): Boolean
    suspend fun restorePreviousBackup(): BudgetBackupRestoreResult?
}

internal class SharedPreferencesBudgetAutomaticBackupDataSource(
    private val store: BudgetStore
) : BudgetAutomaticBackupDataSource {
    override suspend fun saveAutomaticBackup() = withContext(Dispatchers.IO) { store.saveAutomaticBackup() }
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
    private val backupDataSource = RoomBudgetBackupDataSource(
        context = context.applicationContext,
        provider = provider,
        restoreSafetyDirectory = restoreSafetyDirectory,
        preferencesFileName = preferencesFileName
    )
    private val snapshots = RoomBackupV2SafetySnapshotStore(
        directory = automaticBackupDirectory,
        isValidBackup = { json -> runCatching { RoomBackupV2Codec.decode(json) }.isSuccess },
        maxSnapshots = LEGACY_SLOT_COUNT
    )

    override suspend fun saveAutomaticBackup() = withContext(Dispatchers.IO) {
        val json = backupDataSource.exportBackup()
        snapshots.save(json, Instant.now().toEpochMilli())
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
    fun create(context: Context, legacyStore: BudgetStore): BudgetAutomaticBackupDataSource {
        val preferences = context.applicationContext.getSharedPreferences("thunbudget", Context.MODE_PRIVATE)
        return when (
            BudgetStorageBackendSelection.resolve(
                preferences.getBoolean(BudgetStorageBackendSelection.ROOM_SELECTED_KEY, false)
            )
        ) {
            BudgetStorageBackendSelection.Backend.SHARED_PREFERENCES -> SharedPreferencesBudgetAutomaticBackupDataSource(legacyStore)
            BudgetStorageBackendSelection.Backend.ROOM -> RoomBudgetAutomaticBackupDataSource(
                context = context.applicationContext,
                provider = RoomBudgetRepositoryProvider.forContext(context.applicationContext)
            )
        }
    }
}
