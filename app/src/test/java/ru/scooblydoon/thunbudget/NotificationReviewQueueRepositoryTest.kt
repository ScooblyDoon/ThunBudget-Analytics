package ru.scooblydoon.thunbudget

import org.junit.Assert.*
import org.junit.Test

class NotificationReviewQueueRepositoryTest {
    private class MemoryStore : NotificationQueueStore {
        var value: String? = null
        var failWrites = false
        var readCount = 0
        var writeCount = 0
        override fun read(): String? {
            readCount++
            return value
        }
        override fun write(value: String): Boolean {
            if (failWrites) return false
            writeCount++
            this.value = value
            return true
        }
    }

    private val packageName = TBankNotificationParser.T_BANK_PACKAGE
    private fun event(text: String, key: String? = null, ref: String? = null): TBankNotificationParser.ParsedEvent =
        TBankNotificationParser.parse(
            TBankNotificationParser.Input(
                packageName = packageName, title = "Т-Банк", text = text,
                postTimeMillis = 1_795_000_000_000L, notificationKey = key, bankReferenceId = ref
            )
        )!!

    @Test
    fun unclassifiedFinancialNotificationIsQueuedForManualCorrectionWithoutGuessing() {
        val packageName = "ru.sberbankmobile"
        val input = TBankNotificationParser.Input(
            packageName = packageName,
            title = "− 94,99 ₽ Иван Петров",
            text = "5,82 ₽ ••8551",
            postTimeMillis = 1_795_200_000_000L,
            notificationKey = "sber-unclassified-delivery"
        )

        val candidate = TBankNotificationParser.createManualReviewCandidate(input)
        assertNotNull(candidate)
        candidate!!

        assertEquals(TBankNotificationParser.OperationType.UNKNOWN, candidate.operationType)
        assertEquals(TBankNotificationParser.Flow.REVIEW, candidate.flow)
        assertNull(candidate.amountKopecks)
        assertNull(candidate.currency)
        assertNull(candidate.merchant)
        assertNull(candidate.category)
        assertTrue(candidate.reviewReasons.contains(TBankNotificationParser.ReviewReason.AMBIGUOUS_OPERATION))
        assertTrue(candidate.reviewReasons.contains(TBankNotificationParser.ReviewReason.AMBIGUOUS_DIRECTION))
        assertTrue(candidate.reviewReasons.contains(TBankNotificationParser.ReviewReason.AMBIGUOUS_AMOUNT))

        val store = MemoryStore()
        val queue = NotificationReviewQueueRepository(store) { "unclassified-review" }
        assertEquals(
            NotificationQueueEnqueueResult.INSERTED,
            queue.enqueue(candidate, packageName, input.text.orEmpty())
        )
        val pending = queue.loadPending().single()
        assertEquals(TBankNotificationParser.Flow.REVIEW.name, pending.effectiveFlow)
        assertNull(pending.effectiveAmountKopecks)

        val reopened = NotificationReviewQueueRepository(store)
        assertEquals(
            NotificationQueueEnqueueResult.ALREADY_QUEUED,
            reopened.enqueue(candidate, packageName, "redelivered notification")
        )
        assertEquals(1, reopened.loadPending().size)

        assertTrue(
            reopened.editPending(
                id = pending.id,
                amountKopecks = 9_499L,
                flow = TBankNotificationParser.Flow.EXPENSE.name,
                merchant = "Иван Петров",
                category = "Личные расходы",
                dateIso = "2026-12-10"
            )
        )
        val corrected = NotificationReviewQueueRepository(store).loadPending().single()
        assertEquals(9_499L, corrected.effectiveAmountKopecks)
        assertEquals(TBankNotificationParser.Flow.EXPENSE, BankNotificationFlowResolver.resolve(corrected))
        assertEquals("Иван Петров", corrected.effectiveMerchant)
        assertEquals("Личные расходы", corrected.effectiveCategory)
        assertEquals("2026-12-10", corrected.effectiveDateIso)
        assertEquals(NotificationQueueStatus.PENDING, corrected.status)
    }

    @Test
    fun unclassifiedCandidateRejectsBalanceOnlyAndNonFinalNotifications() {
        val packageName = "ru.example.unknownbank"
        val base = TBankNotificationParser.Input(
            packageName = packageName,
            title = "Банк",
            postTimeMillis = 1_795_200_000_000L
        )

        assertNull(
            TBankNotificationParser.createManualReviewCandidate(
                base.copy(text = "Остаток на карте 5,82 ₽")
            )
        )
        assertNull(
            TBankNotificationParser.createManualReviewCandidate(
                base.copy(text = "Перевод 1 000 ₽ отклонён")
            )
        )
        assertNull(
            TBankNotificationParser.createManualReviewCandidate(
                base.copy(text = "Покупка 250 ₽ отклонена")
            )
        )
        assertNotNull(
            TBankNotificationParser.createManualReviewCandidate(
                base.copy(text = "Перевод 1 000 ₽ Иван Петров")
            )
        )
        assertNull(
            TBankNotificationParser.createManualReviewCandidate(
                base.copy(text = "Код подтверждения 123456")
            )
        )
    }

    @Test fun genericOperationWithoutAmountRemainsActionableInTheReviewQueue() {
        val store = MemoryStore()
        val queue = NotificationReviewQueueRepository(store) { "amount-review-item" }
        val parsed = TBankNotificationParser.parse(
            TBankNotificationParser.Input(
                packageName = "ru.vtb.android",
                title = "ВТБ",
                text = "Покупка Магнит",
                postTimeMillis = 1_795_200_000_000L,
                notificationKey = "vtb-amount-review"
            )
        )!!

        assertEquals(
            NotificationQueueEnqueueResult.INSERTED,
            queue.enqueue(parsed, "ru.vtb.android", "Покупка Магнит")
        )
        val item = queue.loadActionable().single()
        assertEquals("PURCHASE", item.operationType)
        assertEquals("REVIEW", item.flow)
        assertNull(item.effectiveAmountKopecks)
        assertTrue(item.isActionable)
    }

