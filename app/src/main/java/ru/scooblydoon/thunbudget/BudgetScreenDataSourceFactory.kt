package ru.scooblydoon.thunbudget

import android.content.Context

/** Resolves the selected financial source without opening an unselected store. */
internal object BudgetScreenDataSourceFactory {
    fun create(
        context: Context,
        backendOverride: BudgetStorageBackendSelection.Backend? = null,
        legacyStore: BudgetStore? = null
    ): BudgetScreenDataSource {
        val appContext = context.applicationContext
        val preferences = appContext.getSharedPreferences("thunbudget", Context.MODE_PRIVATE)
        val backend = backendOverride ?: BudgetStorageBackendSelection.resolve(
            preferences.getBoolean(BudgetStorageBackendSelection.ROOM_SELECTED_KEY, false)
        )
        return when (backend) {
            BudgetStorageBackendSelection.Backend.SHARED_PREFERENCES ->
                SharedPreferencesBudgetScreenDataSource(legacyStore ?: BudgetStore(appContext))
            BudgetStorageBackendSelection.Backend.ROOM ->
                RoomBudgetScreenDataSource(RoomBudgetRepositoryProvider.forContext(appContext))
        }
    }
}
