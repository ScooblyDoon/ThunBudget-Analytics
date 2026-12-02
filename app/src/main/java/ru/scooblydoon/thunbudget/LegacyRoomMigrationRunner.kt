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
 */
internal class LegacyRoomMigrationRunner(
    private val currentSourcePreferences: () -> Map<String, *>,
    private val preparePreflight: suspend () -> LegacyRoomMigrationPreflightResult,
    private val createStore: suspend () -> LegacyRoomMigrationStore,
    private val nowEpochMillis: () -> Long = System::currentTimeMillis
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
        val store = createStore()

        // Database creation may take time. Do not import a stale snapshot if
        // legacy preferences changed while Room was being opened.
        verifySourceUnchanged(preflight)

        val completedAt = nowEpochMillis()
        val importResult = LegacyRoomMigrationImporter(store).import(
            batch = preflight.batch,
            completedAtEpochMillis = completedAt
        )

        val persisted = store.readSnapshot()
        require(persisted.matches(preflight.batch)) {
            "Итоговая сверка Room не совпала с исходным снимком."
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
        }
    )
}
