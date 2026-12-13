package ru.scooblydoon.thunbudget

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal fun isTBankGroupSummaryNotification(flags: Int): Boolean =
    (flags and Notification.FLAG_GROUP_SUMMARY) != 0

internal fun normalizeGroupedNotificationPayload(value: String): String =
    value.trim().lowercase()
        .replace(Regex("""\s+"""), " ")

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

private data class IncomingNotificationSnapshot(
    val packageName: String,
    val sourceApplicationLabel: String?,
    val payload: BankNotificationTextPayload,
    val postTimeMillis: Long,
    val notificationWhenMillis: Long,
    val hasNotificationGroup: Boolean,
    val activeGroupSiblings: List<ActiveGroupNotificationSnapshot>,
    val eventTimestampMillis: Long,
    val deliveryKey: String?,
    val parserTitle: String?,
    val diagnosticFieldSummary: String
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
    private val historyRulesRefreshGate = NotificationHistoryRuleRefreshGate()
    private val groupedQueueMutex = Mutex()

    companion object {
        private const val ACTIVE_NOTIFICATION_REPLAY_WINDOW_MILLIS = 48L * 60L * 60L * 1_000L

        @Volatile
        private var connectedListener: TBankNotificationListenerService? = null

        /**
         * Re-scan notifications still visible in Android's notification shade.
         * The callback runs on the main thread after every current item has been
         * processed and committed (or safely rejected) by the local pipeline.
         */
        internal fun requestActiveNotificationScan(onCompleted: (() -> Unit)? = null): Boolean =
            connectedListener?.scanActiveNotifications(onCompleted) ?: false
    }

    private val queueRepository by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        NotificationReviewQueueRepositoryProvider.get(applicationContext)
    }

    private val captureAuditRepository by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        NotificationCaptureAuditRepositoryProvider.get(applicationContext)
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        connectedListener = this
        NotificationListenerDiagnosticsStore.onConnected(applicationContext)
        serviceScope.launch {
            refreshHistoricalCategoryRulesBestEffort()
        }
        // Android explicitly allows getActiveNotifications() after this callback.
        // Re-process recent visible alerts to recover notifications posted while
        // the listener process was unbound or the application was restarting.
        scanActiveNotifications()
    }

    override fun onListenerDisconnected() {
        if (connectedListener === this) connectedListener = null
        NotificationListenerDiagnosticsStore.onDisconnected(applicationContext)
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        if (connectedListener === this) connectedListener = null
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
        if (!historyRulesRefreshGate.tryBeginRefresh()) return
        var refreshedSuccessfully = false
        try {
            // One initial hydration per listener service instance. Subsequent
            // expense writes refresh the derived rules from the exact committed
            // snapshot in MainActivity.saveExpenseCollection(), so notification
            // callbacks must not poll and reload the entire financial ledger.
            MerchantCategoryRuleRefreshCoordinator.withLock {
                val snapshot = BudgetScreenDataSourceFactory.create(applicationContext).load()
                MerchantCategoryRuleStore(applicationContext)
                    .refreshFromExpenseHistory(snapshot.expenses)
            }
            refreshedSuccessfully = true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            // A not-yet-ready financial backend must not block notification capture.
            // The gate remains retryable; a later notification can retry after the backend is ready.
        } finally {
            historyRulesRefreshGate.finishRefresh(refreshedSuccessfully)
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        // Reject non-bank apps before reading any notification text or extras.
        if (!BankNotificationApplicationRegistry.isBankApplication(
                sbn.packageName,
                applicationLabel(sbn.packageName)
            )
        ) return

        val active = if (!sbn.groupKey.isNullOrBlank()) {
            runCatching { activeNotifications.orEmpty().toList() }.getOrDefault(emptyList())
        } else {
            listOf(sbn)
        }
        val snapshot = captureNotificationSnapshot(sbn, active)
        serviceScope.launch { processNotification(snapshot) }
    }

    private fun scanActiveNotifications(onCompleted: (() -> Unit)? = null): Boolean {
        val now = System.currentTimeMillis()
        val cutoff = now - ACTIVE_NOTIFICATION_REPLAY_WINDOW_MILLIS
        val active = runCatching { activeNotifications.orEmpty().toList() }.getOrNull()
            ?: return false
        val recent = active.filter { sbn ->
            sbn.postTime >= cutoff &&
                BankNotificationApplicationRegistry.isBankApplication(
                    sbn.packageName,
                    applicationLabel(sbn.packageName)
                )
        }
        val snapshots = recent.map { sbn -> captureNotificationSnapshot(sbn, recent) }

        serviceScope.launch {
            try {
                snapshots.forEach { processNotification(it) }
            } finally {
                withContext(Dispatchers.Main.immediate) {
                    onCompleted?.invoke()
                }
            }
        }
        return true
    }

    private fun captureNotificationSnapshot(
        sbn: StatusBarNotification,
        activeNotificationsSnapshot: List<StatusBarNotification>
    ): IncomingNotificationSnapshot {
        val notification = sbn.notification
        val payload = BankNotificationTextExtractor.extract(notification)
        val packageName = sbn.packageName
        val sourceApplicationLabel = applicationLabel(packageName)
        val postedAt = sbn.postTime
        val notificationWhen = notification.`when`
        val hasNotificationGroup = !sbn.groupKey.isNullOrBlank()
        val siblings = if (hasNotificationGroup) {
            activeNotificationsSnapshot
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
                        sourceApplicationLabel = applicationLabel(active.packageName)
                    )
                }
        } else {
            emptyList()
        }
        val eventTimestamp = TBankNotificationParser.eventTimestampMillis(notificationWhen, postedAt)
        val deliveryKey = TBankNotificationParser.notificationDeliveryKey(
            sbn.key, notificationWhen, postedAt
        )
        return IncomingNotificationSnapshot(
            packageName = packageName,
            sourceApplicationLabel = sourceApplicationLabel,
            payload = payload,
            postTimeMillis = postedAt,
            notificationWhenMillis = notificationWhen,
            hasNotificationGroup = hasNotificationGroup,
            activeGroupSiblings = siblings,
            eventTimestampMillis = eventTimestamp,
            deliveryKey = deliveryKey,
            parserTitle = TBankNotificationParser.combineNotificationTitles(
                payload.title, payload.bigTitle
            ),
            diagnosticFieldSummary = buildNotificationFieldSummary(sbn, payload)
        )
    }

    private fun applicationLabel(packageName: String): String? = runCatching {
        packageManager.getApplicationLabel(
            packageManager.getApplicationInfo(packageName, 0)
        ).toString()
    }.getOrNull()

    private fun buildNotificationFieldSummary(
        sbn: StatusBarNotification,
        payload: BankNotificationTextPayload
    ): String {
        val notification = sbn.notification
        val extras = notification.extras
        val extraKeys = runCatching {
            extras?.keySet()?.sorted()?.take(40)?.joinToString(",").orEmpty()
        }.getOrDefault("<unavailable>")
        val template = runCatching {
            extras?.getString(Notification.EXTRA_TEMPLATE)
        }.getOrNull()?.take(120)
        fun fieldLength(value: String?): Int = value?.length ?: 0

        return buildString {
            append("fields(title=").append(fieldLength(payload.title))
            append(", bigTitle=").append(fieldLength(payload.bigTitle))
            append(", text=").append(fieldLength(payload.text))
            append(", bigText=").append(fieldLength(payload.bigText)).append(")")
            append("; extrasKeys=").append(extraKeys)
            append("; template=").append(template ?: "—")
            append("; category=").append(notification.category ?: "—")
            append("; flags=").append(notification.flags)
            append("; group=").append(!sbn.groupKey.isNullOrBlank())
            append("; groupSummary=").append(isTBankGroupSummaryNotification(notification.flags))
            append("; notificationKeyPresent=").append(!sbn.key.isNullOrBlank())
        }
    }

    private fun appendCaptureLog(
        snapshot: IncomingNotificationSnapshot,
        outcome: NotificationCaptureOutcome,
        parsed: TBankNotificationParser.ParsedEvent? = null,
        details: String? = null
    ) {
        val saved = captureAuditRepository.appendEvent(
            NotificationCaptureLogEntry(
                id = java.util.UUID.randomUUID().toString(),
                sourcePackage = snapshot.packageName,
                sourceLabel = snapshot.sourceApplicationLabel,
                observedAtMillis = snapshot.eventTimestampMillis,
                outcome = outcome,
                notificationKey = snapshot.deliveryKey,
                operationType = parsed?.operationType?.name,
                flow = parsed?.flow?.name,
                amountKopecks = parsed?.amountKopecks,
                merchant = parsed?.merchant,
                details = details,
                messagePreview = snapshot.payload.redactedSourceText()
            )
        )
        if (!saved) {
            NotificationListenerDiagnosticsStore.onError(
                applicationContext,
                IllegalStateException("Не удалось сохранить локальный журнал захвата.")
            )
        }
    }

    private suspend fun processNotification(snapshot: IncomingNotificationSnapshot) {
        val packageName = snapshot.packageName
        val payload = snapshot.payload
        val postedAt = snapshot.postTimeMillis
        val deliveryKey = snapshot.deliveryKey
        val parserTitle = snapshot.parserTitle
        val activeGroupSiblings = snapshot.activeGroupSiblings
        // Defense in depth for active-notification replay and internal callers.
        // No non-bank source is parsed, audited, or persisted.
        if (!BankNotificationApplicationRegistry.isBankApplication(
                packageName,
                snapshot.sourceApplicationLabel
            )
        ) return

        val sourceText = payload.redactedSourceText()
        val looksFinancial = BankNotificationFinancialCandidateDetector
            .isPotentialFinancialMessage(sourceText)
        val shouldAudit = true
        var parsedEvent: TBankNotificationParser.ParsedEvent? = null

        try {
            NotificationListenerDiagnosticsStore.onNotificationReceived(applicationContext, deliveryKey)
            if (shouldAudit) {
                appendCaptureLog(
                    snapshot,
                    NotificationCaptureOutcome.RECEIVED,
                    details = "Android доставил уведомление службе. " + snapshot.diagnosticFieldSummary
                )
            }

            // Only bank apps are ever shown in the source picker. In all-bank mode
            // every recognized banking app is enabled; selected mode narrows that set.
            val sourceSettings = BankNotificationSourceSettingsStore(applicationContext)
            sourceSettings.recordSeenSource(packageName, postedAt, snapshot.sourceApplicationLabel)
            if (!sourceSettings.isSourceEnabled(packageName, snapshot.sourceApplicationLabel)) {
                NotificationListenerDiagnosticsStore.onIgnored(applicationContext)
                if (looksFinancial) {
                    appendCaptureLog(
                        snapshot,
                        NotificationCaptureOutcome.IGNORED,
                        details = "Источник отключён в настройках импорта. " + snapshot.diagnosticFieldSummary
                    )
                }
                return
            }

            if (!payload.hasContent) {
                NotificationListenerDiagnosticsStore.onIgnored(applicationContext)
                if (shouldAudit) {
                    appendCaptureLog(
                        snapshot,
                        NotificationCaptureOutcome.IGNORED,
                        details = "Уведомление получено, но стандартные текстовые поля Android пусты. " +
                            snapshot.diagnosticFieldSummary
                    )
                }
                return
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

            val parserInput = TBankNotificationParser.Input(
                packageName = packageName,
                title = parserTitle,
                text = payload.text,
                bigText = payload.bigText,
                postTimeMillis = snapshot.eventTimestampMillis,
                notificationKey = deliveryKey,
                availableCategories = availableCategoryNames,
                userCategoryRules = learnedRules,
                sourceApplicationLabel = snapshot.sourceApplicationLabel
            )
            parsedEvent = TBankNotificationParser.parse(parserInput)

            val parsed = parsedEvent
            if (parsed == null ||
                parsed.operationType == TBankNotificationParser.OperationType.UNKNOWN
            ) {
                if (!looksFinancial) {
                    NotificationListenerDiagnosticsStore.onIgnored(applicationContext)
                    if (shouldAudit) {
                        appendCaptureLog(
                            snapshot,
                            NotificationCaptureOutcome.IGNORED,
                            parsed,
                            "Парсер не определил операцию, а предварительный детектор не распознал финансовый шаблон. " +
                                snapshot.diagnosticFieldSummary
                        )
                    }
                    return
                }

                val manualReviewCandidate =
                    TBankNotificationParser.createManualReviewCandidate(parserInput)
                if (manualReviewCandidate != null) {
                    parsedEvent = manualReviewCandidate
                    val redactedPayload = NotificationPayloadRedactor.redact(sourceText)
                    when (queueRepository.enqueue(manualReviewCandidate, packageName, redactedPayload)) {
                        NotificationQueueEnqueueResult.INSERTED -> {
                            NotificationListenerDiagnosticsStore.onQueued(applicationContext)
                            appendCaptureLog(
                                snapshot,
                                NotificationCaptureOutcome.UNRECOGNIZED,
                                manualReviewCandidate,
                                "Операция сохранена в общую очередь. Перед добавлением нужно вручную указать тип, направление и сумму."
                            )
                        }
                        NotificationQueueEnqueueResult.ALREADY_QUEUED,
                        NotificationQueueEnqueueResult.ALREADY_REVIEWED -> {
                            NotificationListenerDiagnosticsStore.onDuplicate(applicationContext)
                            appendCaptureLog(
                                snapshot,
                                NotificationCaptureOutcome.DUPLICATE,
                                manualReviewCandidate,
                                "Нераспознанная операция уже находится в очереди или была обработана."
                            )
                        }
                    }
                    return
                }

                val reason = when {
                    parsed == null -> "Парсер не смог определить тип и параметры финансовой операции."
                    parsed.amountKopecks == null -> "Не удалось однозначно определить сумму операции."
                    else -> "Не удалось определить тип или направление финансовой операции."
                }
                when (
                    captureAuditRepository.enqueueUnrecognized(
                        sourcePackage = packageName,
                        sourceLabel = snapshot.sourceApplicationLabel,
                        notificationKey = deliveryKey,
                        observedAtMillis = snapshot.eventTimestampMillis,
                        payload = sourceText,
                        reason = reason
                    )
                ) {
                    UnrecognizedNotificationEnqueueResult.INSERTED -> {
                        appendCaptureLog(
                            snapshot,
                            NotificationCaptureOutcome.UNRECOGNIZED,
                            parsed,
                            "Сохранено в отдельную очередь проверки: $reason"
                        )
                    }
                    UnrecognizedNotificationEnqueueResult.ALREADY_PRESENT -> {
                        NotificationListenerDiagnosticsStore.onDuplicate(applicationContext)
                        appendCaptureLog(
                            snapshot,
                            NotificationCaptureOutcome.DUPLICATE,
                            parsed,
                            "Это уведомление уже находится в очереди нераспознанных сообщений."
                        )
                    }
                    UnrecognizedNotificationEnqueueResult.QUEUE_FULL -> {
                        val error = IllegalStateException(
                            "Очередь нераспознанных уведомлений заполнена. Сообщение не было удалено автоматически."
                        )
                        NotificationListenerDiagnosticsStore.onError(applicationContext, error)
                        appendCaptureLog(
                            snapshot,
                            NotificationCaptureOutcome.ERROR,
                            parsed,
                            error.message
                        )
                    }
                    UnrecognizedNotificationEnqueueResult.STORAGE_ERROR -> {
                        val error = IllegalStateException(
                            "Не удалось сохранить финансовое уведомление в локальную очередь проверки."
                        )
                        NotificationListenerDiagnosticsStore.onError(applicationContext, error)
                        appendCaptureLog(
                            snapshot,
                            NotificationCaptureOutcome.ERROR,
                            parsed,
                            error.message
                        )
                    }
                }
                return
            }

            if (parsed.flow == TBankNotificationParser.Flow.NONE) {
                NotificationListenerDiagnosticsStore.onIgnored(applicationContext)
                if (looksFinancial) {
                    appendCaptureLog(
                        snapshot,
                        NotificationCaptureOutcome.IGNORED,
                        parsed,
                        "Информационное уведомление без движения денег. " + snapshot.diagnosticFieldSummary
                    )
                }
                return
            }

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

            val redactedPayload = NotificationPayloadRedactor.redact(sourceText)
            var wasIgnoredAsGroupedDuplicate = false
            val enqueueResult = groupedQueueMutex.withLock {
                val queuedSiblingKeys = queueRepository.loadAll()
                    .asSequence()
                    .filter { it.sourcePackage == packageName }
                    .mapNotNull { it.notificationKey }
                    .toSet()
                val currentPayloadIdentity =
                    normalizeGroupedNotificationPayload(sourceText)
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
                        snapshot.hasNotificationGroup,
                        parsed,
                        activeGroupSiblingEvents,
                        queuedSiblingKeys,
                        identicalPayloadSiblingKeys
                    )
                ) {
                    wasIgnoredAsGroupedDuplicate = true
                    null
                } else {
                    queueRepository.enqueue(parsed, packageName, redactedPayload)
                }
            }

            if (wasIgnoredAsGroupedDuplicate) {
                NotificationListenerDiagnosticsStore.onDuplicate(applicationContext)
                appendCaptureLog(
                    snapshot,
                    NotificationCaptureOutcome.DUPLICATE,
                    parsed,
                    "Повторное сообщение в одной группе уведомлений."
                )
                return
            }

            when (enqueueResult) {
                NotificationQueueEnqueueResult.INSERTED -> {
                    NotificationListenerDiagnosticsStore.onQueued(applicationContext)
                    appendCaptureLog(
                        snapshot,
                        NotificationCaptureOutcome.RECOGNIZED,
                        parsed,
                        "Распознано и сохранено в очередь подтверждения импорта."
                    )
                }
                NotificationQueueEnqueueResult.ALREADY_QUEUED,
                NotificationQueueEnqueueResult.ALREADY_REVIEWED -> {
                    NotificationListenerDiagnosticsStore.onDuplicate(applicationContext)
                    appendCaptureLog(
                        snapshot,
                        NotificationCaptureOutcome.DUPLICATE,
                        parsed,
                        "Операция с таким устойчивым идентификатором уже обработана."
                    )
                }
                null -> {
                    NotificationListenerDiagnosticsStore.onIgnored(applicationContext)
                    appendCaptureLog(
                        snapshot,
                        NotificationCaptureOutcome.IGNORED,
                        parsed,
                        "Уведомление не прошло критерии финансовой операции."
                    )
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            NotificationListenerDiagnosticsStore.onError(applicationContext, error)
            if (shouldAudit || parsedEvent != null) {
                appendCaptureLog(
                    snapshot,
                    NotificationCaptureOutcome.ERROR,
                    parsedEvent,
                    (error.message ?: error.javaClass.simpleName) + ". " + snapshot.diagnosticFieldSummary
                )
            }
        }
    }
}
