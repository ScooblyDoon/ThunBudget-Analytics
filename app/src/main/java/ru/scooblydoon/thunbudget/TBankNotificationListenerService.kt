package ru.scooblydoon.thunbudget

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal fun isTBankGroupSummaryNotification(flags: Int): Boolean =
    (flags and Notification.FLAG_GROUP_SUMMARY) != 0

internal fun shouldIgnoreGroupSummaryNotification(
    flags: Int,
    summaryEvent: TBankNotificationParser.ParsedEvent?,
    activeGroupChildEvents: List<TBankNotificationParser.ParsedEvent?>
): Boolean =
    isTBankGroupSummaryNotification(flags) &&
        activeGroupChildEvents.any { child ->
            areSameGroupedBankNotificationEvents(summaryEvent, child)
        }

internal fun areSameGroupedBankNotificationEvents(
    first: TBankNotificationParser.ParsedEvent?,
    second: TBankNotificationParser.ParsedEvent?
): Boolean {
    val firstEvent = first ?: return false
    val secondEvent = second ?: return false
    if (
        !isParseableBankNotificationCandidate(firstEvent) ||
        !isParseableBankNotificationCandidate(secondEvent)
    ) return false

    if (
        firstEvent.operationType != secondEvent.operationType ||
        firstEvent.flow != secondEvent.flow ||
        firstEvent.amountKopecks != secondEvent.amountKopecks
    ) return false

    if (
        !firstEvent.merchant.isNullOrBlank() &&
        !secondEvent.merchant.isNullOrBlank() &&
        !firstEvent.merchant.equals(secondEvent.merchant, ignoreCase = true)
    ) return false

    val elapsed = kotlin.math.abs(firstEvent.observedAtMillis - secondEvent.observedAtMillis)
    return elapsed <= 120_000L
}

internal fun isParseableBankNotificationCandidate(
    event: TBankNotificationParser.ParsedEvent?
): Boolean =
    event != null &&
        event.amountKopecks != null &&
        event.operationType !in setOf(
            TBankNotificationParser.OperationType.UNKNOWN,
            TBankNotificationParser.OperationType.BALANCE_NOTICE
        ) &&
        event.flow != TBankNotificationParser.Flow.NONE

private data class ActiveGroupNotificationSnapshot(
    val packageName: String,
    val payload: BankNotificationTextPayload,
    val notificationKey: String,
    val notificationWhenMillis: Long,
    val postTimeMillis: Long
)

/**
 * Universal local listener for transaction notifications from any app package.
 * It only creates review candidates and never writes to the income or expense ledger.
 *
 * NotificationListenerService callbacks run on the app main thread from Android N.
 * All parsing and synchronous SharedPreferences persistence are therefore moved
 * to Dispatchers.IO to keep the system callback responsive.
 */
