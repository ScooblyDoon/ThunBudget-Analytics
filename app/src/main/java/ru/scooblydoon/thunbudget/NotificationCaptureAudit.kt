package ru.scooblydoon.thunbudget

import android.content.Context
import java.text.Normalizer
import java.util.Base64
import java.util.Locale
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

internal enum class NotificationCaptureOutcome {
    RECEIVED, RECOGNIZED, DUPLICATE, UNRECOGNIZED, IGNORED, ERROR
}

internal data class NotificationCaptureLogEntry(
    val id: String,
    val sourcePackage: String,
    val sourceLabel: String?,
    val observedAtMillis: Long,
    val outcome: NotificationCaptureOutcome,
    val notificationKey: String?,
    val operationType: String?,
    val flow: String?,
    val amountKopecks: Long?,
    val merchant: String?,
    val details: String?,
    val messagePreview: String
)

internal enum class UnrecognizedNotificationStatus { PENDING, DISMISSED }

internal data class UnrecognizedFinancialNotification(
    val id: String,
    val sourcePackage: String,
    val sourceLabel: String?,
    val notificationKey: String?,
    val observedAtMillis: Long,
    val payloadPreview: String,
    val reason: String,
    val status: UnrecognizedNotificationStatus = UnrecognizedNotificationStatus.PENDING
)

internal enum class UnrecognizedNotificationEnqueueResult {
    INSERTED, ALREADY_PRESENT, QUEUE_FULL, STORAGE_ERROR
}

/** Two bounded, app-private local journals. No notification text is sent to a server. */
internal interface NotificationCaptureAuditStore {
    fun readJournal(): String?
    fun writeJournal(value: String): Boolean
    fun readUnrecognizedQueue(): String?
    fun writeUnrecognizedQueue(value: String): Boolean
}

internal class SharedPreferencesNotificationCaptureAuditStore(context: Context) :
    NotificationCaptureAuditStore {
    private val preferences = context.applicationContext.getSharedPreferences(
        "thunbudget_bank_import",
        Context.MODE_PRIVATE
    )

    override fun readJournal(): String? = preferences.getString(KEY_JOURNAL, null)

    override fun writeJournal(value: String): Boolean =
        preferences.edit().putString(KEY_JOURNAL, value).commit()

    override fun readUnrecognizedQueue(): String? =
        preferences.getString(KEY_UNRECOGNIZED_QUEUE, null)

    override fun writeUnrecognizedQueue(value: String): Boolean =
        preferences.edit().putString(KEY_UNRECOGNIZED_QUEUE, value).commit()

    private companion object {
        const val KEY_JOURNAL = "notification_capture_journal_v1"
        const val KEY_UNRECOGNIZED_QUEUE = "notification_unrecognized_queue_v1"
    }
}

