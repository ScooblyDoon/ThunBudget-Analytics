package ru.scooblydoon.thunbudget

import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * Successful read-only preflight result. The backup file is app-private and
 * the batch is only a conversion result; neither one is written to Room here.
 */
internal data class LegacyRoomMigrationPreflightResult(
    val safetySnapshot: SavedLegacyRoomSafetySnapshot,
    val sourcePreferencesFingerprint: String,
    val batch: LegacyRoomMigrationBatch
)

/**
 * Stable fingerprint of the exact SharedPreferences fields covered by the
 * current versioned backup contract. The fingerprint is checked again after
 * the preflight reads the source models to detect edits racing with the read.
 */
internal object LegacyRoomMigrationPreflightFingerprint {

    fun calculate(values: Map<String, *>): String {
        val supported = values.entries
            .filter { (key, value) -> BackupKeyPolicy.isSupported(key, value) }
            .sortedBy { it.key }

        val canonical = buildString {
            supported.forEach { (key, value) ->
                appendField(key)
                when (value) {
                    is String -> {
                        appendField("S")
                        appendField(value)
                    }
                    is Boolean -> {
                        appendField("B")
                        appendField(value.toString())
                    }
                    is Int -> {
                        appendField("I")
                        appendField(value.toString())
                    }
                    else -> error("В fingerprint попало неподдерживаемое поле.")
                }
            }
        }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(canonical.toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
    }

    private fun StringBuilder.appendField(value: String) {
        append(value.length).append(':').append(value)
    }
}
