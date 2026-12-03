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
 * A repository is cached only after the migration marker, required budget
 * settings, SQLite quick_check and Room v2 domain invariants have been verified.
 * Before cutover, the legacy source remains authoritative; after cutover, a
 * confirmed database corruption is recovered only from a verified Room v2
 * app-private snapshot. The provider never silently falls back to stale legacy data.
 */
internal class RoomBudgetRepositoryProvider(
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val beforeSuccessfulWrite: suspend (RoomBudgetSnapshot) -> Unit = {},
    private val onUndoSnapshotFailure: (Throwable) -> Unit = {},
    private val afterSuccessfulWrite: suspend (RoomBudgetRepository) -> Unit = {},
    private val onAutomaticBackupFailure: (Throwable) -> Unit = {},
    private val recoverCorruptedDatabase: suspend (Throwable) -> ThunBudgetDatabase? = { null },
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
        try {
            operation(repository)
        } catch (error: Exception) {
            if (!RoomDatabaseCorruptionClassifier.isCorruption(error)) throw error
            // This API is read-only by contract. After repair, repeat the read
            // once against the new verified repository so screens can recover
            // without a process restart.
            val recovered = writeMutex.withLock {
                recoverCachedRepository(repository, error)
            }
            operation(recovered)
        }
    }

    /**
     * Serializes a Room mutation and writes a verified automatic backup only
     * when the persisted Room snapshot actually changes. Backup failure never
     * reclassifies an already-committed financial write as failed.
     */
    suspend fun <T> withWriteRepository(
        recordUndoSnapshot: Boolean = true,
        operation: suspend (RoomBudgetRepository) -> T
    ): T = withContext(ioDispatcher) {
        var repository = getOrOpenVerifiedRepository()
        writeMutex.withLock {
            // Repair a cached database before executing a new financial action.
            // The action then runs exactly once against the recovered repository.
            val before = try {
                repository.readSnapshot()
            } catch (error: Exception) {
                if (!RoomDatabaseCorruptionClassifier.isCorruption(error)) throw error
                repository = recoverCachedRepository(repository, error)
                repository.readSnapshot()
            }

            val result = try {
                operation(repository)
            } catch (error: Exception) {
                if (RoomDatabaseCorruptionClassifier.isCorruption(error)) {
                    runCatching { recoverCachedRepository(repository, error) }
                    throw RoomDatabaseRecoveryException(
                        "Во время операции обнаружено повреждение базы. Последняя проверенная копия восстановлена; " +
                            "операция не повторялась автоматически. Проверь, сохранилась ли последняя запись.",
                        error
                    )
                }
                throw error
            }

            val after = try {
                repository.readSnapshot()
            } catch (error: Exception) {
                if (RoomDatabaseCorruptionClassifier.isCorruption(error)) {
                    runCatching { recoverCachedRepository(repository, error) }
                    throw RoomDatabaseRecoveryException(
                        "После сохранения обнаружено повреждение базы. Последняя проверенная копия восстановлена; " +
                            "результат последней операции требует проверки.",
                        error
                    )
                }
                throw error
            }

            if (after != before) {
                withContext(NonCancellable) {
                    // Automatic follow-up calculations (for example, budget redistribution
                    // triggered by a just-imported transaction) are part of the preceding
                    // user action. They must not replace its pre-action undo point.
                    if (recordUndoSnapshot) {
                        try {
                            beforeSuccessfulWrite(before)
                        } catch (error: Exception) {
                            runCatching { onUndoSnapshotFailure(error) }
                        }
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
        var repository = getOrOpenVerifiedRepository()
        writeMutex.withLock {
            try {
                repository.readSnapshot()
            } catch (error: Exception) {
                if (!RoomDatabaseCorruptionClassifier.isCorruption(error)) throw error
                repository = recoverCachedRepository(repository, error)
                repository.readSnapshot()
            }
            try {
                operation(repository)
            } catch (error: Exception) {
                if (RoomDatabaseCorruptionClassifier.isCorruption(error)) {
                    runCatching { recoverCachedRepository(repository, error) }
                    throw RoomDatabaseRecoveryException(
                        "База повредилась во время восстановления или отмены. " +
                            "Последняя проверенная копия восстановлена; операция не повторялась.",
                        error
                    )
                }
                throw error
            }
        }
    }

    private suspend fun getOrOpenVerifiedRepository(): RoomBudgetRepository {
        cachedRepository?.let { return it }
        return mutex.withLock {
            cachedRepository?.let { return@withLock it }
            val repository = try {
                buildVerifiedRepository(databaseFactory())
            } catch (error: Exception) {
                if (!RoomDatabaseCorruptionClassifier.isCorruption(error)) throw error
                val recoveredDatabase = restoreAfterCorruption(error) ?: throw error
                buildVerifiedRepository(recoveredDatabase)
            }
            cachedRepository = repository
            repository
        }
    }

    private suspend fun recoverCachedRepository(
        expectedRepository: RoomBudgetRepository,
        cause: Throwable
    ): RoomBudgetRepository = mutex.withLock {
        val current = cachedRepository
        if (current != null && current !== expectedRepository) return@withLock current
        cachedRepository = null
        if (!RoomDatabaseCorruptionClassifier.isCorruption(cause)) throw cause
        val recoveredDatabase = restoreAfterCorruption(cause) ?: throw cause
        buildVerifiedRepository(recoveredDatabase).also { cachedRepository = it }
    }

    private suspend fun restoreAfterCorruption(cause: Throwable): ThunBudgetDatabase? {
        if (!RoomDatabaseCorruptionClassifier.isCorruption(cause)) return null
        return recoverCorruptedDatabase(cause)
    }

    private suspend fun buildVerifiedRepository(database: ThunBudgetDatabase): RoomBudgetRepository {
        val repository = RoomBudgetRepository(database)
        try {
            verifyRoomDatabaseQuickCheck(database)
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            throw RoomDatabaseIntegrityException(
                "SQLite quick_check не подтвердил целостность базы Room.",
                error
            )
        }
        val persistedSnapshot = repository.readSnapshot()
        if (!repository.isMigrationComplete()) {
            throw RoomDatabaseIntegrityException(
                "Room не содержит единственный подтверждённый маркер миграции."
            )
        }
        if (persistedSnapshot.budgetSettings == null) {
            throw RoomDatabaseIntegrityException(
                "В Room отсутствуют обязательные настройки бюджета."
            )
        }

        // Reuse the strict portable-backup validator as the production
        // readiness audit. It checks every table and cross-table invariant.
        try {
            RoomBackupV2Codec.encode(persistedSnapshot, emptyMap())
        } catch (error: Exception) {
            throw RoomDatabaseIntegrityException(
                "Проверка целостности импортированного снимка Room не пройдена: " +
                    (error.message ?: "некорректные данные."),
                error
            )
        }

        val snapshot = try {
            repository.readDomainSnapshot()
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            throw RoomDatabaseIntegrityException(
                "Доменная проверка восстановленных данных Room не пройдена.",
                error
            )
        }
        if (snapshot.budgetSettings == null || snapshot.migrationMarkers.size != 1) {
            throw RoomDatabaseIntegrityException(
                "В Room найдено некорректное состояние настроек или маркера миграции."
            )
        }
        return repository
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
            val recovery = RoomDatabaseCorruptionRecovery(
                context = appContext,
                recreateDatabase = {
                    ThunBudgetDatabase.recreateAfterVerifiedCorruption(appContext)
                }
            )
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
                recoverCorruptedDatabase = { cause ->
                    check(localPreferences.getBoolean(BudgetStorageBackendSelection.ROOM_SELECTED_KEY, false)) {
                        "Room ещё не выбрана. Защищённый перенос повторит импорт из исходных SharedPreferences."
                    }
                    recovery.recover(cause)
                },
                databaseFactory = { ThunBudgetDatabase.getInstance(appContext) }
            )
        }
    }
}
