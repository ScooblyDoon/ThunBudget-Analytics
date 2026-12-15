package ru.scooblydoon.thunbudget

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Base64
import java.util.UUID

interface NotificationQueueStore {
    fun read(): String?
    fun write(value: String): Boolean
}

/** CONFIRMED is the legacy diagnostic state; IMPORTED means the finance ledger write succeeded. */
enum class NotificationQueueStatus { PENDING, CONFIRMED, REJECTED, IMPORTED, ACKNOWLEDGED, DISMISSED }
enum class NotificationQueueEnqueueResult { INSERTED, ALREADY_QUEUED, ALREADY_REVIEWED }

data class NotificationQueueItem(
    val id: String,
    val sourcePackage: String,
    val notificationKey: String?,
    val bankReferenceId: String?,
    val operationType: String,
    val flow: String,
    val amountKopecks: Long?,
    val currency: String?,
    val merchant: String?,
    val category: String?,
    val observedAtMillis: Long,
    val confidence: Double,
    val reviewReasons: List<String>,
    val sourcePayload: String,
    val status: NotificationQueueStatus = NotificationQueueStatus.PENDING,
    val editedAmountKopecks: Long? = null,
    val amountWasCleared: Boolean = false,
    val editedFlow: String? = null,
    val editedMerchant: String? = null,
    val editedCategory: String? = null,
    val decisionAtMillis: Long? = null,
    val editedDateIso: String? = null,
    val importedLedgerId: String? = null
) {
    val effectiveAmountKopecks: Long? get() =
        if (amountWasCleared) null else editedAmountKopecks ?: amountKopecks
    val effectiveFlow: String get() = editedFlow ?: flow
    val effectiveMerchant: String? get() = editedMerchant ?: merchant
    val effectiveCategory: String? get() = editedCategory ?: category
    val effectiveDateIso: String get() = editedDateIso ?: runCatching {
        Instant.ofEpochMilli(observedAtMillis).atZone(ZoneId.systemDefault()).toLocalDate().toString()
    }.getOrDefault(LocalDate.now().toString())
    val isActionable: Boolean
        get() = status == NotificationQueueStatus.PENDING || status == NotificationQueueStatus.CONFIRMED
    val stableDeduplicationKey: String?
        get() {
            val namespace = if (sourcePackage == TBankNotificationParser.T_BANK_PACKAGE) "tbank" else "bank"
            return bankReferenceId?.takeIf(String::isNotBlank)?.let { "$namespace:$sourcePackage:$it" }
                ?: notificationKey?.takeIf(String::isNotBlank)?.let { "$namespace:$sourcePackage:$it" }
        }
}