    @Test fun foreignCurrencyPurchaseKeepsCurrencyAndManualCorrectionsAcrossRestart() {
        val raw = "Оплата FEEDBIN.ME; 3,00 USD; Курс:34.0500, 102,15 RUB; Остаток: 2 489,00 RUB"
        val parsed = TBankNotificationParser.parse(
            TBankNotificationParser.Input(
                packageName = "ru.mtsbank",
                title = "МТС Банк",
                text = raw,
                postTimeMillis = 1_795_200_000_000L,
                notificationKey = "mts-foreign-currency-purchase-review"
            )
        )!!

        assertEquals(TBankNotificationParser.OperationType.PURCHASE, parsed.operationType)
        assertEquals(TBankNotificationParser.Flow.REVIEW, parsed.flow)
        assertNull(parsed.amountKopecks)
        assertEquals("USD", parsed.currency)

        val store = MemoryStore()
        val queue = NotificationReviewQueueRepository(store) { "foreign-currency-review-item" }
        assertEquals(
            NotificationQueueEnqueueResult.INSERTED,
            queue.enqueue(parsed, "ru.mtsbank", raw)
        )

        val reopened = NotificationReviewQueueRepository(store)
        val pending = reopened.loadActionable().single()
        assertEquals("USD", pending.currency)
        assertNull(pending.effectiveAmountKopecks)
        assertEquals(TBankNotificationParser.Flow.REVIEW.name, pending.effectiveFlow)
        assertEquals(NotificationQueueStatus.PENDING, pending.status)

        assertTrue(
            reopened.editPending(
                id = pending.id,
                amountKopecks = 30_000L,
                flow = TBankNotificationParser.Flow.EXPENSE.name,
                category = "Покупки"
            )
        )

        val reopenedAfterCorrection = NotificationReviewQueueRepository(store)
        val corrected = reopenedAfterCorrection.loadActionable().single()
        assertEquals("USD", corrected.currency)
        assertEquals(30_000L, corrected.effectiveAmountKopecks)
        assertEquals(TBankNotificationParser.Flow.EXPENSE.name, corrected.effectiveFlow)
        assertEquals("Покупки", corrected.effectiveCategory)
        assertEquals(NotificationQueueStatus.PENDING, corrected.status)
    }

    @Test fun repeatedLoadsReuseTheDecodedSnapshotUntilTheRepositoryChanges() {
        val store = MemoryStore()
        val queue = NotificationReviewQueueRepository(store) { "cached-item" }

        assertTrue(queue.loadAll().isEmpty())
        assertEquals(1, store.readCount)
        repeat(10) { assertTrue(queue.loadAll().isEmpty()) }
        assertEquals("Repeated reads must not re-decode SharedPreferences", 1, store.readCount)

        assertEquals(
            NotificationQueueEnqueueResult.INSERTED,
            queue.enqueue(event("Покупка Магнит 100 ₽", key = "cached-key"), packageName, "payload")
        )
        assertEquals(1, store.readCount)
        assertEquals("cached-item", queue.loadAll().single().id)
        assertEquals(1, store.readCount)
    }

    @Test fun failedQueueWriteDoesNotPublishAnUnpersistedCachedStatus() {
        val store = MemoryStore()
        val queue = NotificationReviewQueueRepository(store) { "pending-item" }
        queue.enqueue(event("Покупка Магнит 100 ₽", key = "stable-item"), packageName, "payload")
        val item = queue.loadAll().single()
        assertEquals(NotificationQueueStatus.PENDING, item.status)

        store.failWrites = true
        assertFalse(queue.reject(item.id, 500L))

        assertEquals(NotificationQueueStatus.PENDING, queue.loadAll().single().status)
        val reopened = NotificationReviewQueueRepository(store)
        assertEquals(NotificationQueueStatus.PENDING, reopened.loadAll().single().status)
    }

    @Test fun stableDuplicateIndexPreservesReviewedIdentityAfterCacheUpdate() {
        val store = MemoryStore()
        val queue = NotificationReviewQueueRepository(store) { "indexed-item" }
        val candidate = event("Покупка Магнит 100 ₽", key = "indexed-key")

        assertEquals(NotificationQueueEnqueueResult.INSERTED, queue.enqueue(candidate, packageName, "first"))
        val id = queue.loadAll().single().id
        assertTrue(queue.reject(id, 700L))
        val writesBeforeReplay = store.writeCount

        assertEquals(NotificationQueueEnqueueResult.ALREADY_REVIEWED, queue.enqueue(candidate, packageName, "replay"))
        assertEquals(writesBeforeReplay, store.writeCount)
        assertEquals(NotificationQueueStatus.REJECTED, queue.loadAll().single().status)
    }

    @Test fun accumulatesSeveralNotificationsWithoutOverwriting() {
        val store = MemoryStore()
        val queue = NotificationReviewQueueRepository(store) { "id-${store.value?.length ?: 0}-${store.value.hashCode()}" }
        assertEquals(NotificationQueueEnqueueResult.INSERTED, queue.enqueue(event("Покупка Магнит 100 ₽"), packageName, "one"))
        assertEquals(NotificationQueueEnqueueResult.INSERTED, queue.enqueue(event("Покупка Аптека 200 ₽"), packageName, "two"))
        assertEquals(2, queue.loadPending().size)
        assertEquals(listOf("one", "two"), queue.loadPending().map { it.sourcePayload })
    }

    @Test fun acceptsMultipleBankSourcesAndScopesDuplicateIdentityByPackage() {
        val queue = NotificationReviewQueueRepository(MemoryStore())
        val tBankEvent = event("Покупка Магнит 100 ₽", key = "same-bank-reference")
        val otherPackage = "ru.vtb.android"
        val otherBankEvent = TBankNotificationParser.parse(
            TBankNotificationParser.Input(
                packageName = otherPackage,
                title = "ВТБ",
                text = "Покупка Магнит 100 ₽",
                postTimeMillis = 1_795_000_000_000L,
                notificationKey = "same-bank-reference"
            )
        )!!

        assertEquals(NotificationQueueEnqueueResult.INSERTED, queue.enqueue(tBankEvent, packageName, "tbank"))
        assertEquals(NotificationQueueEnqueueResult.INSERTED, queue.enqueue(otherBankEvent, otherPackage, "vtb"))
        assertEquals(2, queue.loadPending().size)
        assertEquals(setOf(packageName, otherPackage), queue.loadPending().map { it.sourcePackage }.toSet())
    }

