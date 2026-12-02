package ru.scooblydoon.thunbudget

import android.content.Context
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Coroutine-safe, lazy entry point for production Room consumers.
 *
 * The database is not opened by constructing this provider. A caller must
 * explicitly use [withReadyRepository] from a lifecycle/background coroutine.
 * Opening the database, checking the migration marker, validating the initial
 * domain snapshot, and executing the supplied repository operation all run on
 * [ioDispatcher].
 *
 * A repository is cached only after both the migration marker and required
 * budget settings have been verified. A failed gate does not cache or expose
 * the repository, so the legacy SharedPreferences store remains authoritative.
 */
internal class RoomBudgetRepositoryProvider(
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val beforeSuccessfulWrite: suspend (RoomBudgetSnapshot) -> Unit = {},
    private val onUndoSnapshotFailure: (Throwable) -> Unit = {},
    private val afterSuccessfulWrite: suspend (RoomBudgetRepository) -> Unit = {},
    private val onAutomaticBackupFailure: (Throwable) -> Unit = {},
    // Keep the factory last so Kotlin trailing-lambda calls bind to this function parameter.
    private val databaseFactory: () -> ThunBudgetDatabase
) {
    private val mutex = Mutex()
    private val writeMutex = Mutex()
    @Volatile
    private var cachedRepository: RoomBudgetRepository? = null

    suspend fun <T> withReadyRepository(
        operation: suspend (RoomBudgetRepository) -> T
    ): T = withContext(ioDispatcher) {
        val repository = getOrOpenVerifiedRepository()
        operation(repository)
    }

    /**
     * Serializes a Room mutation and writes a verified automatic backup only
     * when the persisted Room snapshot actually changes. Backup failure never
     * reclassifies an already-committed financial write as failed.
     */
    suspend fun <T> withWriteRepository(
        operation: suspend (RoomBudgetRepository) -> T
    ): T = withContext(ioDispatcher) {
        val repository = getOrOpenVerifiedRepository()
        writeMutex.withLock {
            val before = repository.readSnapshot()
            val result = operation(repository)
            val after = repository.readSnapshot()
            if (after != before) {
                withContext(NonCancellable) {
                    try {
                        beforeSuccessfulWrite(before)
                    } catch (error: Exception) {
                        runCatching { onUndoSnapshotFailure(error) }
                    }
                    try {
                        afterSuccessfulWrite(repository)
                    } catch (error: Exception) {
                        runCatching { onAutomaticBackupFailure(error) }
                    }
                }
            }
            result
        }
    }

    /**
     * Serializes a restore/undo operation with all ordinary writes without
     * creating a new action-undo point. The restore coordinator still writes
     * its own durable pre-restore safety snapshot.
     */
    suspend fun <T> withExclusiveRepository(
        operation: suspend (RoomBudgetRepository) -> T
    ): T = withContext(ioDispatcher) {
        val repository = getOrOpenVerifiedRepository()
        writeMutex.withLock { operation(repository) }
    }

    private suspend fun getOrOpenVerifiedRepository(): RoomBudgetRepository {
        cachedRepository?.let { return it }
        return mutex.withLock {
            cachedRepository?.let { return@withLock it }

            val repository = RoomBudgetRepository(databaseFactory())
            val persistedSnapshot = repository.readSnapshot()
            check(repository.isMigrationComplete()) {
                "Room пока не готова: миграция исходных данных не подтверждена."
            }
            check(persistedSnapshot.budgetSettings != null) {
                "Room пока не готова: настройки бюджета не найдены в импортированном снимке."
            }

            // Reuse the strict portable-backup validator as the production
            // readiness audit. This checks every table's structural/domain
            // invariants and all cross-table references before the repository
            // is cached or any screen/write adapter can observe it.
            try {
                RoomBackupV2Codec.encode(persistedSnapshot, emptyMap())
            } catch (error: Exception) {
                throw IllegalStateException(
                    "Room пока не готова: проверка целостности импортированного снимка не пройдена: " +
                        (error.message ?: "некорректные данные."),
                    error
                )
            }

            val snapshot = repository.readDomainSnapshot()
            check(snapshot.budgetSettings != null) {
                "Room пока не готова: настройки бюджета не прошли проверку доменной модели."
            }
            check(snapshot.migrationMarkers.size == 1) {
                "Room пока не готова: найдено некорректное состояние маркера миграции."
            }

            cachedRepository = repository
            repository
        }
    }

    companion object {
        @Volatile
        private var applicationProvider: RoomBudgetRepositoryProvider? = null

        fun forContext(context: Context): RoomBudgetRepositoryProvider {
            applicationProvider?.let { return it }
            val appContext = context.applicationContext
            return synchronized(this) {
                applicationProvider ?: createForContext(appContext).also {
                    applicationProvider = it
                }
            }
        }

        private fun createForContext(appContext: Context): RoomBudgetRepositoryProvider {
            val automaticBackupWriter = RoomAutomaticBackupWriter(appContext)
            val actionUndoWriter = RoomActionUndoWriter(appContext)
            val localPreferences = appContext.getSharedPreferences("thunbudget", Context.MODE_PRIVATE)
            return RoomBudgetRepositoryProvider(
                beforeSuccessfulWrite = { snapshot -> actionUndoWriter.save(snapshot) },
                onUndoSnapshotFailure = { error ->
                    localPreferences.edit()
                        .putString(
                            RoomActionUndoWriter.LAST_ERROR_KEY,
                            error.message ?: "Не удалось подготовить отмену последнего действия."
                        )
                        .commit()
                },
                afterSuccessfulWrite = { repository -> automaticBackupWriter.save(repository) },
                onAutomaticBackupFailure = { error ->
                    localPreferences.edit()
                        .putString(
                            RoomAutomaticBackupWriter.LAST_ERROR_KEY,
                            error.message ?: "Не удалось создать автоматическую копию Room."
                        )
                        .commit()
                },
                databaseFactory = { ThunBudgetDatabase.getInstance(appContext) }
            )
        }
    }
}
