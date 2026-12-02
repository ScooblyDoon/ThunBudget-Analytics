package ru.scooblydoon.thunbudget

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.provider.DocumentsContract
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

/**
 * Writes verified JSON snapshots to a user-selected document folder.
 * Keeps only the newest snapshot for each day and at most seven days of history.
 */
internal object ExternalBackupStorage {
    private const val FILE_PREFIX = "ThunBudget-auto-"
    private const val KEEP_FILES = 7

    fun save(context: Context, treeUri: Uri, json: String) {
        val resolver = context.contentResolver
        val treeId = DocumentsContract.getTreeDocumentId(treeUri)
        val parent = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeId)
        val stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS")
            .withZone(ZoneId.systemDefault()).format(Instant.now())
        val name = "$FILE_PREFIX$stamp.json"
        val created = DocumentsContract.createDocument(
            resolver, parent, "application/json", name
        ) ?: error("Папка резервного копирования недоступна.")

        try {
            val expectedBytes = json.toByteArray(Charsets.UTF_8)
            resolver.openOutputStream(created, "w")?.use { stream ->
                stream.write(expectedBytes)
                stream.flush()
            } ?: error("Не удалось открыть файл резервной копии.")
            val actualBytes = resolver.openInputStream(created)?.use { it.readBytes() }
                ?: error("Не удалось проверить сохранённую резервную копию.")
            require(actualBytes.contentEquals(expectedBytes)) {
                "Проверка сохранённой резервной копии не пройдена."
            }
        } catch (error: Exception) {
            runCatching { DocumentsContract.deleteDocument(resolver, created) }
            throw error
        }

        // Retention is best-effort: a provider that cannot enumerate children must not invalidate a verified backup.
        runCatching { pruneOldCopies(context, treeUri, treeId) }
    }

    private fun pruneOldCopies(context: Context, treeUri: Uri, treeId: String) {
        val resolver = context.contentResolver
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, treeId)
        val rows = mutableListOf<Triple<Long, String, Uri>>()
        resolver.query(
            children,
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED
            ),
            null, null, null
        )?.use { cursor ->
            val idColumn = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameColumn = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val modifiedColumn = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
            while (cursor.moveToNext()) {
                val name = cursor.getString(nameColumn) ?: continue
                if (!name.startsWith(FILE_PREFIX) || !name.endsWith(".json")) continue
                val id = cursor.getString(idColumn) ?: continue
                val modified = if (modifiedColumn >= 0 && !cursor.isNull(modifiedColumn)) cursor.getLong(modifiedColumn) else 0L
                rows += Triple(modified, name, DocumentsContract.buildDocumentUriUsingTree(treeUri, id))
            }
        } ?: return

        // Keep exactly one newest verified backup per calendar day and at most seven days.
        // Older versions could leave several timestamped files for the same day; delete those
        // duplicates as well as backups outside the retention window.
        val sorted = rows.sortedWith(
            compareByDescending<Triple<Long, String, Uri>> { it.first }.thenByDescending { it.second }
        )
        val newestPerDay = sorted.distinctBy { row ->
            Regex("""^ThunBudget-auto-(\d{8})-.*\.json$""")
                .find(row.second)?.groupValues?.get(1) ?: row.second
        }
        val keepUris = newestPerDay.take(KEEP_FILES).map { it.third.toString() }.toSet()
        rows.filter { it.third.toString() !in keepUris }.forEach { (_, _, uri) ->
            runCatching { DocumentsContract.deleteDocument(resolver, uri) }
        }
    }
}

/**
 * Explicit selector for the active financial store. The flag is intentionally
 * not included in portable backup data: a restore to another installation
 * must never silently change which database the app treats as authoritative.
 *
 * Until the final cutover writes ROOM_SELECTED_KEY, existing installations
 * continue to use SharedPreferences. When Room is selected, failures in the
 * Room readiness gate are retried; they never fall back to a potentially stale
 * SharedPreferences export.
 */
internal object BudgetStorageBackendSelection {
    const val ROOM_SELECTED_KEY = "budget_storage_room_selected_v1"
    const val ROOM_MIGRATION_IN_PROGRESS_KEY = "budget_storage_room_migration_in_progress_v1"

    private val financialStoreWriteGate = Mutex()
    // Synchronous SharedPreferences repair in BudgetStore's constructor must not
    // race the durable first-start migration lock. This monitor serializes the
    // short constructor-time initialization with lock installation/cutover.
    private val legacyStoreInitializationGate = Any()

    enum class Backend {
        SHARED_PREFERENCES,
        ROOM
    }