    @Test fun oversizedSourcePayloadIsCappedWithoutChangingParsedOperation() {
        val queue = NotificationReviewQueueRepository(MemoryStore())
        val longPayload = "Покупка Магнит 100 ₽ " + "x".repeat(5_000)
        queue.enqueue(event("Покупка Магнит 100 ₽"), packageName, longPayload)
        val saved = queue.loadPending().single()
        assertEquals(2_000, saved.sourcePayload.length)
        assertTrue(saved.sourcePayload.startsWith("Покупка Магнит 100 ₽"))
        assertEquals(10_000L, saved.amountKopecks)
    }

    @Test fun genericBankReferenceDeduplicatesAcrossDifferentAndroidDeliveryKeys() {
        val queue = NotificationReviewQueueRepository(MemoryStore())
        fun vtbEvent(deliveryKey: String) = TBankNotificationParser.parse(
            TBankNotificationParser.Input(
                packageName = "ru.vtb.android",
                title = "ВТБ",
                text = "Покупка Магнит 100 ₽; ID операции: VTB-20261211012345",
                postTimeMillis = 1_795_000_000_000L,
                notificationKey = deliveryKey
            )
        )!!

        val first = vtbEvent("notification-slot@1000")
        val replay = vtbEvent("notification-slot@2000")
        assertNotEquals(first.notificationKey, replay.notificationKey)
        assertEquals(first.safeDeduplicationKey, replay.safeDeduplicationKey)

        assertEquals(
            NotificationQueueEnqueueResult.INSERTED,
            queue.enqueue(first, "ru.vtb.android", "first delivery")
        )
        assertEquals(
            NotificationQueueEnqueueResult.ALREADY_QUEUED,
            queue.enqueue(replay, "ru.vtb.android", "redelivery with a new Android key")
        )
        assertEquals(1, queue.loadPending().size)
    }

    @Test
    fun extractedBankReferenceSurvivesRepositoryRestartAndPreventsReimportAfterLedgerCommit() {
        val store = MemoryStore()

        fun vtbEvent(deliveryKey: String) = TBankNotificationParser.parse(
            TBankNotificationParser.Input(
                packageName = "ru.vtb.android",
                title = "ВТБ",
                text = "Покупка Магнит 100 ₽; ID операции: VTB-20261211012345",
                postTimeMillis = 1_795_000_000_000L,
                notificationKey = deliveryKey
            )
        )!!

        val firstQueue = NotificationReviewQueueRepository(store) { "vtb-row" }
        val firstEvent = vtbEvent("notification-slot@1000")
        assertEquals(
            NotificationQueueEnqueueResult.INSERTED,
            firstQueue.enqueue(firstEvent, "ru.vtb.android", "first delivery")
        )
        val savedBeforeRestart = firstQueue.loadAll().single()
        assertEquals("VTB-20261211012345", savedBeforeRestart.bankReferenceId)
        assertEquals(
            "bank:ru.vtb.android:VTB-20261211012345",
            savedBeforeRestart.stableDeduplicationKey
        )

        // Simulate process death: a new repository must rebuild its cache and
        // stable-identity index from the persisted queue string.
        val afterRestart = NotificationReviewQueueRepository(store)
        val replayWithNewAndroidKey = vtbEvent("notification-slot@2000")
        assertNotEquals(firstEvent.notificationKey, replayWithNewAndroidKey.notificationKey)
        assertEquals(
            NotificationQueueEnqueueResult.ALREADY_QUEUED,
            afterRestart.enqueue(replayWithNewAndroidKey, "ru.vtb.android", "redelivery")
        )
        assertEquals(1, afterRestart.loadAll().size)

        // After the finance ledger commit is recorded, a further process restart
        // must keep the stable identity as a tombstone against a repeated push.
        assertTrue(afterRestart.markImported(savedBeforeRestart.id, "expense-765", 1_795_000_100_000L))
        val afterImportRestart = NotificationReviewQueueRepository(store)
        val replayAfterImport = vtbEvent("notification-slot@3000")
        assertEquals(
            NotificationQueueEnqueueResult.ALREADY_REVIEWED,
            afterImportRestart.enqueue(replayAfterImport, "ru.vtb.android", "replay after import")
        )
        val imported = afterImportRestart.loadAll().single()
        assertEquals(NotificationQueueStatus.IMPORTED, imported.status)
        assertEquals("expense-765", imported.importedLedgerId)
        assertEquals("VTB-20261211012345", imported.bankReferenceId)
        assertTrue(afterImportRestart.loadActionable().isEmpty())
    }

    @Test
    fun identicalBankReferenceFromDifferentPackagesRemainsSeparate() {
        val queue = NotificationReviewQueueRepository(MemoryStore())

        fun eventFrom(packageName: String, key: String) = TBankNotificationParser.parse(
            TBankNotificationParser.Input(
                packageName = packageName,
                title = "Банк",
                text = "Покупка Магнит 100 ₽; ID операции: 123456789012",
                postTimeMillis = 1_795_000_000_000L,
                notificationKey = key
            )
        )!!

        val vtb = eventFrom("ru.vtb.android", "vtb-key")
        val alfa = eventFrom("ru.alfa.android", "alfa-key")

        assertEquals(vtb.bankReferenceId, alfa.bankReferenceId)
        assertNotEquals(vtb.safeDeduplicationKey, alfa.safeDeduplicationKey)
        assertEquals(
            NotificationQueueEnqueueResult.INSERTED,
            queue.enqueue(vtb, "ru.vtb.android", "VTB transaction")
        )
        assertEquals(
            NotificationQueueEnqueueResult.INSERTED,
            queue.enqueue(alfa, "ru.alfa.android", "Alpha transaction")
        )
        assertEquals(2, queue.loadPending().size)
    }

    @Test fun sameMerchantAndAmountWithoutStableIdentityRemainSeparate() {
        val queue = NotificationReviewQueueRepository(MemoryStore())
        queue.enqueue(event("Покупка КрасАвтоТранс 48 ₽"), packageName, "first")
        queue.enqueue(event("Покупка КрасАвтоТранс 48 ₽"), packageName, "second")
        assertEquals(2, queue.loadPending().size)
    }