internal class NotificationCaptureAuditRepository(
    private val store: NotificationCaptureAuditStore,
    private val idFactory: () -> String = { UUID.randomUUID().toString() }
) {
    companion object {
        const val MAX_JOURNAL_ENTRIES = 120
        const val MAX_PENDING_UNRECOGNIZED = 150
        private const val MAX_UNRECOGNIZED_ROWS = 250
        private const val JOURNAL_HEADER = "THUNBUDGET_CAPTURE_JOURNAL_V1"
        private const val UNRECOGNIZED_HEADER = "THUNBUDGET_UNRECOGNIZED_QUEUE_V1"
        private const val JOURNAL_FIELD_COUNT = 12
        private const val UNRECOGNIZED_FIELD_COUNT = 8
    }

    @Synchronized
    fun appendEvent(entry: NotificationCaptureLogEntry): Boolean {
        val safeEntry = entry.copy(
            sourcePackage = entry.sourcePackage.trim().take(180),
            sourceLabel = entry.sourceLabel?.trim()?.take(100),
            notificationKey = entry.notificationKey?.take(300),
            merchant = entry.merchant?.let(NotificationPayloadRedactor::redact)?.take(100),
            details = entry.details?.let(NotificationPayloadRedactor::redact)?.take(240),
            messagePreview = NotificationPayloadRedactor.redact(entry.messagePreview).take(600)
        )
        val updated = (decodeJournal(store.readJournal().orEmpty()) + safeEntry)
            .takeLast(MAX_JOURNAL_ENTRIES)
        return runCatching { store.writeJournal(encodeJournal(updated)) }.getOrDefault(false)
    }

    @Synchronized
    fun loadRecent(limit: Int = 40): List<NotificationCaptureLogEntry> =
        decodeJournal(store.readJournal().orEmpty())
            .sortedWith(compareByDescending<NotificationCaptureLogEntry> { it.observedAtMillis }
                .thenByDescending { it.id })
            .take(limit.coerceIn(0, MAX_JOURNAL_ENTRIES))

    @Synchronized
    fun clearJournal(): Boolean =
        runCatching { store.writeJournal(JOURNAL_HEADER) }.getOrDefault(false)

    @Synchronized
    fun enqueueUnrecognized(
        sourcePackage: String,
        sourceLabel: String?,
        notificationKey: String?,
        observedAtMillis: Long,
        payload: String,
        reason: String
    ): UnrecognizedNotificationEnqueueResult {
        val safePackage = sourcePackage.trim().take(180)
        if (safePackage.isBlank()) return UnrecognizedNotificationEnqueueResult.STORAGE_ERROR
        val current = decodeUnrecognized(store.readUnrecognizedQueue().orEmpty()).toMutableList()
        val safeKey = notificationKey?.takeIf(String::isNotBlank)?.take(300)
        if (safeKey != null && current.any {
                it.sourcePackage == safePackage && it.notificationKey == safeKey
            }
        ) return UnrecognizedNotificationEnqueueResult.ALREADY_PRESENT

        if (current.count { it.status == UnrecognizedNotificationStatus.PENDING } >=
            MAX_PENDING_UNRECOGNIZED
        ) return UnrecognizedNotificationEnqueueResult.QUEUE_FULL

        while (current.size >= MAX_UNRECOGNIZED_ROWS) {
            val resolvedIndex = current.indexOfFirst {
                it.status != UnrecognizedNotificationStatus.PENDING
            }
            if (resolvedIndex < 0) return UnrecognizedNotificationEnqueueResult.QUEUE_FULL
            current.removeAt(resolvedIndex)
        }

        val item = UnrecognizedFinancialNotification(
            id = idFactory(),
            sourcePackage = safePackage,
            sourceLabel = sourceLabel?.trim()?.take(100),
            notificationKey = safeKey,
            observedAtMillis = observedAtMillis.coerceAtLeast(0L),
            payloadPreview = NotificationPayloadRedactor.redact(payload).take(1_200),
            reason = NotificationPayloadRedactor.redact(reason).take(240)
        )
        current += item
        return if (runCatching { store.writeUnrecognizedQueue(encodeUnrecognized(current)) }
                .getOrDefault(false)
        ) UnrecognizedNotificationEnqueueResult.INSERTED
        else UnrecognizedNotificationEnqueueResult.STORAGE_ERROR
    }

    @Synchronized
    fun loadPendingUnrecognized(): List<UnrecognizedFinancialNotification> =
        loadAllUnrecognized().filter { it.status == UnrecognizedNotificationStatus.PENDING }

    @Synchronized
    fun loadAllUnrecognized(): List<UnrecognizedFinancialNotification> =
        decodeUnrecognized(store.readUnrecognizedQueue().orEmpty())
            .sortedWith(compareByDescending<UnrecognizedFinancialNotification> { it.observedAtMillis }
                .thenByDescending { it.id })

    /**
     * Keep a scrubbed tombstone for stable Android notification identities so
     * replaying the notification cannot put a dismissed item back into the queue.
     */
    @Synchronized
    fun dismissUnrecognized(id: String): Boolean {
        val current = decodeUnrecognized(store.readUnrecognizedQueue().orEmpty())
        val item = current.firstOrNull { it.id == id &&
            it.status == UnrecognizedNotificationStatus.PENDING } ?: return false
        val replacement = if (item.notificationKey.isNullOrBlank()) {
            null
        } else {
            item.copy(
                payloadPreview = "",
                reason = "",
                status = UnrecognizedNotificationStatus.DISMISSED
            )
        }
        val updated = current.mapNotNull { existing ->
            if (existing.id != id) existing else replacement
        }
        return runCatching { store.writeUnrecognizedQueue(encodeUnrecognized(updated)) }
            .getOrDefault(false)
    }

    private fun encodeJournal(items: List<NotificationCaptureLogEntry>): String = buildString {
        append(JOURNAL_HEADER).append('\n')
        items.forEach { item ->
            val fields = listOf(
                item.id, item.sourcePackage, item.sourceLabel, item.observedAtMillis.toString(),
                item.outcome.name, item.notificationKey, item.operationType, item.flow,
                item.amountKopecks?.toString(), item.merchant, item.details, item.messagePreview
            )
            append(encodeFields(fields)).append('\n')
        }
    }

    private fun decodeJournal(raw: String): List<NotificationCaptureLogEntry> {
        if (raw.isBlank()) return emptyList()
        val lines = raw.lineSequence().toList()
        if (lines.firstOrNull() != JOURNAL_HEADER) return emptyList()
        return lines.drop(1).mapNotNull { line ->
            runCatching {
                val values = decodeFields(line, JOURNAL_FIELD_COUNT)
                NotificationCaptureLogEntry(
                    id = values[0] ?: error("missing id"),
                    sourcePackage = values[1] ?: error("missing source"),
                    sourceLabel = values[2],
                    observedAtMillis = values[3]?.toLong() ?: error("missing timestamp"),
                    outcome = NotificationCaptureOutcome.valueOf(values[4] ?: error("missing outcome")),
                    notificationKey = values[5],
                    operationType = values[6],
                    flow = values[7],
                    amountKopecks = values[8]?.toLong(),
                    merchant = values[9],
                    details = values[10],
                    messagePreview = values[11] ?: ""
                )
            }.getOrNull()
        }.distinctBy { it.id }
    }

    private fun encodeUnrecognized(items: List<UnrecognizedFinancialNotification>): String =
        buildString {
            append(UNRECOGNIZED_HEADER).append('\n')
            items.forEach { item ->
                val fields = listOf(
                    item.id, item.sourcePackage, item.sourceLabel, item.notificationKey,
                    item.observedAtMillis.toString(), item.payloadPreview, item.reason, item.status.name
                )
                append(encodeFields(fields)).append('\n')
            }
        }

    private fun decodeUnrecognized(raw: String): List<UnrecognizedFinancialNotification> {
        if (raw.isBlank()) return emptyList()
        val lines = raw.lineSequence().toList()
        if (lines.firstOrNull() != UNRECOGNIZED_HEADER) return emptyList()
        return lines.drop(1).mapNotNull { line ->
            runCatching {
                val values = decodeFields(line, UNRECOGNIZED_FIELD_COUNT)
                UnrecognizedFinancialNotification(
                    id = values[0] ?: error("missing id"),
                    sourcePackage = values[1] ?: error("missing source"),
                    sourceLabel = values[2],
                    notificationKey = values[3],
                    observedAtMillis = values[4]?.toLong() ?: error("missing timestamp"),
                    payloadPreview = values[5] ?: "",
                    reason = values[6] ?: "",
                    status = UnrecognizedNotificationStatus.valueOf(values[7] ?: error("missing status"))
                )
            }.getOrNull()
        }.distinctBy { it.id }
    }

    private fun encodeFields(fields: List<String?>): String =
        fields.joinToString("\t") { value ->
            value?.let {
                Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(it.toByteArray(Charsets.UTF_8))
            } ?: "~"
        }

    private fun decodeFields(line: String, expectedCount: Int): List<String?> {
        val parts = line.split('\t')
        require(parts.size == expectedCount)
        return parts.map { value ->
            if (value == "~") null
            else String(Base64.getUrlDecoder().decode(value), Charsets.UTF_8)
        }
    }
}

