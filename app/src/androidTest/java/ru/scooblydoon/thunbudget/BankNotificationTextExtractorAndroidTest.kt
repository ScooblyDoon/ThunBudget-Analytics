package ru.scooblydoon.thunbudget

import android.app.Notification
import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BankNotificationTextExtractorAndroidTest {

    @Test
    fun extractsMessagingStyleTransactionTextAndSeparateBalanceLine() {
        val message = Bundle().apply {
            putCharSequence("text", "− 1 ₽ Т-Банк")
            putCharSequence("sender", "СберБанк")
        }
        val notification = Notification().apply {
            extras = Bundle().apply {
                putCharSequence(Notification.EXTRA_TITLE, "СберБанк")
                putParcelableArray(Notification.EXTRA_MESSAGES, arrayOf(message))
                putParcelableArray(
                    Notification.EXTRA_HISTORIC_MESSAGES,
                    arrayOf(
                        Bundle().apply {
                            putCharSequence("text", "Предыдущая оплата 888 ₽, Магнит")
                        }
                    )
                )
                putCharSequenceArray(
                    Notification.EXTRA_REMOTE_INPUT_HISTORY,
                    arrayOf("Да, это мой ответ, а не сообщение банка")
                )
                putCharSequenceArray(
                    Notification.EXTRA_TEXT_LINES,
                    arrayOf("0,81 ₽ ••8551")
                )
            }
        }

        val payload = BankNotificationTextExtractor.extract(notification)

        assertTrue(payload.title.orEmpty().contains("СберБанк"))
        assertTrue(payload.text.orEmpty().contains("− 1 ₽ Т-Банк"))
        assertTrue(payload.text.orEmpty().contains("0,81 ₽ ••8551"))
        assertFalse(payload.text.orEmpty().contains("Да, это мой ответ"))
        assertFalse(payload.text.orEmpty().contains("Предыдущая оплата 888 ₽"))
        assertTrue(payload.hasContent)
    }
}
