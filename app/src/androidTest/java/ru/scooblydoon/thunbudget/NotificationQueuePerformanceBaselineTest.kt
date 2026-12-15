package ru.scooblydoon.thunbudget

import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Synthetic queue performance baseline. The serialized fixture is created
 * directly in the current V3 format so setup time does not dominate the
 * repository operations being measured.
 */
@RunWith(AndroidJUnit4::class)
class NotificationQueuePerformanceBaselineTest {

    private class MemoryStore(initialValue: String) : NotificationQueueStore {
        var value: String = initialValue
        var readCount: Int = 0
        override fun read(): String {
            readCount++
            return value
        }
        override fun write(value: String): Boolean {
            this.value = value
            return true
        }
    }

    @Test
    fun measuresQueueLoadAndEnqueueAtIncreasingHistorySizes() {
        val packageName = TBankNotificationParser.T_BANK_PACKAGE
        val sizes = listOf(100, 500, 1_000, 2_500, 5_000)

        sizes.forEach { rowCount ->
            val fixture = serializedQueue(rowCount, packageName)
            val warmStore = MemoryStore(fixture)
            val warmQueue = NotificationReviewQueueRepository(warmStore) { "warm-new" }
            assertEquals(rowCount, warmQueue.loadAll().size)

            val loadSamples = mutableListOf<Long>()
            repeat(3) {
                val queue = NotificationReviewQueueRepository(MemoryStore(fixture))
                val started = SystemClock.elapsedRealtimeNanos()
                val rows = queue.loadAll()
                loadSamples += SystemClock.elapsedRealtimeNanos() - started
                assertEquals(rowCount, rows.size)
            }

            val parsedNewEvent = TBankNotificationParser.parse(
                TBankNotificationParser.Input(
                    packageName = packageName,
                    title = "Т-Банк",
                    text = "Покупка Магнит 100 ₽",
                    postTimeMillis = 1_795_100_000_000L,
                    notificationKey = "queue-performance-new-$rowCount"
                )
            )!!
            assertEquals(TBankNotificationParser.Flow.EXPENSE, parsedNewEvent.flow)

            val enqueueSamples = mutableListOf<Long>()
            repeat(3) { sample ->
                val queue = NotificationReviewQueueRepository(
                    MemoryStore(fixture)
                ) { "new-$rowCount-$sample" }
                val started = SystemClock.elapsedRealtimeNanos()
                val result = queue.enqueue(
                    parsedNewEvent,
                    packageName,
                    "Покупка Магнит 100 ₽"
                )
                enqueueSamples += SystemClock.elapsedRealtimeNanos() - started
                assertEquals(NotificationQueueEnqueueResult.INSERTED, result)
                assertEquals(rowCount + 1, queue.loadAll().size)
            }

            val warmReadSamples = mutableListOf<Long>()
            repeat(5) {
                val started = SystemClock.elapsedRealtimeNanos()
                assertEquals(rowCount, warmQueue.loadAll().size)
                warmReadSamples += SystemClock.elapsedRealtimeNanos() - started
            }
            assertEquals("Warm loads should use the process-local snapshot", 1, warmStore.readCount)

            val warmEnqueueStore = MemoryStore(fixture)
            val warmEnqueueQueue = NotificationReviewQueueRepository(warmEnqueueStore) {
                "warm-enqueue-$rowCount"
            }
            assertEquals(rowCount, warmEnqueueQueue.loadAll().size)
            val warmEnqueueSamples = mutableListOf<Long>()
            repeat(3) { sample ->
                val event = TBankNotificationParser.parse(
                    TBankNotificationParser.Input(
                        packageName = packageName,
                        title = "Т-Банк",
                        text = "Покупка Магнит ${101 + sample} ₽",
                        postTimeMillis = 1_795_200_000_000L + sample,
                        notificationKey = "queue-performance-warm-$rowCount-$sample"
                    )
                )!!
                val started = SystemClock.elapsedRealtimeNanos()
                assertEquals(
                    NotificationQueueEnqueueResult.INSERTED,
                    warmEnqueueQueue.enqueue(event, packageName, "Покупка Магнит ${101 + sample} ₽")
                )
                warmEnqueueSamples += SystemClock.elapsedRealtimeNanos() - started
            }
            assertEquals("Warm enqueues should not re-read SharedPreferences", 1, warmEnqueueStore.readCount)

            Log.i(
                TAG,
                "rows=$rowCount " +
                    "queueColdLoadMedianMs=${medianMillis(loadSamples)} " +
                    "queueColdEnqueueMedianMs=${medianMillis(enqueueSamples)} " +
                    "queueWarmLoadMedianMs=${medianMillis(warmReadSamples)} " +
                    "queueWarmEnqueueMedianMs=${medianMillis(warmEnqueueSamples)}"
            )
        }
        assertTrue("Queue benchmark completed", sizes.last() == 5_000)
    }

    private fun serializedQueue(size: Int, packageName: String): String = buildString {
        append(HEADER).append('\n')
        repeat(size) { index ->
            val stableKey = "tbank:$packageName:queue-performance-$index"
            val fields = listOf(
                "queue-$index",
                packageName,
                "queue-notification-$index",
                null,
                TBankNotificationParser.OperationType.PURCHASE.name,
                TBankNotificationParser.Flow.EXPENSE.name,
                (10_000L + index).toString(),
                "RUB",
                "Магнит",
                "Продукты",
                (1_795_000_000_000L + index * 1_000L).toString(),
                "0.95",
                "",
                "Покупка Магнит 100 ₽",
                NotificationQueueStatus.PENDING.name,
                null,
                null,
                null,
                null,
                null,
                stableKey,
                "false",
                null,
                null
            )
            append(fields.joinToString("\t") { encodeField(it) }).append('\n')
        }
    }

    private fun encodeField(value: String?): String =
        value?.let {
            Base64.getUrlEncoder().withoutPadding().encodeToString(it.toByteArray(Charsets.UTF_8))
        } ?: "~"

    private fun medianMillis(samples: List<Long>): String {
        val medianNanos = samples.sorted()[samples.size / 2]
        return "%.2f".format(java.util.Locale.US, medianNanos / 1_000_000.0)
    }

    private companion object {
        const val HEADER = "THUNBUDGET_NOTIFICATION_QUEUE_V3"
        const val TAG = "ThunBudgetQueuePerfAudit"
    }
}
