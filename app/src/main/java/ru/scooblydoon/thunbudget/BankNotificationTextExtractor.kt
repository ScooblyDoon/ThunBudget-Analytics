package ru.scooblydoon.thunbudget

import android.app.Notification
import android.os.Bundle

/**
 * Android and banking apps may use NBSP, narrow NBSP, figure spaces and
 * typographic punctuation that looks like ordinary spaces, minus signs or
 * hyphens. Normalize those characters before the source adapters, detector
 * and parser run their matching rules.
 *
 * In particular, Sber uses U+2796 HEAVY MINUS SIGN (➖) before outgoing
 * amounts, U+2795 HEAVY PLUS SIGN (➕) before incoming amounts, and U+2011
 * NON-BREAKING HYPHEN in names such as "Т‑Банк".
 */
internal fun normalizeBankNotificationWhitespace(value: String): String =
    value
        .replace(
            Regex("[\\u00A0\\u1680\\u2000-\\u200A\\u202F\\u205F\\u3000\\u200B\\uFEFF]"),
            " "
        )
        .replace('\u2796', '-')
        .replace('\u2795', '+')
        .replace('\uFF0B', '+')
        .replace('\uFE62', '+')
        .replace('\u2010', '-')
        .replace('\u2011', '-')

/** Immutable notification text snapshot, including Android MessagingStyle messages. */
internal data class BankNotificationTextPayload(
    val title: String?,
    val bigTitle: String?,
    val bigText: String?,
    val text: String?
) {
    val hasContent: Boolean
        get() = listOf(title, bigTitle, bigText, text).any { !it.isNullOrBlank() }

    fun redactedSourceText(): String =
        listOfNotNull(title, bigTitle, text, bigText)
            .filter(String::isNotBlank)
            .distinct()
            .joinToString("\n")
}

internal object BankNotificationTextExtractor {
    private const val MESSAGE_TEXT_KEY = "text"

    fun extract(notification: Notification): BankNotificationTextPayload {
        val extras = notification.extras
        val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()
        val bigTitle = listOfNotNull(
            extras?.getCharSequence(Notification.EXTRA_TITLE_BIG)?.toString(),
            extras?.getCharSequence("android.conversationTitle")?.toString()
        ).firstOrNull { it.isNotBlank() }
        val bigText = extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()

        val textParts = buildList {
            listOf(
                Notification.EXTRA_TEXT,
                Notification.EXTRA_SUB_TEXT,
                Notification.EXTRA_INFO_TEXT,
                Notification.EXTRA_SUMMARY_TEXT
            ).forEach { key ->
                extras?.getCharSequence(key)?.toString()
                    ?.takeIf(String::isNotBlank)
                    ?.let(::add)
            }
            extras?.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
                ?.mapNotNull { it?.toString()?.takeIf(String::isNotBlank) }
                ?.let(::addAll)
            extras?.getCharSequenceArray(Notification.EXTRA_REMOTE_INPUT_HISTORY)
                ?.mapNotNull { it?.toString()?.takeIf(String::isNotBlank) }
                ?.let(::addAll)

            addMessagingStyleMessages(extras, Notification.EXTRA_MESSAGES)
            addMessagingStyleMessages(extras, Notification.EXTRA_HISTORIC_MESSAGES)

            notification.tickerText?.toString()
                ?.takeIf(String::isNotBlank)
                ?.let(::add)
        }.distinct()

        return BankNotificationTextPayload(
            title = title?.takeIf(String::isNotBlank),
            bigTitle = bigTitle,
            bigText = bigText?.takeIf(String::isNotBlank),
            text = textParts.takeIf { it.isNotEmpty() }?.joinToString("\n")
        )
    }

    private fun MutableList<String>.addMessagingStyleMessages(extras: Bundle?, key: String) {
        val messages = runCatching { extras?.getParcelableArray(key) }.getOrNull() ?: return
        messages.forEach { parcelable ->
            val message = parcelable as? Bundle ?: return@forEach
            message.getCharSequence(MESSAGE_TEXT_KEY)?.toString()
                ?.takeIf(String::isNotBlank)
                ?.let(::add)
        }
    }
}