    @Test fun sameMerchantAndAmountWithDifferentNotificationKeysRemainSeparate() {
        val queue = NotificationReviewQueueRepository(MemoryStore())
        queue.enqueue(event("Покупка КрасАвтоТранс 48 ₽", key = "notification-1"), packageName, "first")
        queue.enqueue(event("Покупка КрасАвтоТранс 48 ₽", key = "notification-2"), packageName, "second")
        assertEquals(2, queue.loadPending().size)
    }

    @Test fun parallelNotificationEnqueuesDoNotOverwriteEachOther() {
        val store = MemoryStore()
        val nextId = java.util.concurrent.atomic.AtomicInteger()
        val queue = NotificationReviewQueueRepository(store) { "parallel-${nextId.getAndIncrement()}" }
        val executor = java.util.concurrent.Executors.newFixedThreadPool(8)
        try {
            val tasks = (0 until 48).map { index ->
                executor.submit {
                    queue.enqueue(
                        event("Покупка Магнит ${index + 1} ₽", key = "notification-$index"),
                        packageName,
                        "payload-$index"
                    )
                }
            }
            tasks.forEach { it.get(10, java.util.concurrent.TimeUnit.SECONDS) }
        } finally {
            executor.shutdownNow()
        }
        assertEquals(48, queue.loadPending().size)
    }

    private fun sberTransfer(
        observedAtMillis: Long,
        notificationKey: String
    ): TBankNotificationParser.ParsedEvent =
        TBankNotificationParser.parse(
            TBankNotificationParser.Input(
                packageName = "ru.sberbankmobile",
                title = "Исходящий перевод\n\u2796 2 ₽ Альфа-Банк",
                text = "📉 30,81 ₽ ••8551",
                bigText = "📉 30,81 ₽ ••8551",
                postTimeMillis = observedAtMillis,
                notificationKey = notificationKey,
                sourceApplicationLabel = "СберБанк"
            )
        )!!

    @Test fun sberSameTransferWithChangedAndroidDeliveryKeyIsDeduplicated() {
        val queue = NotificationReviewQueueRepository(MemoryStore())
        val firstPayload = "➖ 2 ₽ Альфа-Банк\n📉 30,81 ₽ ••8551"
        val repeatedPayload = "➖ 2 ₽ Альфа-Банк\n📉 30,81 ₽ ••8551"

        assertEquals(
            NotificationQueueEnqueueResult.INSERTED,
            queue.enqueue(sberTransfer(1_795_000_000_000L, "sber-key@first"), "ru.sberbankmobile", firstPayload)
        )
        assertEquals(
            NotificationQueueEnqueueResult.ALREADY_QUEUED,
            queue.enqueue(sberTransfer(1_795_000_002_000L, "sber-key@updated"), "ru.sberbankmobile", repeatedPayload)
        )
        assertEquals(1, queue.loadPending().size)
    }

    @Test fun sberTransferWithChangedBalanceIsNotCollapsedAsDuplicate() {
        val queue = NotificationReviewQueueRepository(MemoryStore())
        assertEquals(
            NotificationQueueEnqueueResult.INSERTED,
            queue.enqueue(
                sberTransfer(1_795_000_000_000L, "sber-key@first"),
                "ru.sberbankmobile",
                "➖ 2 ₽ Альфа-Банк\n📉 30,81 ₽ ••8551"
            )
        )
        assertEquals(
            NotificationQueueEnqueueResult.INSERTED,
            queue.enqueue(
                sberTransfer(1_795_000_002_000L, "sber-key@second"),
                "ru.sberbankmobile",
                "➖ 2 ₽ Альфа-Банк\n📉 28,81 ₽ ••8551"
            )
        )
        assertEquals(2, queue.loadPending().size)
    }

    @Test fun sberTransferOutsideShortRedeliveryWindowRemainsSeparate() {
        val queue = NotificationReviewQueueRepository(MemoryStore())
        val payload = "➖ 2 ₽ Альфа-Банк\n📉 30,81 ₽ ••8551"
        assertEquals(
            NotificationQueueEnqueueResult.INSERTED,
            queue.enqueue(sberTransfer(1_795_000_000_000L, "sber-key@first"), "ru.sberbankmobile", payload)
        )
        assertEquals(
            NotificationQueueEnqueueResult.INSERTED,
            queue.enqueue(sberTransfer(1_795_000_006_000L, "sber-key@second"), "ru.sberbankmobile", payload)
        )
        assertEquals(2, queue.loadPending().size)
    }

    @Test fun loadAllCoalescesHistoricalSberDuplicatesAndKeepsReviewedState() {
        val payload = "➖ 2 ₽ Альфа-Банк\n📉 30,81 ₽ ••8551"

        // Seed an already-confirmed copy and a pending duplicate as if both
        // had been persisted by an older release.
        val firstStore = MemoryStore()
        val firstQueue = NotificationReviewQueueRepository(firstStore) { "legacy-sber-one" }
        firstQueue.enqueue(
            sberTransfer(1_795_000_000_000L, "sber-key@first"),
            "ru.sberbankmobile",
            payload
        )
        val confirmedId = firstQueue.loadPending().single().id
        assertTrue(firstQueue.confirm(confirmedId, 1_795_000_003_000L))
        val firstRow = firstStore.value!!.lineSequence().filter(String::isNotBlank).drop(1).single()

        val secondStore = MemoryStore()
        NotificationReviewQueueRepository(secondStore) { "legacy-sber-two" }
            .enqueue(
                sberTransfer(1_795_000_001_000L, "sber-key@second"),
                "ru.sberbankmobile",
                payload
            )
        val secondRow = secondStore.value!!.lineSequence().filter(String::isNotBlank).drop(1).single()

        val legacyStore = MemoryStore().apply {
            value = "THUNBUDGET_NOTIFICATION_QUEUE_V3\n$firstRow\n$secondRow\n"
        }
        val reopenedQueue = NotificationReviewQueueRepository(legacyStore)

        val items = reopenedQueue.loadAll()
        assertEquals(1, items.size)
        assertEquals(confirmedId, items.single().id)
        assertEquals(NotificationQueueStatus.CONFIRMED, items.single().status)
        assertTrue(reopenedQueue.loadActionable().single().id == confirmedId)
    }

