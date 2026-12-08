package ru.scooblydoon.thunbudget

import android.content.Context

/**
 * One selected-store view of the primary financial paths used by MainActivity.
 * The Room provider is shared by every Room adapter so writes use one common
 * repository cache and one serialized write gate.
 */
internal data class BudgetMainDataSourceSet(
    val backend: BudgetStorageBackendSelection.Backend,
    val screen: BudgetScreenDataSource,
    val expenses: ExpenseWriteDataSource,
    val income: IncomeWriteDataSource,
    val categories: CategoryWriteDataSource,
    val recurringPayments: RecurringPaymentWriteDataSource,
    val flexiblePeriods: FlexiblePeriodWriteDataSource,
    val redistribution: BudgetRedistributionWriteDataSource,
    val backup: BudgetBackupDataSource,
    val automaticBackup: BudgetAutomaticBackupDataSource,
    val reset: BudgetResetDataSource,
    val periodSettings: BudgetPeriodSettingsDataSource,
    val actionUndo: BudgetActionUndoDataSource,
    val roomProvider: RoomBudgetRepositoryProvider?
)

/**
 * The selector defaults to SharedPreferences. Room is only used after the
 * explicit cutover flag has been committed; a failed Room readiness gate never
 * silently falls back to the legacy store.
 */
internal object BudgetMainDataSourceSetFactory {
    fun create(
        context: Context,
        legacyStore: BudgetStore,
        backendOverride: BudgetStorageBackendSelection.Backend? = null
    ): BudgetMainDataSourceSet {
        val appContext = context.applicationContext
        val preferences = appContext.getSharedPreferences("thunbudget", Context.MODE_PRIVATE)
        val backend = backendOverride ?: BudgetStorageBackendSelection.resolve(
            preferences.getBoolean(BudgetStorageBackendSelection.ROOM_SELECTED_KEY, false)
        )

        return when (backend) {
            BudgetStorageBackendSelection.Backend.SHARED_PREFERENCES -> {
                BudgetMainDataSourceSet(
                    backend = backend,
                    screen = SharedPreferencesBudgetScreenDataSource(legacyStore),
                    expenses = SharedPreferencesExpenseWriteDataSource(legacyStore),
                    income = SharedPreferencesIncomeWriteDataSource(legacyStore),
                    categories = SharedPreferencesCategoryWriteDataSource(legacyStore),
                    recurringPayments = SharedPreferencesRecurringPaymentWriteDataSource(legacyStore),
                    flexiblePeriods = SharedPreferencesFlexiblePeriodWriteDataSource(legacyStore),
                    redistribution = SharedPreferencesBudgetRedistributionWriteDataSource(legacyStore),
                    backup = SharedPreferencesBudgetBackupDataSource(legacyStore),
                    automaticBackup = SharedPreferencesBudgetAutomaticBackupDataSource(legacyStore),
                    reset = SharedPreferencesBudgetResetDataSource(legacyStore),
                    periodSettings = SharedPreferencesBudgetPeriodSettingsDataSource(legacyStore),
                    actionUndo = SharedPreferencesBudgetActionUndoDataSource(legacyStore),
                    roomProvider = null
                )
            }

            BudgetStorageBackendSelection.Backend.ROOM -> {
                val provider = RoomBudgetRepositoryProvider.forContext(appContext)
                BudgetMainDataSourceSet(
                    backend = backend,
                    screen = RoomBudgetScreenDataSource(provider),
                    expenses = RoomExpenseWriteDataSource(provider),
                    income = RoomIncomeWriteDataSource(provider),
                    categories = RoomCategoryWriteDataSource(provider, preferences),
                    recurringPayments = RoomRecurringPaymentWriteDataSource(provider),
                    flexiblePeriods = RoomFlexiblePeriodWriteDataSource(provider),
                    redistribution = RoomBudgetRedistributionWriteDataSource(provider),
                    backup = RoomBudgetBackupDataSource(appContext, provider),
                    automaticBackup = RoomBudgetAutomaticBackupDataSource(appContext, provider),
                    reset = RoomBudgetResetDataSource(appContext, provider),
                    periodSettings = RoomBudgetPeriodSettingsDataSource(provider),
                    actionUndo = RoomActionUndoDataSource(appContext, provider),
                    roomProvider = provider
                )
            }
        }
    }
}
