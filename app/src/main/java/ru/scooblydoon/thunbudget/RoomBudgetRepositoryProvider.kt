package ru.scooblydoon.thunbudget

import android.content.Context
import kotlinx.coroutines.CancellationException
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
                try {
                    afterSuccessfulWrite(repository)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    runCatching { onAutomaticBackupFailure(error) }
                }
            }
            result
        }
    }

    private suspend fun getOrOpenVerifiedRepository(): RoomBudgetRepository {
        cachedRepository?.let { return it }
        return mutex.withLock {
            cachedRepository?.let { return@withLock it }

            val repository = RoomBudgetRepository(databaseFactory())
            check(repository.isMigrationComplete()) {
                "Room пока не готова: миграция исходных данных не подтверждена."
            }
            val snapshot = repository.readDomainSnapshot()
            check(snapshot.budgetSettings != null) {
                "Room пока не готова: настройки бюджета не найдены в импортированном снимке."
            }
            check(snapshot.migrationMarkers.size == 1) {
                "Room пока не готова: найдено некорректное состояние маркера миграции."
            }

            cachedRepository = repository
            repository
        }
    }

    companion object {
        fun forContext(context: Context): RoomBudgetRepositoryProvider {
            val appContext = context.applicationContext
            val automaticBackupWriter = RoomAutomaticBackupWriter(appContext)
            return RoomBudgetRepositoryProvider(
                afterSuccessfulWrite = { repository -> automaticBackupWriter.save(repository) },
                onAutomaticBackupFailure = { error ->
                    appContext.getSharedPreferences("thunbudget", Context.MODE_PRIVATE)
                        .edit()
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