    @Test fun loadAllKeepsSberDuplicatesWhenUserEditsDiffer() {
        val payload = "➖ 2 ₽ Альфа-Банк\\n📉 30,81 ₽ ••8551"

        val editedStore = MemoryStore()
        val editedQueue = NotificationReviewQueueRepository(editedStore) { "edited-sber" }
        editedQueue.enqueue(
            sberTransfer(1_795_000_000_000L, "sber-key@edited"),
            "ru.sberbankmobile",
            payload
        )
        val editedItem = editedQueue.loadPending().single()
        assertTrue(editedQueue.editPending(editedItem.id, amountKopecks = 300L))
        val editedRow = editedStore.value!!.lineSequence()
            .filter(String::isNotBlank).drop(1).single()

        val plainStore = MemoryStore()
        NotificationReviewQueueRepository(plainStore) { "plain-sber" }
            .enqueue(
                sberTransfer(1_795_000_001_000L, "sber-key@plain"),
                "ru.sberbankmobile",
                payload
            )
        val plainRow = plainStore.value!!.lineSequence()
            .filter(String::isNotBlank).drop(1).single()

        val legacyStore = MemoryStore().apply {
            value = "THUNBUDGET_NOTIFICATION_QUEUE_V3\n$editedRow\n$plainRow\n"
        }
        val items = NotificationReviewQueueRepository(legacyStore).loadAll()
        assertEquals(2, items.size)
        assertEquals(300L, items.first { it.id == editedItem.id }.effectiveAmountKopecks)
    }

    @Test fun loadAllKeepsSeparateWindowsForRepeatedIdenticalSberTransfers() {
        val payload = "➖ 2 ₽ Альфа-Банк\\n📉 30,81 ₽ ••8551"
        val timestamps = listOf(1_795_000_000_000L, 1_795_000_006_000L, 1_795_000_007_000L)
        val rows = timestamps.mapIndexed { index, timestamp ->
            val store = MemoryStore()
            NotificationReviewQueueRepository(store) { "sber-window-$index" }.enqueue(
                sberTransfer(timestamp, "sber-window-key-$index"),
                "ru.sberbankmobile",
                payload
            )
            store.value!!.lineSequence().filter(String::isNotBlank).drop(1).single()
        }
        val legacyStore = MemoryStore().apply {
            value = "THUNBUDGET_NOTIFICATION_QUEUE_V3\n" + rows.joinToString("\n") + "\n"
        }

        val items = NotificationReviewQueueRepository(legacyStore).loadAll()

        assertEquals(2, items.size)
        assertEquals(setOf("sber-window-0", "sber-window-1"), items.map { it.id }.toSet())
    }

    @Test fun stableIdentityPreventsDuplicateDelivery() {
        val queue = NotificationReviewQueueRepository(MemoryStore())
        val candidate = event("Покупка Магнит 100 ₽", key = "same-key")
        assertEquals(NotificationQueueEnqueueResult.INSERTED, queue.enqueue(candidate, packageName, "first"))
        assertEquals(NotificationQueueEnqueueResult.ALREADY_QUEUED, queue.enqueue(candidate, packageName, "replay"))
        assertEquals(1, queue.loadAll().size)
    }

    @Test fun reviewedStableIdentityIsNotReintroduced() {
        val queue = NotificationReviewQueueRepository(MemoryStore())
        val candidate = event("Покупка Магнит 100 ₽", key = "same-key")
        queue.enqueue(candidate, packageName, "first")
        val id = queue.loadPending().single().id
        assertTrue(queue.confirm(id, 123L))
        assertEquals(NotificationQueueEnqueueResult.ALREADY_REVIEWED, queue.enqueue(candidate, packageName, "replay"))
        assertEquals(1, queue.loadAll().size)
    }

    @Test fun pendingItemsSurviveRepositoryRecreation() {
        val store = MemoryStore()
        val first = NotificationReviewQueueRepository(store) { "fixed-id" }
        first.enqueue(event("Покупка Магнит 1 250,50 ₽"), packageName, "payload")
        val reopened = NotificationReviewQueueRepository(store)
        val item = reopened.loadPending().single()
        assertEquals("fixed-id", item.id)
        assertEquals(125050L, item.amountKopecks)
        assertEquals("payload", item.sourcePayload)
    }

    @Test fun editsAndDecisionsAffectOnlySelectedItem() {
        val queue = NotificationReviewQueueRepository(MemoryStore()) { java.util.UUID.randomUUID().toString() }
        queue.enqueue(event("Покупка Магнит 100 ₽"), packageName, "one")
        queue.enqueue(event("Покупка Аптека 200 ₽"), packageName, "two")
        val (first, second) = queue.loadPending()
        assertTrue(queue.editPending(first.id, amountKopecks = 15000L, category = "Продукты", dateIso = "2026-12-01"))
        assertTrue(queue.confirm(first.id, 500L))
        assertTrue(queue.reject(second.id, 600L))
        val all = queue.loadAll().associateBy { it.id }
        assertEquals(NotificationQueueStatus.CONFIRMED, all[first.id]!!.status)
        assertEquals(15000L, all[first.id]!!.effectiveAmountKopecks)
        assertEquals("2026-12-01", all[first.id]!!.effectiveDateIso)
        assertEquals("Продукты", all[first.id]!!.effectiveCategory)
        assertEquals(NotificationQueueStatus.REJECTED, all[second.id]!!.status)
        assertTrue(queue.loadPending().isEmpty())
    }

    @Test fun internalTransferAcknowledgementRemovesItFromActionableQueueWithoutLedgerImport() {
        val queue = NotificationReviewQueueRepository(MemoryStore())
        queue.enqueue(event("Перевод между своими счетами 1 500 ₽"), packageName, "internal")
        val item = queue.loadPending().single()
        assertEquals(TBankNotificationParser.Flow.INTERNAL.name, item.effectiveFlow)

        assertTrue(queue.acknowledgeInternalTransfer(item.id, 2_000L))
        val saved = queue.loadAll().single()
        assertEquals(NotificationQueueStatus.ACKNOWLEDGED, saved.status)
        assertTrue(queue.loadActionable().isEmpty())
        assertNull(saved.importedLedgerId)
        assertFalse(queue.markImported(item.id, "expense-1", 3_000L))
    }