class TBankNotificationListenerService : NotificationListenerService() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val historyRulesMutex = Mutex()

    @Volatile
    private var historyRulesLoaded = false

    @Volatile
    private var lastHistoryRefreshElapsedMillis = 0L

    private companion object {
        const val HISTORY_REFRESH_INTERVAL_MILLIS = 60_000L
    }

    private val queueRepository by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        NotificationReviewQueueRepositoryProvider.get(applicationContext)
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        NotificationListenerDiagnosticsStore.onConnected(applicationContext)
        serviceScope.launch {
            refreshHistoricalCategoryRulesBestEffort()
        }
    }

    override fun onListenerDisconnected() {
        NotificationListenerDiagnosticsStore.onDisconnected(applicationContext)
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        NotificationListenerDiagnosticsStore.onDisconnected(applicationContext)
        serviceScope.cancel()
        super.onDestroy()
    }

    /**
     * Learn once per listener process from the active financial backend.
     * The same source factory is used by the app UI, so this follows the Room
     * cutover automatically and never reads a stale inactive ledger.
     */
    private suspend fun refreshHistoricalCategoryRulesBestEffort() {
        val now = SystemClock.elapsedRealtime()
        if (
            historyRulesLoaded &&
            now - lastHistoryRefreshElapsedMillis < HISTORY_REFRESH_INTERVAL_MILLIS
        ) return
        try {
            historyRulesMutex.withLock {
                val lockedNow = SystemClock.elapsedRealtime()
                if (
                    historyRulesLoaded &&
                    lockedNow - lastHistoryRefreshElapsedMillis < HISTORY_REFRESH_INTERVAL_MILLIS
                ) return
                val snapshot = BudgetScreenDataSourceFactory.create(applicationContext).load()
                MerchantCategoryRuleStore(applicationContext)
                    .refreshFromExpenseHistory(snapshot.expenses)
                historyRulesLoaded = true
                lastHistoryRefreshElapsedMillis = SystemClock.elapsedRealtime()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            // A not-yet-ready financial backend must not block notification capture.
            // The next notification retries; any previously saved manual rules remain active.
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        // Read Notification extras while the callback is active; pass only immutable
        // strings and scalar metadata to the IO coroutine.
        val notification = sbn.notification
        val payload = BankNotificationTextExtractor.extract(notification)
        val packageName = sbn.packageName
        val postedAt = sbn.postTime
        val notificationWhen = notification.`when`
        val isGroupSummary = isTBankGroupSummaryNotification(notification.flags)

        // Snapshot sibling text before leaving the Android callback. A summary is
        // suppressed only when a sibling can itself be parsed as a transaction.
        val activeGroupChildren = if (isGroupSummary && !sbn.groupKey.isNullOrBlank()) {
            runCatching {
                activeNotifications.orEmpty()
                    .filter { active ->
                        active.key != sbn.key &&
                            active.packageName == packageName &&
                            active.groupKey == sbn.groupKey &&
                            !isTBankGroupSummaryNotification(active.notification.flags)
                    }
                    .map { active ->
                        ActiveGroupNotificationSnapshot(
                            packageName = active.packageName,
                            payload = BankNotificationTextExtractor.extract(active.notification),
                            notificationKey = active.key,
                            notificationWhenMillis = active.notification.`when`,
                            postTimeMillis = active.postTime
                        )
                    }
            }.getOrDefault(emptyList())
        } else {
            emptyList()
        }

        val eventTimestampMillis = TBankNotificationParser.eventTimestampMillis(notificationWhen, postedAt)
        val deliveryKey = TBankNotificationParser.notificationDeliveryKey(
            sbn.key, notificationWhen, postedAt
        )
        val parserTitle = TBankNotificationParser.combineNotificationTitles(
            payload.title, payload.bigTitle
        )

        serviceScope.launch {
            try {
                NotificationListenerDiagnosticsStore.onNotificationReceived(applicationContext, deliveryKey)

                // Track observed app packages locally so the user can choose sources.
                // Default mode accepts all apps; selected-only mode applies an explicit allowlist.
                val sourceSettings = BankNotificationSourceSettingsStore(applicationContext)
                sourceSettings.recordSeenSource(packageName, postedAt)
                if (!sourceSettings.isSourceEnabled(packageName)) {
                    NotificationListenerDiagnosticsStore.onIgnored(applicationContext)
                    return@launch
                }

                if (!payload.hasContent) {
                    NotificationListenerDiagnosticsStore.onIgnored(applicationContext)
                    return@launch
                }

                refreshHistoricalCategoryRulesBestEffort()

                val merchantRules = MerchantCategoryRuleStore(applicationContext)
                val builtInCategories = listOf(
                    "Продукты", "Транспорт", "Жильё и ЖКХ", "Кафе и развлечения",
                    "Покупки", "Здоровье", "Накопления", "Другое"
                )
                val learnedRules = merchantRules.load()
                val availableCategoryNames = merchantRules.availableCategoryNames(builtInCategories)
                TBankNotificationParser.installMerchantCatalog(OfflineMerchantCatalog.load(applicationContext))

                val parsed = TBankNotificationParser.parse(
                    TBankNotificationParser.Input(
                        packageName = packageName,
                        title = parserTitle,
                        text = payload.text,
                        bigText = payload.bigText,
                        postTimeMillis = eventTimestampMillis,
                        notificationKey = deliveryKey,
                        availableCategories = availableCategoryNames,
                        userCategoryRules = learnedRules
                    )
                )
                val activeGroupChildEvents = activeGroupChildren.map { child ->
                    val childTimestamp = TBankNotificationParser.eventTimestampMillis(
                        child.notificationWhenMillis,
                        child.postTimeMillis
                    )
                    val childInput = TBankNotificationParser.Input(
                        packageName = child.packageName,
                        title = TBankNotificationParser.combineNotificationTitles(
                            child.payload.title,
                            child.payload.bigTitle
                        ),
                        text = child.payload.text,
                        bigText = child.payload.bigText,
                        postTimeMillis = childTimestamp,
                        notificationKey = TBankNotificationParser.notificationDeliveryKey(
                            child.notificationKey,
                            child.notificationWhenMillis,
                            child.postTimeMillis
                        ),
                        availableCategories = availableCategoryNames,
                        userCategoryRules = learnedRules
                    )
                    TBankNotificationParser.parse(childInput)
                }
                if (shouldIgnoreGroupSummaryNotification(
                        notification.flags,
                        parsed,
                        activeGroupChildEvents
                    )
                ) {
                    NotificationListenerDiagnosticsStore.onIgnored(applicationContext)
                    return@launch
                }
                if (parsed == null || parsed.flow == TBankNotificationParser.Flow.NONE) {
                    NotificationListenerDiagnosticsStore.onIgnored(applicationContext)
                    return@launch
                }

                val redactedPayload = NotificationPayloadRedactor.redact(
                    payload.redactedSourceText()
                )
                when (queueRepository.enqueue(parsed, packageName, redactedPayload)) {
                    NotificationQueueEnqueueResult.INSERTED ->
                        NotificationListenerDiagnosticsStore.onQueued(applicationContext)
                    NotificationQueueEnqueueResult.ALREADY_QUEUED,
                    NotificationQueueEnqueueResult.ALREADY_REVIEWED ->
                        NotificationListenerDiagnosticsStore.onDuplicate(applicationContext)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                NotificationListenerDiagnosticsStore.onError(
                    applicationContext,
                    error
                )
            }
        }
    }
}