internal object NotificationCaptureAuditRepositoryProvider {
    @Volatile
    private var instance: NotificationCaptureAuditRepository? = null

    fun get(context: Context): NotificationCaptureAuditRepository {
        instance?.let { return it }
        return synchronized(this) {
            instance ?: NotificationCaptureAuditRepository(
                SharedPreferencesNotificationCaptureAuditStore(context.applicationContext)
            ).also { instance = it }
        }
    }
}

/**
 * Detects transaction-like messages that the parser cannot safely classify.
 * A balance-only alert is deliberately excluded; a signed amount followed by
 * a bank counterparty is sufficient evidence for an interbank-transfer candidate.
 */
internal object BankNotificationFinancialCandidateDetector {
    private val amountPattern = Regex(
        """(?iu)(?:^|[^\p{L}\d])(?:\+|[-−–—])?\s*(?:\d{1,3}(?:[\s\u00A0]\d{3})+|\d+)(?:[.,]\d{1,2})?\s*(?:₽|руб(?:\.|лей|ля)?|RUB|RUR|р(?=\s|$|[;:,.]))(?!\p{L})"""
    )
    private val signedCounterpartyPattern = Regex(
        """(?imu)^[\t \u00A0]*[-−–—][\t \u00A0]*\d[\d\t \u00A0]*(?:[.,]\d{1,2})?[\t \u00A0]*(?:₽|руб(?:\.|лей|ля)?|RUB|RUR|р(?=\s|$|[;:,.]))[\t \u00A0]+([^\r\n]{2,64})[\t ]*$"""
    )
    private val balanceCues = listOf("баланс", "остаток", "octatok", "доступно на карте", "доступно на счете", "доступно на счёте")
    private val operationCues = listOf(
        "покуп", "оплат", "списан", "перевод", "перевел", "перевёл",
        "перечислен", "поступлен", "зачислен", "приход", "расход",
        "prihod", "prixod", "prikhod", "raskhod", "racxod", "rashod", "rasxod",
        "пополн", "сбп",
        "система быстрых платежей", "возврат", "возвращен", "вернули",
        "кэшбэк", "кешбэк", "cashback", "purchase", "payment", "transfer",
        "withdrawal", "deposit", "refund"
    )