    @Test fun cannotAcknowledgeARegularExpenseAsInternalTransfer() {
        val queue = NotificationReviewQueueRepository(MemoryStore())
        queue.enqueue(event("Покупка Магнит 100 ₽"), packageName, "purchase")
        val item = queue.loadPending().single()
        assertFalse(queue.acknowledgeInternalTransfer(item.id, 2_000L))
        assertEquals(NotificationQueueStatus.PENDING, queue.loadAll().single().status)
    }

    @Test fun dismissRemovesOnlySelectedNotificationAndScrubsItsPayload() {
        val queue = NotificationReviewQueueRepository(MemoryStore()) { java.util.UUID.randomUUID().toString() }
        val unwanted = event("Покупка Магнит 100 ₽", key = "unwanted-key")
        val keep = event("Покупка Аптека 200 ₽", key = "keep-key")
        assertEquals(NotificationQueueEnqueueResult.INSERTED, queue.enqueue(unwanted, packageName, "Покупка Магнит 100 ₽"))
        assertEquals(NotificationQueueEnqueueResult.INSERTED, queue.enqueue(keep, packageName, "Покупка Аптека 200 ₽"))
        val unwantedId = queue.loadPending().first { it.notificationKey == "unwanted-key" }.id

        assertTrue(queue.dismiss(unwantedId, 500L))

        val all = queue.loadAll()
        assertEquals(2, all.size)
        val dismissed = all.first { it.id == unwantedId }
        assertEquals(NotificationQueueStatus.DISMISSED, dismissed.status)
        assertEquals("", dismissed.sourcePayload)
        assertNull(dismissed.effectiveAmountKopecks)
        assertNull(dismissed.effectiveMerchant)
        assertNull(dismissed.effectiveCategory)
        assertEquals(listOf("keep-key"), queue.loadActionable().mapNotNull { it.notificationKey })
        assertFalse(queue.dismiss(unwantedId, 600L))
    }

    @Test fun dismissedStableNotificationIsNotReintroducedByRefreshOrDeliveryReplay() {
        val store = MemoryStore()
        val queue = NotificationReviewQueueRepository(store) { "dismissed-id" }
        val candidate = event("Покупка Магнит 100 ₽", key = "same-key")
        assertEquals(NotificationQueueEnqueueResult.INSERTED, queue.enqueue(candidate, packageName, "original payload"))
        val id = queue.loadPending().single().id

        assertTrue(queue.dismiss(id, 700L))
        val reopened = NotificationReviewQueueRepository(store)

        assertEquals(NotificationQueueEnqueueResult.ALREADY_REVIEWED, reopened.enqueue(candidate, packageName, "replayed payload"))
        assertTrue(reopened.loadActionable().isEmpty())
        assertEquals(NotificationQueueStatus.DISMISSED, reopened.loadAll().single().status)
        assertEquals("", reopened.loadAll().single().sourcePayload)
    }

    @Test fun dismissWithoutStableIdentityPhysicallyRemovesOnlyThatPendingRow() {
        val queue = NotificationReviewQueueRepository(MemoryStore())
        queue.enqueue(event("Покупка Магнит 100 ₽"), packageName, "payload")
        val item = queue.loadPending().single()

        assertTrue(queue.dismiss(item.id, 800L))

        assertTrue(queue.loadAll().isEmpty())
    }

    @Test fun oldConfirmedDiagnosticItemsRemainImportable() {
        val queue = NotificationReviewQueueRepository(MemoryStore())
        queue.enqueue(event("Покупка Магнит 100 ₽"), packageName, "payload")
        val id = queue.loadPending().single().id
        assertTrue(queue.confirm(id, 1_000L))

        assertEquals(listOf(NotificationQueueStatus.CONFIRMED), queue.loadActionable().map { it.status })
        assertTrue(queue.markImported(id, "expense-42", 2_000L))
        val imported = queue.loadAll().single()
        assertEquals(NotificationQueueStatus.IMPORTED, imported.status)
        assertEquals("expense-42", imported.importedLedgerId)
        assertTrue(queue.loadActionable().isEmpty())
    }

    @Test fun confirmedOrRejectedItemsCannotBeTransitionedTwiceExceptImportOfLegacyConfirmed() {
        val queue = NotificationReviewQueueRepository(MemoryStore())
        queue.enqueue(event("Покупка Магнит 100 ₽"), packageName, "one")
        val id = queue.loadPending().single().id
        assertTrue(queue.reject(id, 1L))
        assertFalse(queue.confirm(id, 2L))
        assertFalse(queue.editPending(id, merchant = "Изменение"))
        assertFalse(queue.markImported(id, "expense-1", 3L))
    }

    @Test fun invalidTransactionDateIsRejectedOnEdit() {
        val queue = NotificationReviewQueueRepository(MemoryStore())
        queue.enqueue(event("Покупка Магнит 100 ₽"), packageName, "one")
        val id = queue.loadPending().single().id
        try {
            queue.editPending(id, dateIso = "31.99.2026")
            fail("Expected invalid date to be rejected")
        } catch (_: IllegalArgumentException) { }
    }

    @Test fun readsVersionTwoConfirmedDiagnosticRowsAsActionableForLedgerImport() {
        val store = MemoryStore()
        fun encode(value: String?): String =
            value?.let {
                java.util.Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(it.toByteArray(Charsets.UTF_8))
            } ?: "~"

        val legacyFields = listOf(
            "old-confirmed", packageName, "old-notification-key", null,
            "TRANSFER_OUT", "REVIEW", null, "RUB", "10 ₽, счет RUB. Марк П", "Другое",
            "1796200980000", "0.45", "AMBIGUOUS_AMOUNT",
            "Перевод на 10 ₽, счёт RUB. Марк П. Баланс 9 426,47 ₽",
            "CONFIRMED", null, null, null, null, "1796200985000",
            "tbank:$packageName:old-notification-key", "false"
        )
        store.value = "THUNBUDGET_NOTIFICATION_QUEUE_V2\n" +
            legacyFields.joinToString("\t", transform = ::encode) + "\n"

        val queue = NotificationReviewQueueRepository(store)
        val item = queue.loadActionable().single()

        assertEquals("old-confirmed", item.id)
        assertEquals(NotificationQueueStatus.CONFIRMED, item.status)
        assertNull(item.effectiveAmountKopecks)
        assertNull(item.effectiveMerchant)

        val reparsed = TBankNotificationParser.parse(
            TBankNotificationParser.Input(
                packageName = packageName,
                title = "Т-Банк",
                text = item.sourcePayload,
                postTimeMillis = item.observedAtMillis,
                notificationKey = item.notificationKey
            )
        )!!
        assertTrue(queue.reconcileParsedCandidate(item.id, reparsed))
        val enriched = queue.loadActionable().single()
        assertEquals(1_000L, enriched.effectiveAmountKopecks)
        assertEquals("EXPENSE", enriched.effectiveFlow)
        assertNull(enriched.effectiveMerchant)
        assertEquals(NotificationQueueStatus.CONFIRMED, enriched.status)

        assertTrue(queue.markImported(item.id, "expense-legacy-1", 1_796_201_990_000L))
        assertEquals(NotificationQueueStatus.IMPORTED, queue.loadAll().single().status)
        assertTrue(queue.loadActionable().isEmpty())
    }