    fun resolve(roomSelected: Boolean): Backend =
        if (roomSelected) Backend.ROOM else Backend.SHARED_PREFERENCES

    /**
     * Establishes a durable write gate before MainActivity exposes the budget UI.
     * If the process was killed mid-migration, the existing lock is retained so
     * the next launch can safely retry the idempotent importer before any legacy
     * quick-entry surface is allowed to write.
     */
    fun beginMigrationBeforeUi(preferences: SharedPreferences): Boolean =
        synchronized(legacyStoreInitializationGate) {
            if (preferences.getBoolean(ROOM_SELECTED_KEY, false)) {
                return@synchronized if (preferences.getBoolean(ROOM_MIGRATION_IN_PROGRESS_KEY, false)) {
                    preferences.edit().remove(ROOM_MIGRATION_IN_PROGRESS_KEY).commit()
                } else {
                    true
                }
            }
            if (preferences.getBoolean(ROOM_MIGRATION_IN_PROGRESS_KEY, false)) return@synchronized true
            preferences.edit().putBoolean(ROOM_MIGRATION_IN_PROGRESS_KEY, true).commit()
        }

    /**
     * Legacy repair is allowed only before the migration lock is installed.
     * BudgetStore constructors call this so a background reader cannot mutate
     * the source while the migration preflight is fingerprinting it.
     */
    fun runLegacyStoreInitializationIfAllowed(
        preferences: SharedPreferences,
        initialize: () -> Unit
    ): Boolean = synchronized(legacyStoreInitializationGate) {
        if (preferences.getBoolean(ROOM_SELECTED_KEY, false) ||
            preferences.getBoolean(ROOM_MIGRATION_IN_PROGRESS_KEY, false)
        ) {
            false
        } else {
            initialize()
            true
        }
    }

    /**
     * Performs the one explicit legacy normalization after MainActivity has
     * installed the durable migration lock. It shares the same monitor as
     * constructor-time initialization so a concurrently opening widget or
     * backup worker cannot overlap this operation.
     */
    fun <T> withLockedLegacyStoreInitialization(
        preferences: SharedPreferences,
        operation: () -> T
    ): T = synchronized(legacyStoreInitializationGate) {
        check(!preferences.getBoolean(ROOM_SELECTED_KEY, false)) {
            "Room уже выбрана активным хранилищем."
        }
        check(preferences.getBoolean(ROOM_MIGRATION_IN_PROGRESS_KEY, false)) {
            "Нормализация исходного хранилища разрешена только под блокировкой миграции."
        }
        operation()
    }

    /** Commits the backend switch and releases the cross-entry-point write gate atomically. */
    fun markRoomSelected(preferences: SharedPreferences): Boolean =
        synchronized(legacyStoreInitializationGate) {
            preferences.edit()
                .putBoolean(ROOM_SELECTED_KEY, true)
                .remove(ROOM_MIGRATION_IN_PROGRESS_KEY)
                .commit()
        }

    fun isMigrationLocked(preferences: SharedPreferences): Boolean =
        !preferences.getBoolean(ROOM_SELECTED_KEY, false) &&
            preferences.getBoolean(ROOM_MIGRATION_IN_PROGRESS_KEY, false)

    /**
     * Legacy restore/reset paths replace most of the SharedPreferences file.
     * These two control flags are installation-local state and must survive
     * those replacements; otherwise a recovery restore can silently unlock
     * writers in the middle of the Room preflight.
     */
    fun preserveBackendSelection(
        preferences: SharedPreferences,
        editor: SharedPreferences.Editor
    ): SharedPreferences.Editor = editor
        .putBoolean(ROOM_SELECTED_KEY, preferences.getBoolean(ROOM_SELECTED_KEY, false))
        .putBoolean(
            ROOM_MIGRATION_IN_PROGRESS_KEY,
            preferences.getBoolean(ROOM_MIGRATION_IN_PROGRESS_KEY, false)
        )

    /**
     * Serializes widget quick-entry mutations against the one-time SharedPreferences-to-Room
     * import. The caller must re-check the selected backend after acquiring this gate.
     */
    suspend fun <T> withFinancialStoreWriteGate(block: suspend () -> T): T =
        financialStoreWriteGate.withLock { block() }
}

/** Supplies a validated archive from the currently authoritative store. */
internal fun interface ExternalBackupSnapshotDataSource {
    suspend fun loadValidatedSnapshot(): String?
}