    fun isPotentialFinancialMessage(raw: String): Boolean {
        val normalizedRaw = normalizeBankNotificationWhitespace(raw)
        if (!amountPattern.containsMatchIn(normalizedRaw)) return false
        // Keep the diagnostic queue aligned with the parser: failed, pending,
        // scheduled and verification notices are not completed financial events.
        if (TBankNotificationParser.isNonFinalNotice(normalizedRaw)) return false
        val normalized = normalize(normalizedRaw)
        val hasOperationCue = operationCues.any(normalized::contains)
        val signedLineCounterparty = signedCounterpartyPattern.find(normalizedRaw)
            ?.groupValues?.getOrNull(1)
        val hasSignedBankCounterparty = signedLineCounterparty
            ?.let(::containsKnownBankCounterpartyCue) == true
        val hasSignedDescriptiveCounterparty =
            signedLineCounterparty?.any(Char::isLetter) == true
        val hasSignedCatalogMerchant = signedLineCounterparty != null &&
            OfflineMerchantCatalog.findMatch(signedLineCounterparty) != null &&
            !containsAny(
                normalized,
                "сбп", "система быстрых платежей", "перевод", "перевели",
                "перечисление", "поступление", "зачисление", "получатель",
                "отправитель", "исходящий", "входящий", "кому:"
            )
        val balanceOnly = balanceCues.any(normalized::contains) &&
            !hasOperationCue && !hasSignedBankCounterparty && !hasSignedCatalogMerchant &&
            !hasSignedDescriptiveCounterparty
        if (balanceOnly) return false
        // Unknown signed payees are retained as unrecognized candidates for manual
        // review. They are never automatically classified as a purchase or transfer.
        return hasOperationCue || hasSignedBankCounterparty ||
            hasSignedCatalogMerchant || hasSignedDescriptiveCounterparty
    }

    private fun normalize(value: String): String =
        Normalizer.normalize(
            value.lowercase(Locale("ru", "RU")).replace('ё', 'е'),
            Normalizer.Form.NFKC
        ).replace(Regex("""\s+"""), " ").trim()