/** Offline-first review queue, isolated from both financial ledgers. */
class NotificationReviewQueueRepository(
    private val store: NotificationQueueStore,
    private val idFactory: () -> String = { UUID.randomUUID().toString() }
) {
    companion object {
        private const val HEADER_V1 = "THUNBUDGET_NOTIFICATION_QUEUE_V1"
        private const val HEADER_V2 = "THUNBUDGET_NOTIFICATION_QUEUE_V2"
        private const val HEADER = "THUNBUDGET_NOTIFICATION_QUEUE_V3"
        private const val FIELD_COUNT_V1 = 21
        private const val FIELD_COUNT_V2 = 22
        private const val FIELD_COUNT = 24
        private const val MAX_SOURCE_PAYLOAD_CHARS = 2_000
        private const val SBER_REDELIVERY_WINDOW_MILLIS = 5_000L

        private val SBER_TRANSFER_OPERATION_TYPES = setOf(
            TBankNotificationParser.OperationType.TRANSFER_IN.name,
            TBankNotificationParser.OperationType.TRANSFER_OUT.name
        )
    }

    /**
     * The listener service and MainActivity share one process-wide repository.
     * Keep its decoded snapshot in memory so repeated UI refreshes and grouped
     * notification callbacks do not repeatedly Base64-decode and sort the same
     * SharedPreferences payload. The persisted value remains authoritative
     * across process restarts.
     */
    private var cachedItems: List<NotificationQueueItem>? = null
    private var cachedByStableKey: Map<String, NotificationQueueItem> = emptyMap()

    private data class SberQueueEventKey(
        val sourcePackage: String,
        val operationType: String,
        val flow: String,
        val amountKopecks: Long,
        val currency: String?,
        val category: String?,
        val bankReferenceId: String?,
        val reviewReasons: List<String>,
        val normalizedCounterparty: String,
        val editedAmountKopecks: Long?,
        val amountWasCleared: Boolean,
        val editedFlow: String?,
        val editedMerchant: String?,
        val editedCategory: String?,
        val editedDateIso: String?,
        val importedLedgerId: String?,
        val normalizedSourcePayload: String
    )

    @Synchronized
    fun loadAll(): List<NotificationQueueItem> {
        cachedItems?.let { return it }

        val decoded = decode(store.read().orEmpty())
        val coalesced = coalescePersistedSberRedeliveries(decoded)
        if (coalesced.size != decoded.size) {
            // Never hide a failed cleanup: leave the cache empty so the next
            // read retries the same conservative migration/repair.
            if (!persist(coalesced)) {
                return decoded.sortedWith(
                    compareBy<NotificationQueueItem> { it.observedAtMillis }.thenBy { it.id }
                )
            }
            return cachedItems ?: coalesced.sortedWith(
                compareBy<NotificationQueueItem> { it.observedAtMillis }.thenBy { it.id }
            )
        }
        return updateCache(coalesced)
    }

    @Synchronized
    fun loadPending(): List<NotificationQueueItem> =
        loadAll().filter { it.status == NotificationQueueStatus.PENDING }

    /** Includes old CONFIRMED diagnostic entries that have not yet been added to a ledger. */
    @Synchronized
    fun loadActionable(): List<NotificationQueueItem> = loadAll().filter { it.isActionable }

    @Synchronized
    fun enqueue(
        event: TBankNotificationParser.ParsedEvent,
        sourcePackage: String,
        sourcePayload: String
    ): NotificationQueueEnqueueResult {
        require(sourcePackage.isNotBlank()) { "Не удалось определить приложение-источник уведомления." }
        val current = loadAll().toMutableList()
        val key = event.safeDeduplicationKey
        if (key != null) {
            val existing = cachedByStableKey[key]
            if (existing != null) return if (existing.status == NotificationQueueStatus.PENDING)
                NotificationQueueEnqueueResult.ALREADY_QUEUED else NotificationQueueEnqueueResult.ALREADY_REVIEWED
        }

        // Sber can re-post the same transfer under a new Android postTime/key.
        // The Android identity check above must retain postTime so a later
        // transaction in a reused notification slot is not collapsed. This
        // second, narrowly scoped fingerprint catches only exact Sber transfer
        // re-deliveries: same package, operation, direction, amount, counterparty,
        // full redacted payload and a very short event-time window. Payload equality
        // also keeps two real payments apart when the displayed balance changes.
        val semanticMatches = if (
            SberBankNotificationSourceAdapter.supports(sourcePackage) &&
            event.operationType.name in SBER_TRANSFER_OPERATION_TYPES &&
            event.amountKopecks != null
        ) {
            current.filter { existing ->
                isSameSberTransferRedelivery(
                    existing = existing,
                    event = event,
                    sourcePackage = sourcePackage,
                    sourcePayload = sourcePayload
                )
            }
        } else {
            emptyList()
        }
        if (semanticMatches.isNotEmpty()) {
            val keeper = semanticMatches.maxWithOrNull(
                compareBy<NotificationQueueItem> { duplicateStatusPriority(it.status) }
                    .thenBy { -it.observedAtMillis }
            )!!
            val matchingIds = semanticMatches.mapTo(mutableSetOf()) { it.id }
            val coalesced = current.filterNot { it.id in matchingIds && it.id != keeper.id }
            if (coalesced.size != current.size) {
                check(persist(coalesced)) {
                    "Не удалось удалить повторные карточки одного уведомления Сбера."
                }
            }
            return if (keeper.status == NotificationQueueStatus.PENDING)
                NotificationQueueEnqueueResult.ALREADY_QUEUED
            else NotificationQueueEnqueueResult.ALREADY_REVIEWED
        }

        current += NotificationQueueItem(
            id = idFactory(),
            sourcePackage = sourcePackage,
            notificationKey = event.notificationKey,
            bankReferenceId = event.bankReferenceId,
            operationType = event.operationType.name,
            flow = event.flow.name,
            amountKopecks = event.amountKopecks,
            currency = event.currency,
            merchant = event.merchant,
            category = event.category,
            observedAtMillis = event.observedAtMillis,
            confidence = event.confidence,
            reviewReasons = event.reviewReasons.map { it.name },
            sourcePayload = sourcePayload.take(MAX_SOURCE_PAYLOAD_CHARS)
        )
        check(persist(current)) { "Не удалось сохранить очередь уведомлений." }
        return NotificationQueueEnqueueResult.INSERTED
    }

    @Synchronized
    fun editPending(
        id: String,
        amountKopecks: Long? = null,
        flow: String? = null,
        merchant: String? = null,
        category: String? = null,
        clearAmount: Boolean = false,
        dateIso: String? = null
    ): Boolean {
        require(amountKopecks == null || amountKopecks > 0L) { "Сумма должна быть больше нуля." }
        require(flow == null || runCatching { TBankNotificationParser.Flow.valueOf(flow) }.isSuccess) {
            "Недопустимое направление операции."
        }
        if (dateIso != null) require(runCatching { LocalDate.parse(dateIso) }.isSuccess) {
            "Дата операции указана неверно."
        }
        val current = loadAll()
        val item = current.firstOrNull { it.id == id && it.isActionable } ?: return false
        val updated = item.copy(
            editedAmountKopecks = amountKopecks,
            amountWasCleared = clearAmount,
            editedFlow = flow?.takeIf(String::isNotBlank),
            editedMerchant = merchant?.trim()?.takeIf(String::isNotEmpty),
            editedCategory = category?.trim()?.takeIf(String::isNotEmpty),
            editedDateIso = dateIso
        )
        return persist(current.map { if (it.id == id) updated else it })
    }

    /**
     * Reconciles old queued notification data with the current parser.
     * Only missing/unresolved base fields are filled; explicit user edits,
     * status and the original source payload are never overwritten.
     */
    @Synchronized
    fun reconcileParsedCandidate(
        id: String,
        event: TBankNotificationParser.ParsedEvent
    ): Boolean {
        val current = loadAll()
        val item = current.firstOrNull { it.id == id && it.isActionable } ?: return false
        if (event.operationType == TBankNotificationParser.OperationType.UNKNOWN ||
            event.operationType == TBankNotificationParser.OperationType.BALANCE_NOTICE ||
            event.flow == TBankNotificationParser.Flow.NONE
        ) return false

        val amount = if (
            item.amountKopecks == null && item.editedAmountKopecks == null && !item.amountWasCleared
        ) event.amountKopecks ?: item.amountKopecks else item.amountKopecks

        val flow = if (
            item.flow == TBankNotificationParser.Flow.REVIEW.name && item.editedFlow == null &&
            event.flow in setOf(TBankNotificationParser.Flow.EXPENSE, TBankNotificationParser.Flow.INCOME)
        ) event.flow.name else item.flow

        val isTransfer = event.operationType in setOf(
            TBankNotificationParser.OperationType.TRANSFER_IN,
            TBankNotificationParser.OperationType.TRANSFER_OUT,
            TBankNotificationParser.OperationType.OWN_ACCOUNT_TRANSFER
        )
        val merchant = when {
            item.editedMerchant != null -> item.merchant
            isTransfer -> event.merchant
            item.merchant.isNullOrBlank() -> event.merchant ?: item.merchant
            else -> item.merchant
        }

        val category = if (
            item.editedCategory == null &&
            (item.category.isNullOrBlank() ||
                item.category.equals("Другое", ignoreCase = true) ||
                item.category.equals("Прочее", ignoreCase = true) ||
                item.category.equals("Без категории", ignoreCase = true))
        ) event.category ?: item.category else item.category

        val unresolvedReasons = if (amount != null && flow != TBankNotificationParser.Flow.REVIEW.name) {
            (item.reviewReasons + event.reviewReasons.map { it.name })
                .filterNot { it == TBankNotificationParser.ReviewReason.AMBIGUOUS_AMOUNT.name }
                .distinct()
        } else {
            (item.reviewReasons + event.reviewReasons.map { it.name }).distinct()
        }

        val updated = item.copy(
            amountKopecks = amount,
            flow = flow,
            merchant = merchant,
            category = category,
            reviewReasons = unresolvedReasons,
            confidence = maxOf(item.confidence, event.confidence)
        )
        if (updated == item) return false
        return persist(current.map { if (it.id == id) updated else it })
    }

    /** Legacy diagnostic transition. This only records that a user reviewed the candidate. */
    @Synchronized
    fun confirm(id: String, decidedAtMillis: Long): Boolean =
        transition(id, NotificationQueueStatus.CONFIRMED, decidedAtMillis)

    /**
     * A confirmed internal movement leaves the review inbox without being
     * written as income or expense; general account-transfer history is not
     * part of the current financial ledger yet.
     */
    @Synchronized
    fun acknowledgeInternalTransfer(id: String, decidedAtMillis: Long): Boolean {
        val current = loadAll()
        val item = current.firstOrNull { it.id == id && it.isActionable } ?: return false
        if (BankNotificationFlowResolver.resolve(item) != TBankNotificationParser.Flow.INTERNAL) return false
        if ((item.effectiveAmountKopecks ?: 0L) <= 0L) return false
        return persist(current.map {
            if (it.id == id) item.copy(
                status = NotificationQueueStatus.ACKNOWLEDGED,
                decisionAtMillis = decidedAtMillis
            ) else it
        })
    }

    /** Call only after the expense/income write has completed successfully. */
    @Synchronized
    fun markImported(id: String, ledgerId: String, importedAtMillis: Long): Boolean {
        require(ledgerId.isNotBlank()) { "Не указан идентификатор финансовой записи." }
        val current = loadAll()
        val item = current.firstOrNull { it.id == id && it.isActionable } ?: return false
        return persist(current.map {
            if (it.id == id) item.copy(
                status = NotificationQueueStatus.IMPORTED,
                decisionAtMillis = importedAtMillis,
                importedLedgerId = ledgerId
            ) else it
        })
    }

    @Synchronized
    fun reject(id: String, decidedAtMillis: Long): Boolean =
        transition(id, NotificationQueueStatus.REJECTED, decidedAtMillis)

    /**
     * Removes an unused notification from the review inbox without touching
     * the income/expense ledgers. When a stable bank identity is available,
     * retain only a scrubbed tombstone so refresh/re-delivery cannot bring the
     * same unwanted notification back. Rows without a stable identity are
     * physically removed because there is no safe deduplication key to retain.
     */
    @Synchronized
    fun dismiss(id: String, dismissedAtMillis: Long): Boolean {
        val current = loadAll()
        val item = current.firstOrNull { it.id == id && it.isActionable } ?: return false
        val replacement = if (item.stableDeduplicationKey.isNullOrBlank()) {
            null
        } else {
            item.copy(
                operationType = TBankNotificationParser.OperationType.UNKNOWN.name,
                flow = TBankNotificationParser.Flow.REVIEW.name,
                amountKopecks = null,
                currency = null,
                merchant = null,
                category = null,
                confidence = 0.0,
                reviewReasons = emptyList(),
                sourcePayload = "",
                status = NotificationQueueStatus.DISMISSED,
                editedAmountKopecks = null,
                amountWasCleared = false,
                editedFlow = null,
                editedMerchant = null,
                editedCategory = null,
                decisionAtMillis = dismissedAtMillis,
                editedDateIso = null,
                importedLedgerId = null
            )
        }
        val updated = current.mapNotNull { existing ->
            if (existing.id != id) existing else replacement
        }
        return persist(updated)
    }

    /**
     * Remove only already-persisted Sber re-deliveries when the review inbox is
     * read. This also repairs duplicate cards created by earlier releases even
     * when Android no longer has the original notification active to replay.
     *
     * Grouping requires the same source, transfer type/direction, amount,
     * counterparty and exact redacted payload, with the whole group's time span
     * inside the short redelivery window. A stronger reviewed/imported state wins.
     */
    private fun coalescePersistedSberRedeliveries(
        items: List<NotificationQueueItem>
    ): List<NotificationQueueItem> {
        // Only Sber transfer pairs can ever satisfy isSameSberQueueEvent().
        // Keep every other bank event out of the grouping scan entirely.
        val untouched = mutableListOf<NotificationQueueItem>()
        val candidates = mutableListOf<Pair<SberQueueEventKey, NotificationQueueItem>>()
        items.forEach { item ->
            val key = sberQueueEventKeyOrNull(item)
            if (key == null) untouched += item else candidates += key to item
        }
        if (candidates.isEmpty()) return items

        // Items are grouped by every field used by isSameSberQueueEvent().
        // Within one exact-key bucket, only the newest group can still be
        // inside the 5-second window: a later group starts only after the
        // preceding group's window has expired. This preserves the old
        // first-match grouping rule without scanning all historical groups.
        candidates.sortBy { it.second.observedAtMillis }
        val groups = mutableListOf<MutableList<NotificationQueueItem>>()
        val latestGroupByKey = mutableMapOf<SberQueueEventKey, MutableList<NotificationQueueItem>>()

        candidates.forEach { (key, candidate) ->
            val latestGroup = latestGroupByKey[key]
            if (latestGroup != null &&
                candidate.observedAtMillis - latestGroup.first().observedAtMillis <= SBER_REDELIVERY_WINDOW_MILLIS
            ) {
                latestGroup += candidate
            } else {
                val newGroup = mutableListOf(candidate)
                groups += newGroup
                latestGroupByKey[key] = newGroup
            }
        }

        val keepers = groups.map { group ->
            group.maxWithOrNull(
                compareBy<NotificationQueueItem> { duplicateStatusPriority(it.status) }
                    .thenBy { -it.observedAtMillis }
            )!!
        }
        return untouched + keepers
    }

    private fun sberQueueEventKeyOrNull(item: NotificationQueueItem): SberQueueEventKey? {
        if (!SberBankNotificationSourceAdapter.supports(item.sourcePackage)) return null
        if (item.operationType !in SBER_TRANSFER_OPERATION_TYPES
        ) return null
        val amount = item.amountKopecks ?: return null

        return SberQueueEventKey(
            sourcePackage = item.sourcePackage,
            operationType = item.operationType,
            flow = item.flow,
            amountKopecks = amount,
            currency = item.currency,
            category = item.category,
            bankReferenceId = item.bankReferenceId,
            reviewReasons = item.reviewReasons,
            normalizedCounterparty = normalizeDuplicatePayload(item.merchant.orEmpty()),
            editedAmountKopecks = item.editedAmountKopecks,
            amountWasCleared = item.amountWasCleared,
            editedFlow = item.editedFlow,
            editedMerchant = item.editedMerchant,
            editedCategory = item.editedCategory,
            editedDateIso = item.editedDateIso,
            importedLedgerId = item.importedLedgerId,
            normalizedSourcePayload = normalizeDuplicatePayload(item.sourcePayload)
        )
    }

    private fun isSameSberQueueEvent(
        first: NotificationQueueItem,
        second: NotificationQueueItem
    ): Boolean {
        if (!SberBankNotificationSourceAdapter.supports(first.sourcePackage)) return false
        if (first.sourcePackage != second.sourcePackage) return false
        if (first.operationType !in SBER_TRANSFER_OPERATION_TYPES
        ) return false
        if (first.operationType != second.operationType || first.flow != second.flow) return false
        if (first.amountKopecks == null || first.amountKopecks != second.amountKopecks) return false
        if (first.currency != second.currency || first.category != second.category) return false
        if (first.bankReferenceId != second.bankReferenceId) return false
        if (first.reviewReasons != second.reviewReasons) return false
        if (!sameCounterparty(first.merchant, second.merchant)) return false
        if (!sameUserReviewData(first, second)) return false
        return normalizeDuplicatePayload(first.sourcePayload) ==
            normalizeDuplicatePayload(second.sourcePayload)
    }

    /**
     * Never delete a row carrying different user edits or a different imported
     * ledger link. When values differ we cannot prove which copy owns the user's
     * intended correction, so both rows remain visible for manual resolution.
     */
    private fun sameUserReviewData(
        first: NotificationQueueItem,
        second: NotificationQueueItem
    ): Boolean =
        first.editedAmountKopecks == second.editedAmountKopecks &&
            first.amountWasCleared == second.amountWasCleared &&
            first.editedFlow == second.editedFlow &&
            first.editedMerchant == second.editedMerchant &&
            first.editedCategory == second.editedCategory &&
            first.editedDateIso == second.editedDateIso &&
            first.importedLedgerId == second.importedLedgerId

    private fun isSameSberTransferRedelivery(
        existing: NotificationQueueItem,
        event: TBankNotificationParser.ParsedEvent,
        sourcePackage: String,
        sourcePayload: String
    ): Boolean {
        if (!SberBankNotificationSourceAdapter.supports(sourcePackage)) return false
        if (existing.sourcePackage != sourcePackage) return false
        if (event.operationType.name !in SBER_TRANSFER_OPERATION_TYPES
        ) return false
        if (existing.operationType != event.operationType.name || existing.flow != event.flow.name) return false
        if (event.amountKopecks == null || existing.amountKopecks != event.amountKopecks) return false
        if (!sameCounterparty(existing.merchant, event.merchant)) return false
        val elapsed = kotlin.math.abs(existing.observedAtMillis - event.observedAtMillis)
        if (elapsed > SBER_REDELIVERY_WINDOW_MILLIS) return false
        return normalizeDuplicatePayload(existing.sourcePayload) == normalizeDuplicatePayload(sourcePayload)
    }

    private fun sameCounterparty(first: String?, second: String?): Boolean =
        normalizeDuplicatePayload(first.orEmpty()) == normalizeDuplicatePayload(second.orEmpty())

    private fun normalizeDuplicatePayload(value: String): String =
        normalizeBankNotificationWhitespace(value)
            .lowercase()
            .replace(Regex("""\s+"""), " ")
            .trim()

    private fun duplicateStatusPriority(status: NotificationQueueStatus): Int = when (status) {
        NotificationQueueStatus.IMPORTED -> 6
        NotificationQueueStatus.DISMISSED -> 5
        NotificationQueueStatus.REJECTED -> 4
        NotificationQueueStatus.ACKNOWLEDGED -> 3
        NotificationQueueStatus.CONFIRMED -> 2
        NotificationQueueStatus.PENDING -> 1
    }

    private fun transition(id: String, status: NotificationQueueStatus, at: Long): Boolean {
        val current = loadAll()
        val item = current.firstOrNull { it.id == id && it.isActionable } ?: return false
        return persist(current.map { if (it.id == id) item.copy(status = status, decisionAtMillis = at) else it })
    }

    private fun persist(items: List<NotificationQueueItem>): Boolean {
        val saved = runCatching { store.write(encode(items)) }.getOrDefault(false)
        if (saved) updateCache(items)
        return saved
    }

    private fun updateCache(items: List<NotificationQueueItem>): List<NotificationQueueItem> {
        val ordered = items.sortedWith(
            compareBy<NotificationQueueItem> { it.observedAtMillis }.thenBy { it.id }
        )
        val stableIndex = LinkedHashMap<String, NotificationQueueItem>()
        ordered.forEach { item ->
            val key = item.stableDeduplicationKey
            if (key != null && !stableIndex.containsKey(key)) stableIndex[key] = item
        }
        cachedItems = ordered
        cachedByStableKey = stableIndex
        return ordered
    }

    private fun encode(items: List<NotificationQueueItem>): String = buildString {
        append(HEADER).append('\n')
        items.forEach { item ->
            val fields = listOf(
                item.id, item.sourcePackage, item.notificationKey, item.bankReferenceId,
                item.operationType, item.flow, item.amountKopecks?.toString(), item.currency,
                item.merchant, item.category, item.observedAtMillis.toString(),
                item.confidence.toString(), item.reviewReasons.joinToString(","), item.sourcePayload,
                item.status.name, item.editedAmountKopecks?.toString(), item.editedFlow,
                item.editedMerchant, item.editedCategory, item.decisionAtMillis?.toString(),
                item.stableDeduplicationKey, item.amountWasCleared.toString(),
                item.editedDateIso, item.importedLedgerId
            )
            append(fields.joinToString("\t") { encodeField(it) }).append('\n')
        }
    }

    private fun decode(raw: String): List<NotificationQueueItem> {
        if (raw.isBlank()) return emptyList()
        val lines = raw.lineSequence().toList()
        val header = lines.firstOrNull()
        val expectedFields = when (header) {
            HEADER -> FIELD_COUNT
            HEADER_V2 -> FIELD_COUNT_V2
            HEADER_V1 -> FIELD_COUNT_V1
            else -> return emptyList()
        }
        return lines.drop(1).mapNotNull { line ->
            runCatching {
                val parts = line.split('\t')
                require(parts.size == expectedFields)
                val values = parts.map(::decodeField)
                val operationType = values[4] ?: error("missing operation")
                val editedMerchant = values[17]
                val storedMerchant = values[8]
                val isTransfer = operationType in setOf(
                    TBankNotificationParser.OperationType.TRANSFER_IN.name,
                    TBankNotificationParser.OperationType.TRANSFER_OUT.name,
                    TBankNotificationParser.OperationType.OWN_ACCOUNT_TRANSFER.name
                )
                val isMisparsedTransferMerchant = storedMerchant?.let {
                    it.contains("₽") ||
                        it.contains("счет", ignoreCase = true) ||
                        it.contains("счёт", ignoreCase = true) ||
                        it.contains("RUB", ignoreCase = true)
                } == true
                val merchant = if (isTransfer && editedMerchant == null && isMisparsedTransferMerchant) {
                    null
                } else {
                    storedMerchant
                }
                val item = NotificationQueueItem(
                    id = values[0] ?: error("missing id"),
                    sourcePackage = values[1] ?: error("missing source"),
                    notificationKey = values[2],
                    bankReferenceId = values[3],
                    operationType = operationType,
                    flow = values[5] ?: error("missing flow"),
                    amountKopecks = values[6]?.toLong(),
                    currency = values[7],
                    merchant = merchant,
                    category = values[9],
                    observedAtMillis = values[10]?.toLong() ?: error("missing timestamp"),
                    confidence = values[11]?.toDouble() ?: error("missing confidence"),
                    reviewReasons = values[12]?.takeIf(String::isNotEmpty)?.split(',') ?: emptyList(),
                    sourcePayload = values[13] ?: "",
                    status = NotificationQueueStatus.valueOf(values[14] ?: error("missing status")),
                    editedAmountKopecks = values[15]?.toLong(),
                    editedFlow = values[16],
                    editedMerchant = editedMerchant,
                    editedCategory = values[18],
                    decisionAtMillis = values[19]?.toLong(),
                    amountWasCleared = values.getOrNull(21)?.toBooleanStrictOrNull() ?: false,
                    editedDateIso = if (expectedFields >= 23) values[22] else null,
                    importedLedgerId = if (expectedFields >= 24) values[23] else null
                )
                require(item.id.isNotBlank() && item.sourcePackage.isNotBlank())
                require(item.confidence in 0.0..1.0)
                item.editedDateIso?.let { LocalDate.parse(it) }
                item
            }.getOrNull()
        }.distinctBy { it.id }
    }

    private fun encodeField(value: String?): String =
        value?.let { Base64.getUrlEncoder().withoutPadding().encodeToString(it.toByteArray(Charsets.UTF_8)) } ?: "~"

    private fun decodeField(value: String): String? =
        if (value == "~") null else String(Base64.getUrlDecoder().decode(value), Charsets.UTF_8)
}
