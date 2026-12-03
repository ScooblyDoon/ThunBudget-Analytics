package ru.scooblydoon.thunbudget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationPayloadRedactorTest {
    @Test
    fun hidesMaskedCardAndAccountIdentifiers() {
        val raw = "Покупка Магнит 500 ₽, карта *1234, счёт RUB...5678"
        val redacted = NotificationPayloadRedactor.redact(raw)
        assertFalse(redacted.contains("*1234"))
        assertFalse(redacted.contains("5678"))
        assertTrue(redacted.contains("[скрыто]") || redacted.contains("[номер скрыт]"))
    }

    @Test
    fun keepsTransactionAmountAndMerchant() {
        val redacted = NotificationPayloadRedactor.redact("Покупка Магнит 1 250,50 ₽")
        assertTrue(redacted.contains("Магнит"))
        assertTrue(redacted.contains("1 250,50 ₽"))
    }

    @Test
    fun capsStoredPayloadLength() {
        assertEquals(2_000, NotificationPayloadRedactor.redact("x".repeat(4_000)).length)
    }
}
