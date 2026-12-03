package ru.scooblydoon.thunbudget

import android.content.Context
import android.content.SharedPreferences

/** Android persistence adapter; queue data stays local in app-private preferences. */
class SharedPreferencesNotificationQueueStore(
    private val preferences: SharedPreferences,
    private val key: String = "tbank_notification_review_queue_v1"
) : NotificationQueueStore {
    override fun read(): String? = preferences.getString(key, null)
    override fun write(value: String): Boolean =
        preferences.edit().putString(key, value).commit()
}


/**
 * One process-wide repository instance is shared by the NotificationListenerService
 * and MainActivity. The repository serializes mutations so concurrent push events
 * cannot overwrite each other's queue snapshots.
 */
internal object NotificationReviewQueueRepositoryProvider {
    @Volatile
    private var instance: NotificationReviewQueueRepository? = null

    fun get(context: Context): NotificationReviewQueueRepository {
        instance?.let { return it }
        return synchronized(this) {
            instance ?: NotificationReviewQueueRepository(
                SharedPreferencesNotificationQueueStore(
                    context.applicationContext.getSharedPreferences(
                        "thunbudget_bank_import",
                        Context.MODE_PRIVATE
                    )
                )
            ).also { instance = it }
        }
    }
}
