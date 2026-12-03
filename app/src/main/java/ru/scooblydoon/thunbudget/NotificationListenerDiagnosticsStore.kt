package ru.scooblydoon.thunbudget

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings

internal data class NotificationListenerDiagnostics(
    val listenerConnected: Boolean = false,
    val lastConnectedAtMillis: Long = 0L,
    val lastNotificationAtMillis: Long = 0L,
    val notificationsReceived: Int = 0,
    val uniqueNotifications: Int = 0,
    val eventsQueued: Int = 0,
    val ignoredNotifications: Int = 0,
    val duplicateNotifications: Int = 0,
    val lastError: String? = null
)

internal object NotificationListenerDiagnosticsStore {
    private const val PREFS = "thunbudget_bank_import"
    private const val CONNECTED = "listener_connected"
    private const val LAST_CONNECTED = "listener_last_connected"
    private const val LAST_NOTIFICATION = "listener_last_notification"
    private const val RECEIVED = "listener_notifications_received"
    private const val UNIQUE = "listener_unique_notifications"
    private const val UNIQUE_KEYS = "listener_unique_notification_keys"
    private const val QUEUED = "listener_events_queued"
    private const val IGNORED = "listener_ignored_notifications"
    private const val DUPLICATES = "listener_duplicate_notifications"
    private const val LAST_ERROR = "listener_last_error"

    @Synchronized
    fun read(context: Context): NotificationListenerDiagnostics {
        val prefs = preferences(context)
        return NotificationListenerDiagnostics(
            listenerConnected = prefs.getBoolean(CONNECTED, false),
            lastConnectedAtMillis = prefs.getLong(LAST_CONNECTED, 0L),
            lastNotificationAtMillis = prefs.getLong(LAST_NOTIFICATION, 0L),
            notificationsReceived = prefs.getInt(RECEIVED, 0),
            uniqueNotifications = prefs.getInt(UNIQUE, 0),
            eventsQueued = prefs.getInt(QUEUED, 0),
            ignoredNotifications = prefs.getInt(IGNORED, 0),
            duplicateNotifications = prefs.getInt(DUPLICATES, 0),
            lastError = prefs.getString(LAST_ERROR, null)
        )
    }

    @Synchronized
    fun onConnected(context: Context) {
        preferences(context).edit()
            .putBoolean(CONNECTED, true)
            .putLong(LAST_CONNECTED, System.currentTimeMillis())
            .remove(LAST_ERROR)
            .apply()
    }

    @Synchronized
    fun onDisconnected(context: Context) {
        preferences(context).edit().putBoolean(CONNECTED, false).apply()
    }

    @Synchronized
    fun onNotificationReceived(context: Context, deliveryKey: String?) {
        val prefs = preferences(context)
        val currentKeys = runCatching {
            org.json.JSONArray(prefs.getString(UNIQUE_KEYS, "[]")).let { array ->
                (0 until array.length()).mapNotNull { array.optString(it).takeIf(String::isNotBlank) }
            }
        }.getOrDefault(emptyList()).toMutableList()

        val isUnique = deliveryKey.isNullOrBlank() || deliveryKey !in currentKeys
        if (!deliveryKey.isNullOrBlank() && isUnique) {
            currentKeys += deliveryKey
            while (currentKeys.size > 256) currentKeys.removeAt(0)
        }

        val editor = prefs.edit()
            .putLong(LAST_NOTIFICATION, System.currentTimeMillis())
            .putInt(RECEIVED, prefs.getInt(RECEIVED, 0) + 1)
        if (isUnique) editor.putInt(UNIQUE, prefs.getInt(UNIQUE, 0) + 1)
        if (!deliveryKey.isNullOrBlank() && isUnique) {
            editor.putString(UNIQUE_KEYS, org.json.JSONArray(currentKeys).toString())
        }
        editor.apply()
    }

    @Synchronized
    fun onQueued(context: Context) {
        val prefs = preferences(context)
        prefs.edit().putInt(QUEUED, prefs.getInt(QUEUED, 0) + 1).apply()
    }

    @Synchronized
    fun onIgnored(context: Context) {
        val prefs = preferences(context)
        prefs.edit().putInt(IGNORED, prefs.getInt(IGNORED, 0) + 1).apply()
    }

    @Synchronized
    fun onDuplicate(context: Context) {
        val prefs = preferences(context)
        prefs.edit().putInt(DUPLICATES, prefs.getInt(DUPLICATES, 0) + 1).apply()
    }

    @Synchronized
    fun onError(context: Context, error: Throwable) {
        val rawMessage = error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
        val safeMessage = NotificationPayloadRedactor.redact(rawMessage).take(160)
        preferences(context).edit()
            .putString(LAST_ERROR, safeMessage)
            .apply()
    }

    fun isAccessEnabled(context: Context): Boolean {
        val component = ComponentName(context, TBankNotificationListenerService::class.java)
        if (Build.VERSION.SDK_INT >= 27) {
            return runCatching {
                context.getSystemService(NotificationManager::class.java)
                    .isNotificationListenerAccessGranted(component)
            }.getOrDefault(false)
        }
        val enabled = Settings.Secure.getString(
            context.contentResolver, "enabled_notification_listeners"
        ) ?: return false
        return enabled.split(':').any { raw ->
            ComponentName.unflattenFromString(raw)?.let { it == component } == true
        }
    }

    fun openAccessSettings(context: Context) {
        context.startActivity(
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    private fun preferences(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
