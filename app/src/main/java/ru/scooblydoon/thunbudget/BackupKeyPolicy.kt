package ru.scooblydoon.thunbudget

/**
 * Explicit allowlist for the user backup format.
 *
 * The same key/type policy is used on export and restore so the app does not
 * create a backup that its own restore path rejects. Device-local permissions,
 * backup slots and recovery snapshots are intentionally excluded.
 */
internal object BackupKeyPolicy {
    private val stringKeys = setOf(
        "expenses",
        "categories",
        "income",
        "savings",
        "period_start",
        "period_end",
        "period_incomes",
        "income_entries",
        "recurring_payments_v1",
        "flexible_periods_v1",
        "reporting_period_category_plans_v1",
        "analytics_manual_allocation_snapshot",
        "budget_redistribution_ledger_v1",
        "dashboard_order",
        "navigation_order",
        "reporting_first_start_day",
        "reporting_first_end_day",
        "assistant_memory_v1",
        "assistant_recognition_aliases_v1",
        "merchant_category_rules_v1"
    )

    private val booleanKeys = setOf(
        "dark_theme",
        "income_ledger_migration_v1",
        "budget_auto_redistribution_enabled",
        "analytics_auto_allocation",
        "widget_hide_amounts"
    )

    private val integerKeys = setOf("selected_reporting_period")

    fun isSupported(key: String, value: Any?): Boolean = when (value) {
        is String -> key in stringKeys
        is Boolean -> key in booleanKeys
        is Int -> key in integerKeys && value in -1..1
        else -> false
    }

    /** True when a key belongs to the backup contract, regardless of its stored type. */
    fun isKnownKey(key: String): Boolean =
        key in stringKeys ||
            key in booleanKeys ||
            key in integerKeys ||
            key == "payment_notification_permission_requested"

    /**
     * Older builds could accidentally export this OS-permission prompt flag.
     * Accept it only as a legacy field to ignore; never copy it to another device.
     */
    fun isLegacyDeviceOnlyKey(key: String, value: Any?): Boolean =
        key == "payment_notification_permission_requested" && value is Boolean
}
