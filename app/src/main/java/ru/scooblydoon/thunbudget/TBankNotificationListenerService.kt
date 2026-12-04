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

internal fun normalizeGroupedNotificationPayload(value: String): String =
    value.trim().lowercase()
        .replace(Regex("""\\s+"""), " ")

internal fun shouldIgnoreGroupedNotification(
    hasNotificationGroup: Boolean,
    currentEvent: TBankNotificationParser.ParsedEvent?,
    activeSiblingEvents: List<TBankNotificationParser.ParsedEvent?>,
    alreadyQueuedSiblingNotificationKeys: Set<String>,
    identicalPayloadSiblingNotificationKeys: Set<String>
): Boolean =
    hasNotificationGroup &&
        isParseableBankNotificationCandidate(currentEvent) &&
        activeSiblingEvents.any { sibling ->
            areSameGroupedBankNotificationEvents(currentEvent, sibling) &&
                sibling?.notificationKey?.let {
                    it in alreadyQueuedSiblingNotificationKeys &&
                        it in identicalPayloadSiblingNotificationKeys
                } == true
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
    return elapsed <= 5_000L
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
    val postTimeMillis: Long,
    val sourceApplicationLabel: String?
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
    private val groupedQueueMutex = Mutex()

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
        val sourceApplicationLabel = runCatching {
            packageManager.getApplicationLabel(
                packageManager.getApplicationInfo(packageName, 0)
            ).toString()
        }.getOrNull()
        val postedAt = sbn.postTime
        val notificationWhen = notification.`when`
        val hasNotificationGroup = !sbn.groupKey.isNullOrBlank()

        // Snapshot every sibling (summary and child) before leaving the Android
        // callback. We only suppress this callback later if an equivalent sibling
        // has already been committed to the local review queue.
        val activeGroupSiblings = if (hasNotificationGroup) {
            runCatching {
                activeNotifications.orEmpty()
                    .filter { active ->
                        active.key != sbn.key &&
                            active.packageName == packageName &&
                            active.groupKey == sbn.groupKey
                    }
                    .map { active ->
                        ActiveGroupNotificationSnapshot(
                            packageName = active.packageName,
                            payload = BankNotificationTextExtractor.extract(active.notification),
                            notificationKey = active.key,
                            notificationWhenMillis = active.notification.`when`,
                            postTimeMillis = active.postTime,
                            sourceApplicationLabel = runCatching {
                                packageManager.getApplicationLabel(
                                    packageManager.getApplicationInfo(active.packageName, 0)
                                ).toString()
                            }.getOrNull()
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
                        userCategoryRules = learnedRules,
                        sourceApplicationLabel = sourceApplicationLabel
                    )
                )
                val activeGroupSiblingEvents = activeGroupSiblings.map { sibling ->
                    val siblingTimestamp = TBankNotificationParser.eventTimestampMillis(
                        sibling.notificationWhenMillis,
                        sibling.postTimeMillis
                    )
                    val siblingInput = TBankNotificationParser.Input(
                        packageName = sibling.packageName,
                        title = TBankNotificationParser.combineNotificationTitles(
                            sibling.payload.title,
                            sibling.payload.bigTitle
                        ),
                        text = sibling.payload.text,
                        bigText = sibling.payload.bigText,
                        postTimeMillis = siblingTimestamp,
                        notificationKey = TBankNotificationParser.notificationDeliveryKey(
                            sibling.notificationKey,
                            sibling.notificationWhenMillis,
                            sibling.postTimeMillis
                        ),
                        availableCategories = availableCategoryNames,
                        userCategoryRules = learnedRules,
                        sourceApplicationLabel = sibling.sourceApplicationLabel
                    )
                    TBankNotificationParser.parse(siblingInput)
                }

                val redactedPayload = NotificationPayloadRedactor.redact(
                    payload.redactedSourceText()
                )
                var wasIgnoredAsGroupedDuplicate = false
                val enqueueResult = groupedQueueMutex.withLock {
                    val queuedSiblingKeys = queueRepository.loadAll()
                        .asSequence()
                        .filter { it.sourcePackage == packageName }
                        .mapNotNull { it.notificationKey }
                        .toSet()
                    val currentPayloadIdentity =
                        normalizeGroupedNotificationPayload(payload.redactedSourceText())
                    val identicalPayloadSiblingKeys = activeGroupSiblings
                        .filter { sibling ->
                            normalizeGroupedNotificationPayload(
                                sibling.payload.redactedSourceText()
                            ) == currentPayloadIdentity
                        }
                        .mapNotNull { sibling ->
                            TBankNotificationParser.notificationDeliveryKey(
                                sibling.notificationKey,
                                sibling.notificationWhenMillis,
                                sibling.postTimeMillis
                            )
                        }
                        .toSet()
                    if (shouldIgnoreGroupedNotification(
                            hasNotificationGroup,
                            parsed,
                            activeGroupSiblingEvents,
                            queuedSiblingKeys,
                            identicalPayloadSiblingKeys
                        )
                    ) {
                        wasIgnoredAsGroupedDuplicate = true
                        null
                    } else if (parsed == null || parsed.flow == TBankNotificationParser.Flow.NONE) {
                        null
                    } else {
                        queueRepository.enqueue(parsed, packageName, redactedPayload)
                    }
                }

                if (wasIgnoredAsGroupedDuplicate || enqueueResult == null) {
                    NotificationListenerDiagnosticsStore.onIgnored(applicationContext)
                    return@launch
                }
                when (enqueueResult) {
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
