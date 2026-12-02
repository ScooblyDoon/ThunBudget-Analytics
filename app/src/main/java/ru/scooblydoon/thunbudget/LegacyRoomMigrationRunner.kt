package ru.scooblydoon.thunbudget

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Orchestrates the production SharedPreferences-to-Room import.
 *
 * The caller must run this while normal budget mutations are blocked (for
 * example, behind a dedicated first-start migration gate). The runner performs
 * the backup/preflight before opening Room, then checks the exact source
 * fingerprint again after database creation and immediately before import.
 * The final Room store is structurally checked before the caller may commit the
 * backend selector; a confirmed corrupt pre-cutover database can be rebuilt
 * from the same immutable legacy snapshot and imported again.
 */
internal class LegacyRoomMigrationRunner(
    private val currentSourcePreferences: () -> Map<String, *>,
    private val preparePreflight: suspend () -> LegacyRoomMigrationPreflightResult,
    private val createStore: suspend () -> LegacyRoomMigrationStore,
    private val nowEpochMillis: () -> Long = System::currentTimeMillis,
    private val recreateStoreAfterCorruption: suspend (Throwable) -> LegacyRoomMigrationStore? = { null }
) {
    suspend fun migrate(): LegacyRoomMigrationOutcome = withContext(Dispatchers.IO) {
        // Preflight creates and verifies the app-private safety backup before
        // any Room database is opened.
        val preflight = preparePreflight()
        require(
            preflight.safetySnapshot.sourceFingerprint ==
                preflight.sourcePreferencesFingerprint
        ) {
            "Защитная копия не соответствует отпечатку исходных данных."
        }

        verifySourceUnchanged(preflight)

        // Opening Room is deliberately delayed until the old store has passed
        // validation and its safety snapshot has been confirmed.
        suspend fun importAndRead(target: LegacyRoomMigrationStore): Pair<LegacyRoomMigrationImportResult, LegacyRoomDatabaseSnapshot> {
            verifySourceUnchanged(preflight)
            val imported = LegacyRoomMigrationImporter(target).import(
                batch = preflight.batch,
                completedAtEpochMillis = nowEpochMillis()
            )
            val snapshot = target.readSnapshot()
            require(snapshot.matches(preflight.batch)) {
                "Итоговая сверка Room не совпала с исходным снимком."
            }
            target.verifyDatabaseIntegrity()
            return imported to snapshot
        }

        var store = try {
            createStore()
        } catch (error: Exception) {
            if (!RoomDatabaseCorruptionClassifier.isCorruption(error)) throw error
            // Room can fail while opening the database, before the first DAO
            // call. The verified legacy safety copy still permits a safe rebuild.
            recreateStoreAfterCorruption(error) ?: throw error
        }

        val (importResult, persisted) = try {
            importAndRead(store)
        } catch (error: Exception) {
            if (!RoomDatabaseCorruptionClassifier.isCorruption(error)) throw error
            // ROOM_SELECTED_KEY is still false here. The exact legacy source and
            // its verified preflight backup are authoritative, so rebuild only
            // the failed partial Room database and repeat the same import.
            store = recreateStoreAfterCorruption(error) ?: throw error
            importAndRead(store)
        }
        val marker = persisted.migrationMarkers.singleOrNull {
            it.migrationKey == LegacyRoomMigrationMapper.MIGRATION_KEY
        }
        require(marker != null && marker.sourceFingerprint == preflight.batch.sourceFingerprint) {
            "Не удалось подтвердить маркер завершённой миграции Room."
        }

        LegacyRoomMigrationOutcome(
            importResult = importResult,
            safetySnapshot = preflight.safetySnapshot,
            sourcePreferencesFingerprint = preflight.sourcePreferencesFingerprint,
            targetDataFingerprint = preflight.batch.sourceFingerprint,
            completedAtEpochMillis = marker.completedAtEpochMillis,
            summary = preflight.batch.summary
        )
    }

    private fun verifySourceUnchanged(preflight: LegacyRoomMigrationPreflightResult) {
        val currentFingerprint =
            LegacyRoomMigrationPreflightFingerprint.calculate(currentSourcePreferences())
        require(currentFingerprint == preflight.sourcePreferencesFingerprint) {
            "Исходные данные изменились после создания защитной копии. Импорт Room остановлен."
        }
    }
}

internal data class LegacyRoomMigrationOutcome(
    val importResult: LegacyRoomMigrationImportResult,
    val safetySnapshot: SavedLegacyRoomSafetySnapshot,
    /** Hash of the raw, backup-covered SharedPreferences source before conversion. */
    val sourcePreferencesFingerprint: String,
    /** Hash of normalized Room target rows; this is the value stored in the Room migration marker. */
    val targetDataFingerprint: String,
    val completedAtEpochMillis: Long,
    val summary: LegacyRoomMigrationSummary
)


/** Production wiring; Room is opened lazily only after the runner completes preflight. */
internal fun createLegacyRoomMigrationRunner(
    context: Context,
    budgetStore: BudgetStore
): LegacyRoomMigrationRunner {
    val appContext = context.applicationContext
    val preferences = appContext.getSharedPreferences("thunbudget", Context.MODE_PRIVATE)
    return LegacyRoomMigrationRunner(
        currentSourcePreferences = { preferences.all },
        preparePreflight = { budgetStore.prepareRoomMigrationPreflight() },
        createStore = {
            RoomLegacyRoomMigrationStore(
                ThunBudgetDatabase.getInstance(appContext)
            )
        },
        recreateStoreAfterCorruption = { cause ->
            check(!preferences.getBoolean(BudgetStorageBackendSelection.ROOM_SELECTED_KEY, false)) {
                "Повреждённую Room нельзя пересоздавать из legacy-источника после cutover."
            }
            RoomDatabaseCorruptionClassifier.requireCorruption(cause)
            RoomLegacyRoomMigrationStore(
                ThunBudgetDatabase.recreateAfterVerifiedCorruption(appContext)
            )
        }
    )
}