    @Test fun reparseEnrichesOldConfirmedOutgoingTransferWithoutChangingStatus() {
        val store = MemoryStore()
        val queue = NotificationReviewQueueRepository(store) { "legacy-out" }
        val oldEvent = event("Перевод на 10 ₽, счет RUB. Марк П. Баланс 9 426,47 ₽", key = "old-out")
        queue.enqueue(oldEvent.copy(
            flow = TBankNotificationParser.Flow.REVIEW,
            amountKopecks = null,
            merchant = null,
            category = "Другое",
            reviewReasons = listOf(TBankNotificationParser.ReviewReason.AMBIGUOUS_AMOUNT)
        ), packageName, "Перевод на 10 ₽, счет RUB. Марк П. Баланс 9 426,47 ₽")
        val item = queue.loadPending().single()
        assertTrue(queue.confirm(item.id, 100L))

        val reparsed = event("Перевод на 10 ₽, счет RUB. Марк П. Баланс 9 426,47 ₽", key = "old-out")
        assertTrue(queue.reconcileParsedCandidate(item.id, reparsed))

        val updated = queue.loadAll().single()
        assertEquals(NotificationQueueStatus.CONFIRMED, updated.status)
        assertEquals(1_000L, updated.effectiveAmountKopecks)
        assertEquals("EXPENSE", updated.effectiveFlow)
        assertNull(updated.effectiveMerchant)
        assertFalse(updated.reviewReasons.contains("AMBIGUOUS_AMOUNT"))
    }

    @Test fun reparseEnrichesOldConfirmedIncomingTransferAndPreservesManualEdits() {
        val store = MemoryStore()
        val queue = NotificationReviewQueueRepository(store) { "legacy-in" }
        val oldEvent = event("Пополнение на 10 ₽, счет RUB. Баланс 9 426,47 ₽", key = "old-in")
        queue.enqueue(oldEvent.copy(
            flow = TBankNotificationParser.Flow.REVIEW,
            amountKopecks = null,
            category = null,
            reviewReasons = listOf(TBankNotificationParser.ReviewReason.AMBIGUOUS_AMOUNT)
        ), packageName, "Пополнение на 10 ₽, счет RUB. Баланс 9 426,47 ₽")
        val item = queue.loadPending().single()
        assertTrue(queue.confirm(item.id, 100L))
        assertTrue(queue.editPending(
            id = item.id, amountKopecks = 2_500L, flow = "INCOME",
            merchant = "Мой банк", category = "Прочее", dateIso = "2026-12-02"
        ))

        val reparsed = event("Пополнение на 10 ₽, счет RUB. Баланс 9 426,47 ₽", key = "old-in")
        queue.reconcileParsedCandidate(item.id, reparsed)
        val updated = queue.loadAll().single()

        assertEquals(NotificationQueueStatus.CONFIRMED, updated.status)
        assertEquals(2_500L, updated.effectiveAmountKopecks)
        assertEquals("INCOME", updated.effectiveFlow)
        assertEquals("Мой банк", updated.effectiveMerchant)
        assertEquals("2026-12-02", updated.effectiveDateIso)
        assertEquals("Прочее", updated.effectiveCategory)
    }

    @Test fun reparseFillsMissingAmountAndFlowWithoutOverwritingOnlyManualCategoryEdit() {
        val store = MemoryStore()
        val queue = NotificationReviewQueueRepository(store) { "partially-edited" }
        val original = event("Перевод на 10 ₽, счет RUB. Марк П. Баланс 9 426,47 ₽", key = "partial")
        queue.enqueue(
            original.copy(
                flow = TBankNotificationParser.Flow.REVIEW,
                amountKopecks = null,
                merchant = "10 ₽, счет RUB. Марк П",
                category = "Другое",
                reviewReasons = listOf(TBankNotificationParser.ReviewReason.AMBIGUOUS_AMOUNT)
            ),
            packageName,
            "Перевод на 10 ₽, счет RUB. Марк П. Баланс 9 426,47 ₽"
        )
        val item = queue.loadPending().single()
        assertTrue(queue.editPending(item.id, category = "Личные расходы"))
        assertTrue(queue.confirm(item.id, 100L))

        val reparsed = event("Перевод на 10 ₽, счет RUB. Марк П. Баланс 9 426,47 ₽", key = "partial")
        assertTrue(queue.reconcileParsedCandidate(item.id, reparsed))
        val updated = queue.loadActionable().single()

        assertEquals(1_000L, updated.effectiveAmountKopecks)
        assertEquals("EXPENSE", updated.effectiveFlow)
        assertEquals("Личные расходы", updated.effectiveCategory)
        assertNull(updated.effectiveMerchant)
        assertEquals(NotificationQueueStatus.CONFIRMED, updated.status)
    }

    @Test fun recognizedTransactionFromAnotherPackageCanBeQueued() {
        val queue = NotificationReviewQueueRepository(MemoryStore())
        val packageName = "com.other.bank"
        val otherBankEvent = TBankNotificationParser.parse(
            TBankNotificationParser.Input(
                packageName = packageName,
                title = "Другой банк",
                text = "Покупка Магнит 100 ₽",
                postTimeMillis = 1_795_000_000_000L,
                notificationKey = "notification-123"
            )
        )!!

        assertEquals(
            NotificationQueueEnqueueResult.INSERTED,
            queue.enqueue(otherBankEvent, packageName, "payload")
        )
        assertEquals(packageName, queue.loadAll().single().sourcePackage)
        assertEquals("bank:$packageName:notification-123", queue.loadAll().single().stableDeduplicationKey)
    }

