package ru.scooblydoon.thunbudget

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

internal enum class BankNotificationSourceMode {
    ALL_APPLICATIONS,
    SELECTED_APPLICATIONS
}

internal data class SeenBankNotificationSource(
    val packageName: String,
    val lastSeenAtMillis: Long
)

/**
 * Explicit local source settings for the universal notification listener.
 *
 * ALL_APPLICATIONS is the default: Android delivers notifications from all
 * apps after the user grants notification-listener access. The parser still
 * decides whether a notification looks like a real financial operation.
 * SELECTED_APPLICATIONS lets the user narrow processing to apps observed by
 * this listener on the device.
 */
internal class BankNotificationSourceSettingsStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(
        PREFS_NAME,
        Context.MODE_PRIVATE
    )

    @Synchronized
    fun mode(): BankNotificationSourceMode =
        runCatching {
            BankNotificationSourceMode.valueOf(
                preferences.getString(KEY_MODE, BankNotificationSourceMode.ALL_APPLICATIONS.name)
                    ?: BankNotificationSourceMode.ALL_APPLICATIONS.name
            )
        }.getOrDefault(BankNotificationSourceMode.ALL_APPLICATIONS)

    @Synchronized
    fun setMode(mode: BankNotificationSourceMode) {
        check(preferences.edit().putString(KEY_MODE, mode.name).commit()) {
            "Не удалось сохранить режим источников уведомлений."
        }
    }

    @Synchronized
    fun recordSeenSource(packageName: String, observedAtMillis: Long) {
        val safePackage = packageName.trim().take(180)
        if (safePackage.isBlank()) return
        val current = readSources().associateBy { it.packageName }.toMutableMap()
        current[safePackage] = SeenBankNotificationSource(
            packageName = safePackage,
            lastSeenAtMillis = maxOf(0L, observedAtMillis)
        )
        val encoded = JSONArray().apply {
            current.values
                .sortedByDescending { it.lastSeenAtMillis }
                .take(MAX_SEEN_SOURCES)
                .forEach { source ->
                    put(
                        JSONObject()
                            .put("package", source.packageName)
                            .put("lastSeen", source.lastSeenAtMillis)
                    )
                }
        }
        check(preferences.edit().putString(KEY_SEEN_SOURCES, encoded.toString()).commit()) {
            "Не удалось сохранить список приложений-источников."
        }
    }

    @Synchronized
    fun seenSources(): List<SeenBankNotificationSource> =
        readSources().sortedByDescending { it.lastSeenAtMillis }

    @Synchronized
    fun selectedPackages(): Set<String> =
        runCatching {
            val values = JSONArray(preferences.getString(KEY_SELECTED_PACKAGES, "[]"))
            (0 until values.length())
                .mapNotNull { values.optString(it).takeIf(String::isNotBlank) }
                .toSet()
        }.getOrDefault(emptySet())

    @Synchronized
    fun setSelected(packageName: String, selected: Boolean) {
        val safePackage = packageName.trim().take(180)
        require(safePackage.isNotBlank())
        val updated = selectedPackages().toMutableSet()
        if (selected) updated += safePackage else updated -= safePackage
        val encoded = JSONArray().apply {
            updated.sorted().forEach(::put)
        }.toString()
        check(preferences.edit().putString(KEY_SELECTED_PACKAGES, encoded).commit()) {
            "Не удалось сохранить выбранные приложения."
        }
    }

    @Synchronized
    fun isSourceEnabled(packageName: String): Boolean =
        when (mode()) {
            BankNotificationSourceMode.ALL_APPLICATIONS -> true
            BankNotificationSourceMode.SELECTED_APPLICATIONS -> packageName in selectedPackages()
        }

    private fun readSources(): List<SeenBankNotificationSource> =
        runCatching {
            val values = JSONArray(preferences.getString(KEY_SEEN_SOURCES, "[]"))
            (0 until values.length()).mapNotNull { index ->
                val row = values.optJSONObject(index) ?: return@mapNotNull null
                val packageName = row.optString("package").trim()
                if (packageName.isBlank()) null
                else SeenBankNotificationSource(
                    packageName = packageName,
                    lastSeenAtMillis = row.optLong("lastSeen", 0L).coerceAtLeast(0L)
                )
            }.distinctBy { it.packageName }
        }.getOrDefault(emptyList())

    private companion object {
        const val PREFS_NAME = "thunbudget_bank_import"
        const val KEY_MODE = "bank_notification_source_mode_v1"
        const val KEY_SEEN_SOURCES = "bank_notification_seen_sources_v1"
        const val KEY_SELECTED_PACKAGES = "bank_notification_selected_packages_v1"
        const val MAX_SEEN_SOURCES = 30
    }
}
