package ru.scooblydoon.thunbudget

import android.content.Context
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
    // Keep the factory last so Kotlin trailing-lambda calls bind to this function parameter.
    private val databaseFactory: () -> ThunBudgetDatabase
) {
    private val mutex = Mutex()
    @Volatile
    private var cachedRepository: RoomBudgetRepository? = null

    suspend fun <T> withReadyRepository(
        operation: suspend (RoomBudgetRepository) -> T
    ): T = withContext(ioDispatcher) {
        val repository = getOrOpenVerifiedRepository()
        operation(repository)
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
            return RoomBudgetRepositoryProvider(
                databaseFactory = {
                    ThunBudgetDatabase.getInstance(appContext)
                }
            )
        }
    }
}
