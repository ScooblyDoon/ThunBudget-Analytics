package ru.scooblydoon.thunbudget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationCaptureAuditRepositoryTest {
    private class MemoryStore : NotificationCaptureAuditStore {
        var journal: String? = null
        var queue: String? = null
        var failWrites: Boolean = false

        override fun readJournal(): String? = journal
        override fun writeJournal(value: String): Boolean {
            if (failWrites) return false
            journal = value
            return true
        }
        override fun readUnrecognizedQueue(): String? = queue
        override fun writeUnrecognizedQueue(value: String): Boolean {
            if (failWrites) return false
            queue = value
            return true
        }
    }

    @Test
    fun journalPersistsOutcomeAndKeepsNewestBoundedWindow() {
        val repository = NotificationCaptureAuditRepository(MemoryStore()) { "id-" + itCounter++ }
        repeat(NotificationCaptureAuditRepository.MAX_JOURNAL_ENTRIES + 5) { index ->
            assertTrue(repository.appendEvent(event(index.toLong(), "notification-" + index)))
        }

        val recent = repository.loadRecent(NotificationCaptureAuditRepository.MAX_JOURNAL_ENTRIES)
        assertEquals(NotificationCaptureAuditRepository.MAX_JOURNAL_ENTRIES, recent.size)
        assertEquals(124L, recent.first().observedAtMillis)
        assertEquals(5L, recent.last().observedAtMillis)
        assertEquals("notification-124", recent.first().notificationKey)
    }

    @Test
    fun journalRedactsSensitiveCardAndAccountIdentifiers() {
        val repository = NotificationCaptureAuditRepository(MemoryStore()) { "redacted" }
        assertTrue(
            repository.appendEvent(
                event(
                    1L,
                    "notification-redacted",
                    message = "Перевод 3 ₽, карта *1234, счёт RUB...5678"
                )
            )
        )

        val preview = repository.loadRecent().single().messagePreview
        assertFalse(preview.contains("*1234"))
        assertFalse(preview.contains("5678"))
        assertTrue(preview.contains("Перевод 3 ₽"))
    }

    @Test
    fun unrecognizedMessagesAreStoredLocallyAndDeduplicatedBySourceAndDeliveryKey() {
        val repository = NotificationCaptureAuditRepository(MemoryStore()) { "unknown-1" }
        val inserted = repository.enqueueUnrecognized(
            sourcePackage = "ru.sberbankmobile",
            sourceLabel = "СберБанк",
            notificationKey = "sbn-key@1000",
            observedAtMillis = 1_000L,
            payload = "− 2 ₽ Ино Банк",
            reason = "Не удалось определить тип операции"
        )
        val duplicate = repository.enqueueUnrecognized(
            sourcePackage = "ru.sberbankmobile",
            sourceLabel = "СберБанк",
            notificationKey = "sbn-key@1000",
            observedAtMillis = 1_000L,
            payload = "повтор",
            reason = "повтор"
        )

        assertEquals(UnrecognizedNotificationEnqueueResult.INSERTED, inserted)
        assertEquals(UnrecognizedNotificationEnqueueResult.ALREADY_PRESENT, duplicate)
        assertEquals(1, repository.loadPendingUnrecognized().size)
        assertEquals("− 2 ₽ Ино Банк", repository.loadPendingUnrecognized().single().payloadPreview)
    }

    @Test
    fun identicalDeliveryKeyFromDifferentSourceApplicationsIsNotCollapsed() {
        val repository = NotificationCaptureAuditRepository(MemoryStore())
        repository.enqueueUnrecognized("ru.sberbankmobile", "СберБанк", "same-key", 1L, "msg 1", "unknown")
        repository.enqueueUnrecognized("ru.vtb.android", "ВТБ", "same-key", 2L, "msg 2", "unknown")

        assertEquals(2, repository.loadPendingUnrecognized().size)
    }

    @Test
    fun dismissingStableUnknownNotificationScrubsPayloadAndPreventsReplay() {
        val repository = NotificationCaptureAuditRepository(MemoryStore()) { "unknown-1" }
        repository.enqueueUnrecognized("ru.sberbankmobile", "СберБанк", "same-key", 1L, "Перевод 2 ₽", "unknown")
        val item = repository.loadPendingUnrecognized().single()

        assertTrue(repository.dismissUnrecognized(item.id))

        assertTrue(repository.loadPendingUnrecognized().isEmpty())
        val tombstone = repository.loadAllUnrecognized().single()
        assertEquals(UnrecognizedNotificationStatus.DISMISSED, tombstone.status)
        assertEquals("", tombstone.payloadPreview)
        assertEquals(
            UnrecognizedNotificationEnqueueResult.ALREADY_PRESENT,
            repository.enqueueUnrecognized("ru.sberbankmobile", "СберБанк", "same-key", 2L, "replay", "unknown")
        )
    }

    @Test
    fun pendingQueueHasExplicitCapacityAndNeverSilentlyEvictsPendingMessages() {
        val repository = NotificationCaptureAuditRepository(MemoryStore()) { "unknown-" + itCounter++ }
        repeat(NotificationCaptureAuditRepository.MAX_PENDING_UNRECOGNIZED) { index ->
            assertEquals(
                UnrecognizedNotificationEnqueueResult.INSERTED,
                repository.enqueueUnrecognized(
                    "ru.bank.app", "Банк", "key-" + index, index.toLong(), "Операция " + index + " ₽", "unknown"
                )
            )
        }

        assertEquals(
            UnrecognizedNotificationEnqueueResult.QUEUE_FULL,
            repository.enqueueUnrecognized("ru.bank.app", "Банк", "overflow", 999L, "Операция 1 ₽", "unknown")
        )
        assertEquals(NotificationCaptureAuditRepository.MAX_PENDING_UNRECOGNIZED, repository.loadPendingUnrecognized().size)
    }

    @Test
    fun storageFailureIsReportedInsteadOfClaimingPersistence() {
        val store = MemoryStore().apply { failWrites = true }
        val repository = NotificationCaptureAuditRepository(store)

        assertFalse(repository.appendEvent(event(1L, "key")))
        assertEquals(
            UnrecognizedNotificationEnqueueResult.STORAGE_ERROR,
            repository.enqueueUnrecognized("ru.bank.app", "Банк", "key", 1L, "Перевод 1 ₽", "unknown")
        )
    }

    @Test
    fun detectorRecognizesSignedSberInterbankTransfers() {
        assertTrue(
            BankNotificationFinancialCandidateDetector.isPotentialFinancialMessage(
                "− 2 ₽ Ино Банк\nОстаток 4 200 ₽"
            )
        )
        assertTrue(
            BankNotificationFinancialCandidateDetector.isPotentialFinancialMessage(
                "− 3 ₽ Альфа-Банк\n45,81 ₽ ••8551"
            )
        )
    }

    @Test
    fun detectorRecognizesSignedSberMerchantPurchaseWithoutExplicitPurchaseWord() {
        assertTrue(
            BankNotificationFinancialCandidateDetector.isPotentialFinancialMessage(
                "− 94,99 ₽ Магнит\n5,82 ₽ ••8551"
            )
        )
    }

    @Test
    fun detectorRecognizesExplicitTransactionsButExcludesBalanceOnlyAlerts() {
        assertTrue(
            BankNotificationFinancialCandidateDetector.isPotentialFinancialMessage(
                "Оплата Магнит 1 250,50 ₽"
            )
        )
        assertTrue(
            BankNotificationFinancialCandidateDetector.isPotentialFinancialMessage(
                "Входящий перевод по СБП + 450 ₽"
            )
        )
        assertFalse(
            BankNotificationFinancialCandidateDetector.isPotentialFinancialMessage(
                "Остаток на карте 4 200 ₽"
            )
        )
        assertFalse(
            BankNotificationFinancialCandidateDetector.isPotentialFinancialMessage(
                "Погода: завтра 12 °C"
            )
        )
    }


    @Test
    fun detectorRecognizesParserSupportedRubleSuffixesAndDirectionLabels() {
        assertTrue(
            BankNotificationFinancialCandidateDetector.isPotentialFinancialMessage(
                "Приход + 5 188.50 RUR Пополнение"
            )
        )
        assertTrue(
            BankNotificationFinancialCandidateDetector.isPotentialFinancialMessage(
                "Расход 120,50 р Транспорт"
            )
        )
        assertTrue(
            BankNotificationFinancialCandidateDetector.isPotentialFinancialMessage(
                "− 500 RUR Альфа-Банк\nОстаток 4 200 RUR"
            )
        )
        assertTrue(
            BankNotificationFinancialCandidateDetector.isPotentialFinancialMessage(
                "− 25 р Магнит\nОстаток 35 р"
            )
        )
        assertTrue(
            BankNotificationFinancialCandidateDetector.isPotentialFinancialMessage(
                "PRIXOD 8 507.00 RUR KAPTA *2362"
            )
        )
        assertTrue(
            BankNotificationFinancialCandidateDetector.isPotentialFinancialMessage(
                "RACXOD 300.00 RUB KAPTA *2362 ATM4 OCTATOK 3 043.61 RUB"
            )
        )
    }

    @Test
    fun detectorExcludesNonFinalNoticesBeforeUnrecognizedQueueing() {
        val nonFinalMessages = listOf(
            "Перевод 500.00 RUB клиенту отклонен. Операция отклонена",
            "Подтвердите перевод 500 ₽. Код подтверждения 1234",
            "Будет выполнен платеж 100 ₽ завтра",
            "Оплата не прошла: 1 200 ₽, недостаточно средств"
        )
        nonFinalMessages.forEach { message ->
            assertFalse(
                "Не должно попасть в очередь финансовых кандидатов: $message",
                BankNotificationFinancialCandidateDetector.isPotentialFinancialMessage(message)
            )
        }
    }

    private fun event(
        timestamp: Long,
        key: String,
        message: String = "Покупка Магнит 100 ₽"
    ) = NotificationCaptureLogEntry(
        id = "event-" + key,
        sourcePackage = "ru.sberbankmobile",
        sourceLabel = "СберБанк",
        observedAtMillis = timestamp,
        outcome = NotificationCaptureOutcome.RECOGNIZED,
        notificationKey = key,
        operationType = "TRANSFER_OUT",
        flow = "EXPENSE",
        amountKopecks = 200L,
        merchant = "Ино Банк",
        details = null,
        messagePreview = message
    )

    companion object {
        private var itCounter = 0
    }

    @Test
    fun detectorRecognizesRussianBankRefundAndSbpTransferWithSeparateFee() {
        assertTrue(
            BankNotificationFinancialCandidateDetector.isPotentialFinancialMessage(
                "Возврат по СБП 21.20р Счет*3902 от АО НСПК_В2С Баланс 21.20р"
            )
        )
        assertTrue(
            BankNotificationFinancialCandidateDetector.isPotentialFinancialMessage(
                "Быстрый перевод (СБП). Переведено 20 000.00 RUR, комиссия 350.00 RUR Получатель: Владислав Игоревич А"
            )
        )
    }


}