    // Keep detector keyword matching local to this object. The parser's
    // containsAny helper is private to TBankNotificationParser and is not visible here.
    private fun containsAny(value: String, vararg needles: String): Boolean =
        needles.any { needle -> value.contains(needle) }
}


/**
 * Locally generated, redacted diagnostics for a user-requested support report.
 * Nothing is uploaded or transmitted; the caller copies this only after an
 * explicit tap. Notification content is passed through the same redactor used
 * by the capture journal before being included.
 */
internal object NotificationCaptureDiagnosticReport {
    fun build(context: Context): String {
        val safeContext = context.applicationContext
        val listener = NotificationListenerDiagnosticsStore.read(safeContext)
        val sources = BankNotificationSourceSettingsStore(safeContext)
        val repository = NotificationCaptureAuditRepositoryProvider.get(safeContext)
        val events = repository.loadRecent(30).asReversed()
        val pending = repository.loadPendingUnrecognized().take(10)
        val formatter = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss")
            .withZone(ZoneId.systemDefault())

        return buildString {
            appendLine("ThunBudget — локальный отчёт диагностики банковских уведомлений")
            appendLine("Сформирован: " + formatter.format(Instant.now()))
            appendLine("Доступ Android: " + NotificationListenerDiagnosticsStore.isAccessEnabled(safeContext))
            appendLine("Служба подключена: " + listener.listenerConnected)
            appendLine("Режим источников: " + sources.mode().name)
            appendLine("Последнее получение: " + listener.lastNotificationAtMillis.takeIf { it > 0L }
                ?.let { formatter.format(Instant.ofEpochMilli(it)) }.orEmpty().ifBlank { "—" })
            appendLine("Всего callback: " + listener.notificationsReceived)
            appendLine("Уникальных уведомлений: " + listener.uniqueNotifications)
            appendLine("Добавлено в очередь: " + listener.eventsQueued)
            appendLine("Пропущено: " + listener.ignoredNotifications)
            appendLine("Дубликатов: " + listener.duplicateNotifications)
            appendLine("Последняя ошибка: " + (listener.lastError ?: "—"))
            appendLine()
            appendLine("Недавно замеченные приложения:")
            sources.seenSources().take(12).forEach { source ->
                appendLine(
                    "- " + source.packageName + " | " +
                        source.lastSeenAtMillis.takeIf { it > 0L }
                            ?.let { formatter.format(Instant.ofEpochMilli(it)) }.orEmpty().ifBlank { "—" }
                )
            }
            appendLine()
            appendLine("Последние события конвейера (старые → новые):")
            if (events.isEmpty()) appendLine("Событий захвата пока нет.")
            events.forEach { event ->
                appendLine(
                    "[" + formatter.format(Instant.ofEpochMilli(event.observedAtMillis)) + "] " +
                        event.outcome.name + " | " +
                        (event.sourceLabel ?: event.sourcePackage) + " | " + event.sourcePackage
                )
                event.details?.takeIf { it.isNotBlank() }?.let {
                    appendLine("  Детали: " + NotificationPayloadRedactor.redact(it).take(600))
                }
                event.amountKopecks?.let {
                    appendLine("  Сумма: " + java.math.BigDecimal.valueOf(it, 2).stripTrailingZeros().toPlainString())
                }
                event.merchant?.takeIf { it.isNotBlank() }?.let {
                    appendLine("  Получатель/описание: " + NotificationPayloadRedactor.redact(it).take(100))
                }
                event.messagePreview.takeIf { it.isNotBlank() }?.let {
                    appendLine("  Текст: " + NotificationPayloadRedactor.redact(it).take(600))
                }
            }
            appendLine()
            appendLine("Нераспознанные финансовые уведомления в очереди: " + repository.loadPendingUnrecognized().size)
            pending.forEach { item ->
                appendLine(
                    "- " + formatter.format(Instant.ofEpochMilli(item.observedAtMillis)) +
                        " | " + (item.sourceLabel ?: item.sourcePackage) + " | " + item.sourcePackage
                )
                appendLine("  Причина: " + NotificationPayloadRedactor.redact(item.reason))
                appendLine("  Текст: " + NotificationPayloadRedactor.redact(item.payloadPreview).take(600))
            }
        }.take(18_000)
    }
}
