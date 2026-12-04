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
    hasActiveGroupChildren: Boolean
): Boolean =
    isTBankGroupSummaryNotification(flags) && hasActiveGroupChildren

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
        val extras = notification?.extras
        val hasExtras = extras != null
        val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()
        val bigTitle = extras?.getCharSequence(Notification.EXTRA_TITLE_BIG)?.toString()
        val bigText = extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
        val textParts = buildList {
            listOf(
                Notification.EXTRA_TEXT,
                Notification.EXTRA_SUB_TEXT,
                Notification.EXTRA_INFO_TEXT,
                Notification.EXTRA_SUMMARY_TEXT
            ).forEach { key ->
                extras?.getCharSequence(key)?.toString()?.takeIf { it.isNotBlank() }?.let(::add)
            }
            extras?.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
                ?.mapNotNull { it?.toString()?.takeIf(String::isNotBlank) }
                ?.let(::addAll)
            notification?.tickerText?.toString()?.takeIf { it.isNotBlank() }?.let(::add)
        }.distinct()
        val text = textParts.joinToString("\n").takeIf { it.isNotBlank() }
        val packageName = sbn.packageName
        val postedAt = sbn.postTime
        val notificationWhen = notification?.`when` ?: 0L
        val isGroupSummary = notification?.let { isTBankGroupSummaryNotification(it.flags) } ?: false
        // Some banking apps expose a useful transaction only through the group
        // summary. Prefer child notifications when Android still has them active,
        // but do not discard a summary that has no active individual child.
        val hasActiveGroupChildren = if (isGroupSummary) {
            runCatching {
                activeNotifications.orEmpty().any { active ->
                    active.key != sbn.key &&
                        active.packageName == packageName &&
                        active.groupKey == sbn.groupKey &&
                        !isTBankGroupSummaryNotification(active.notification.flags)
                }
            }.getOrDefault(false)
        } else {
            false
        }
        val eventTimestampMillis = TBankNotificationParser.eventTimestampMillis(notificationWhen, postedAt)
        val deliveryKey = TBankNotificationParser.notificationDeliveryKey(
            sbn.key, notificationWhen, postedAt
        )
        val parserTitle = TBankNotificationParser.combineNotificationTitles(title, bigTitle)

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

                // Ignore aggregate summaries only when the corresponding individual
                // child notifications are still active and will be handled separately.
                // If Android/Sber exposes only the summary, parse its explicit transaction text.
                if (shouldIgnoreGroupSummaryNotification(
                        notification?.flags ?: 0,
                        hasActiveGroupChildren
                    )
                ) {
                    NotificationListenerDiagnosticsStore.onIgnored(applicationContext)
                    return@launch
                }
                if (!hasExtras) {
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
                        text = text,
                        bigText = bigText,
                        postTimeMillis = eventTimestampMillis,
                        notificationKey = deliveryKey,
                        availableCategories = availableCategoryNames,
                        userCategoryRules = learnedRules
                    )
                )
                if (parsed == null || parsed.flow == TBankNotificationParser.Flow.NONE) {
                    NotificationListenerDiagnosticsStore.onIgnored(applicationContext)
                    return@launch
                }

                val payload = NotificationPayloadRedactor.redact(
                    listOfNotNull(title, bigTitle, text, bigText).distinct().joinToString("\n")
                )
                when (queueRepository.enqueue(parsed, packageName, payload)) {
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
