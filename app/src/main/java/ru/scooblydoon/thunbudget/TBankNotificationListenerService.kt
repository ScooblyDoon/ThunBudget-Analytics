package ru.scooblydoon.thunbudget

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * Diagnostic-only listener. It only creates local review candidates and never
 * writes to the income or expense ledger.
 */
class TBankNotificationListenerService : NotificationListenerService() {
    override fun onListenerConnected() {
        super.onListenerConnected()
        NotificationListenerDiagnosticsStore.onConnected(applicationContext)
    }

    override fun onListenerDisconnected() {
        NotificationListenerDiagnosticsStore.onDisconnected(applicationContext)
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (sbn.packageName != TBankNotificationParser.T_BANK_PACKAGE) return
        NotificationListenerDiagnosticsStore.onNotificationReceived(applicationContext)

        runCatching {
            val extras = sbn.notification?.extras ?: run {
                NotificationListenerDiagnosticsStore.onIgnored(applicationContext)
                return
            }
            val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
            val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
            val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
            val parsed = TBankNotificationParser.parse(
                TBankNotificationParser.Input(
                    packageName = sbn.packageName,
                    title = title,
                    text = text,
                    bigText = bigText,
                    postTimeMillis = sbn.postTime,
                    // SBN key can be reused by an app; posting time separates later alerts.
                    notificationKey = sbn.key?.let { "$it@\${sbn.postTime}" }
                )
            )
            if (parsed == null || parsed.flow == TBankNotificationParser.Flow.NONE) {
                NotificationListenerDiagnosticsStore.onIgnored(applicationContext)
                return
            }

            val payload = NotificationPayloadRedactor.redact(
                listOfNotNull(title, text, bigText).distinct().joinToString("\n")
            )
            val repository = NotificationReviewQueueRepository(
                SharedPreferencesNotificationQueueStore(
                    getSharedPreferences("thunbudget_bank_import", MODE_PRIVATE)
                )
            )
            when (repository.enqueue(parsed, sbn.packageName, payload)) {
                NotificationQueueEnqueueResult.INSERTED ->
                    NotificationListenerDiagnosticsStore.onQueued(applicationContext)
                NotificationQueueEnqueueResult.ALREADY_QUEUED,
                NotificationQueueEnqueueResult.ALREADY_REVIEWED ->
                    NotificationListenerDiagnosticsStore.onDuplicate(applicationContext)
            }
        }.onFailure { error ->
            NotificationListenerDiagnosticsStore.onError(applicationContext, error)
        }
    }
}