/** Current production source while the app remains on SharedPreferences. */
internal class SharedPreferencesExternalBackupSnapshotDataSource(
    context: Context
) : ExternalBackupSnapshotDataSource {
    private val store = BudgetStore(context.applicationContext)

    override suspend fun loadValidatedSnapshot(): String? =
        withContext(Dispatchers.IO) { store.validatedBackupSnapshot() }
}

/** Room source used only after the explicit backend cutover flag is committed. */
internal class RoomExternalBackupSnapshotDataSource(
    context: Context
) : ExternalBackupSnapshotDataSource {
    private val appContext = context.applicationContext
    private val provider = RoomBudgetRepositoryProvider.forContext(appContext)
    private val backupDataSource = RoomBudgetBackupDataSource(appContext, provider)

    override suspend fun loadValidatedSnapshot(): String =
        backupDataSource.exportBackup().also { json ->
            // The Room adapter emits v2; decode once more at this worker boundary
            // so no unvalidated payload can be written to the user's folder.
            RoomBackupV2Codec.decode(json)
        }
}

/** Chooses one source per worker execution and never falls back across stores. */
internal object ExternalBackupSnapshotDataSourceFactory {
    fun create(context: Context): ExternalBackupSnapshotDataSource {
        val preferences = context.applicationContext.getSharedPreferences(
            "thunbudget",
            Context.MODE_PRIVATE
        )
        return when (
            BudgetStorageBackendSelection.resolve(
                preferences.getBoolean(BudgetStorageBackendSelection.ROOM_SELECTED_KEY, false)
            )
        ) {
            BudgetStorageBackendSelection.Backend.SHARED_PREFERENCES ->
                SharedPreferencesExternalBackupSnapshotDataSource(context)
            BudgetStorageBackendSelection.Backend.ROOM ->
                RoomExternalBackupSnapshotDataSource(context)
        }
    }
}

internal class ExternalBackupWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val preferences = applicationContext.getSharedPreferences("thunbudget", Context.MODE_PRIVATE)
        val rawUri = preferences.getString(ExternalBackupSettings.URI_KEY, null) ?: return Result.success()
        return try {
            // The factory resolves the single authoritative store. If Room is selected
            // but its migration gate is not ready, the operation fails closed and retries.
            val snapshot = ExternalBackupSnapshotDataSourceFactory
                .create(applicationContext)
                .loadValidatedSnapshot()
                ?: return Result.retry()
            ExternalBackupStorage.save(applicationContext, Uri.parse(rawUri), snapshot)
            preferences.edit()
                .putString(ExternalBackupSettings.LAST_SUCCESS_KEY, Instant.now().toString())
                .remove(ExternalBackupSettings.LAST_ERROR_KEY)
                .apply()
            Result.success()
        } catch (_: SecurityException) {
            preferences.edit()
                .putString(ExternalBackupSettings.LAST_ERROR_KEY, "Нет доступа к выбранной папке. Выберите её заново в настройках.")
                .apply()
            Result.failure()
        } catch (error: Exception) {
            preferences.edit()
                .putString(ExternalBackupSettings.LAST_ERROR_KEY, error.message ?: "Не удалось сохранить внешнюю копию. Проверьте доступ к папке.")
                .apply()
            Result.retry()
        }
    }
}

internal object ExternalBackupSettings {
    const val URI_KEY = "external_backup_tree_uri"
    const val LAST_SUCCESS_KEY = "external_backup_last_success"
    const val LAST_ERROR_KEY = "external_backup_last_error"
    private const val WORK_NAME = "thunbudget_external_backup"

    fun schedule(context: Context) {
        // Debounce bursts of edits: only the final state is uploaded after ten quiet minutes.
        val request = OneTimeWorkRequestBuilder<ExternalBackupWorker>()
            .setInitialDelay(10, TimeUnit.MINUTES)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            WORK_NAME, ExistingWorkPolicy.REPLACE, request
        )
    }
}

/**
 * Schedules the existing debounced external backup only when the user has
 * configured a document folder. Scheduling is best-effort: a failure is
 * surfaced in the Settings status but never rolls back a committed Room write.
 */
internal fun scheduleExternalBackupIfConfigured(
    context: Context,
    preferences: SharedPreferences,
    schedule: (Context) -> Unit = { ExternalBackupSettings.schedule(it) }
): Boolean {
    if (preferences.getString(ExternalBackupSettings.URI_KEY, null).isNullOrBlank()) {
        return false
    }
    return try {
        schedule(context.applicationContext)
        true
    } catch (error: Exception) {
        preferences.edit()
            .putString(
                ExternalBackupSettings.LAST_ERROR_KEY,
                error.message ?: "Не удалось запланировать внешнюю резервную копию."
            )
            .commit()
        false
    }
}