    @Test fun malformedRowDoesNotEraseOtherValidRowsAfterRepositoryRestart() {
        val store = MemoryStore()
        val queue = NotificationReviewQueueRepository(store) { "valid-id" }
        queue.enqueue(event("Покупка Магнит 100 ₽", key = "valid-key"), packageName, "valid")
        val persisted = store.value!!
        val header = persisted.substringBefore('\n')
        val rows = persisted.substringAfter('\n')
        store.value = "$header\nbroken-row\n$rows"

        // Recreate the repository so the test exercises real decode/recovery,
        // not the old instance's process-local snapshot cache.
        val reopened = NotificationReviewQueueRepository(store)
        val recovered = reopened.loadPending()

        assertEquals(1, recovered.size)
        assertEquals("valid-id", recovered.single().id)
        assertEquals("valid", recovered.single().sourcePayload)
        assertEquals("valid-key", recovered.single().notificationKey)
    }

    @Test
    fun failedImportedStatusWriteKeepsStablePendingIdentityAndCanRetryAfterRestart() {
        val store = MemoryStore()
        val queue = NotificationReviewQueueRepository(store) { "bank-operation" }
        val event = TBankNotificationParser.parse(
            TBankNotificationParser.Input(
                packageName = "ru.vtb.android",
                title = "ВТБ",
                text = "Покупка Магнит 100 ₽; ID операции: VTB-20261211012345",
                postTimeMillis = 1_795_000_000_000L,
                notificationKey = "delivery-1"
            )
        )!!

        assertEquals(
            NotificationQueueEnqueueResult.INSERTED,
            queue.enqueue(event, "ru.vtb.android", "original notification")
        )
        val item = queue.loadAll().single()

        // Model the financial ledger write succeeding before the queue's
        // IMPORTED marker can be committed.
        store.failWrites = true
        assertFalse(queue.markImported(item.id, "expense-765", 1_795_000_100_000L))
        assertEquals(NotificationQueueStatus.PENDING, queue.loadAll().single().status)

        val reopenedAfterStorageFailure = NotificationReviewQueueRepository(store)
        assertEquals(NotificationQueueStatus.PENDING, reopenedAfterStorageFailure.loadAll().single().status)
        val redelivery = event.copy(notificationKey = "delivery-2")
        assertEquals(
            NotificationQueueEnqueueResult.ALREADY_QUEUED,
            reopenedAfterStorageFailure.enqueue(redelivery, "ru.vtb.android", "redelivery")
        )
        assertEquals(1, reopenedAfterStorageFailure.loadAll().size)

        store.failWrites = false
        assertTrue(
            reopenedAfterStorageFailure.markImported(
                item.id,
                "expense-765",
                1_795_000_200_000L
            )
        )
        val reopenedAfterRetry = NotificationReviewQueueRepository(store)
        val imported = reopenedAfterRetry.loadAll().single()
        assertEquals(NotificationQueueStatus.IMPORTED, imported.status)
        assertEquals("expense-765", imported.importedLedgerId)
        assertEquals("VTB-20261211012345", imported.bankReferenceId)
        assertEquals(
            NotificationQueueEnqueueResult.ALREADY_REVIEWED,
            reopenedAfterRetry.enqueue(
                redelivery.copy(notificationKey = "delivery-3"),
                "ru.vtb.android",
                "replay after imported status retry"
            )
        )
        assertTrue(reopenedAfterRetry.loadActionable().isEmpty())
    }

    @Test fun failedPersistenceIsReportedAndDoesNotPretendToSucceed() {
        val store = MemoryStore()
        val queue = NotificationReviewQueueRepository(store)
        store.failWrites = true
        try {
            queue.enqueue(event("Покупка Магнит 100 ₽"), packageName, "payload")
            fail("Expected persistence failure")
        } catch (_: IllegalStateException) { }
        assertTrue(queue.loadAll().isEmpty())
    }

    @Test fun explicitlyClearingAmountRemainsClearedAfterReload() {
        val store = MemoryStore()
        val first = NotificationReviewQueueRepository(store) { "clear-amount" }
        first.enqueue(event("Покупка Магнит 100 ₽"), packageName, "payload")
        val id = first.loadPending().single().id
        assertTrue(first.editPending(id, clearAmount = true))
        assertNull(first.loadPending().single().effectiveAmountKopecks)
        val reopened = NotificationReviewQueueRepository(store)
        assertNull(reopened.loadPending().single().effectiveAmountKopecks)
    }

    @Test fun rejectsUnsupportedFlowValues() {
        val queue = NotificationReviewQueueRepository(MemoryStore())
        queue.enqueue(event("Покупка Магнит 100 ₽"), packageName, "payload")
        val id = queue.loadPending().single().id
        try {
            queue.editPending(id, flow = "SIDEWAYS")
            fail("Expected unsupported flow to be rejected")
        } catch (_: IllegalArgumentException) { }
        assertEquals("EXPENSE", queue.loadPending().single().effectiveFlow)
    }

    @Test fun readsLegacyV1QueueRowsWithoutLosingExistingData() {
        val store = MemoryStore()
        fun encode(value: String?): String =
            value?.let {
                java.util.Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(it.toByteArray(Charsets.UTF_8))
            } ?: "~"
        val legacyFields = listOf(
            "legacy-id", packageName, "legacy-notification", null,
            "PURCHASE", "EXPENSE", "12500", "RUB", "Магнит", "Продукты",
            "1795000000000", "0.92", "", "Старая операция",
            "PENDING", null, null, null, null, null,
            "tbank:$packageName:legacy-notification"
        )
        store.value = "THUNBUDGET_NOTIFICATION_QUEUE_V1\n" +
            legacyFields.joinToString("\t", transform = ::encode) + "\n"
        val item = NotificationReviewQueueRepository(store).loadPending().single()
        assertEquals("legacy-id", item.id)
        assertEquals(12500L, item.effectiveAmountKopecks)
        assertEquals("Магнит", item.effectiveMerchant)
        assertFalse(item.amountWasCleared)
        assertNotNull(item.effectiveDateIso)
    }
}
