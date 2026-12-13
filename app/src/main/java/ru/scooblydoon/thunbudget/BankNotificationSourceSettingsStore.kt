package ru.scooblydoon.thunbudget

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

internal enum class BankNotificationSourceMode {
    ALL_BANK_APPLICATIONS,
    SELECTED_APPLICATIONS
}

internal data class SeenBankNotificationSource(
    val packageName: String,
    val lastSeenAtMillis: Long,
    val sourceApplicationLabel: String? = null
)

/**
 * Explicit local source settings for the universal notification listener.
 *
 * ALL_BANK_APPLICATIONS is the default: only positively identified bank apps
 * are eligible, regardless of the app's notification text. Android may still
 * deliver callbacks for other apps, but the listener rejects those before
 * extracting notification content.
 * SELECTED_APPLICATIONS narrows processing to bank apps observed on-device.
 */
internal class BankNotificationSourceSettingsStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(
        PREFS_NAME,
        Context.MODE_PRIVATE
    )

    @Synchronized
    fun mode(): BankNotificationSourceMode =
        when (preferences.getString(KEY_MODE, null)) {
            null, "", "ALL_APPLICATIONS", BankNotificationSourceMode.ALL_BANK_APPLICATIONS.name ->
                BankNotificationSourceMode.ALL_BANK_APPLICATIONS
            BankNotificationSourceMode.SELECTED_APPLICATIONS.name ->
                BankNotificationSourceMode.SELECTED_APPLICATIONS
            else -> BankNotificationSourceMode.ALL_BANK_APPLICATIONS
        }

    @Synchronized
    fun setMode(mode: BankNotificationSourceMode) {
        check(preferences.edit().putString(KEY_MODE, mode.name).commit()) {
            "Не удалось сохранить режим источников уведомлений."
        }
    }

    @Synchronized
    fun recordSeenSource(
        packageName: String,
        observedAtMillis: Long,
        sourceApplicationLabel: String? = null
    ) {
        val safePackage = packageName.trim().take(180)
        if (!BankNotificationApplicationRegistry.isBankApplication(safePackage, sourceApplicationLabel)) return
        val current = readSources().associateBy { it.packageName }.toMutableMap()
        current[safePackage] = SeenBankNotificationSource(
            packageName = safePackage,
            lastSeenAtMillis = maxOf(0L, observedAtMillis),
            sourceApplicationLabel = sourceApplicationLabel?.trim()?.take(100)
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
                            .put("label", source.sourceApplicationLabel)
                    )
                }
        }
        check(preferences.edit().putString(KEY_SEEN_SOURCES, encoded.toString()).commit()) {
            "Не удалось сохранить список приложений-источников."
        }
    }

    @Synchronized
    fun seenSources(): List<SeenBankNotificationSource> =
        readSources()
            .filter { source ->
                BankNotificationApplicationRegistry.isBankApplication(
                    source.packageName,
                    source.sourceApplicationLabel
                )
            }
            .sortedByDescending { it.lastSeenAtMillis }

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
    fun isSourceEnabled(packageName: String, sourceApplicationLabel: String? = null): Boolean {
        if (!BankNotificationApplicationRegistry.isBankApplication(packageName, sourceApplicationLabel)) {
            return false
        }
        return when (mode()) {
            BankNotificationSourceMode.ALL_BANK_APPLICATIONS -> true
            BankNotificationSourceMode.SELECTED_APPLICATIONS -> packageName in selectedPackages()
        }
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
                    lastSeenAtMillis = row.optLong("lastSeen", 0L).coerceAtLeast(0L),
                    sourceApplicationLabel = row.optString("label").takeIf(String::isNotBlank)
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
