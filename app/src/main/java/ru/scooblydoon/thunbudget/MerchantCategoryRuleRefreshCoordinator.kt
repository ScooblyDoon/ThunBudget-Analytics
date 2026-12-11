package ru.scooblydoon.thunbudget

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Serializes a committed-expense snapshot refresh against the listener's
 * initial hydration. Both paths use the same process-local coordinator so an
 * older listener snapshot cannot overwrite rules derived from a newer expense
 * write.
 */
internal object MerchantCategoryRuleRefreshCoordinator {
    private val mutex = Mutex()

    suspend fun <T> withLock(block: suspend () -> T): T =
        mutex.withLock { block() }
}

/**
 * Coordinates the listener's initial merchant-history hydration.
 *
 * The finance UI refreshes learned rules from the exact committed expense
 * snapshot after every successful expense write. A listener service instance
 * therefore needs one initial hydration, not a time-based history reload.
 * A failed attempt remains retryable.
 */
internal class NotificationHistoryRuleRefreshGate {
    private var loaded = false
    private var refreshInProgress = false

    @Synchronized
    fun tryBeginRefresh(): Boolean {
        if (loaded || refreshInProgress) return false
        refreshInProgress = true
        return true
    }

    @Synchronized
    fun finishRefresh(successfully: Boolean) {
        check(refreshInProgress) { "No merchant-history refresh is in progress." }
        if (successfully) loaded = true
        refreshInProgress = false
    }

    @Synchronized
    fun isLoaded(): Boolean = loaded
}
