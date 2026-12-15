package ru.scooblydoon.thunbudget

import java.util.Locale

internal enum class OfflineRussianLanguageState {
    INSTALLED,
    PENDING,
    DOWNLOAD_AVAILABLE,
    UNSUPPORTED
}

internal fun isRussianRecognitionLanguage(languageTag: String): Boolean =
    Locale.forLanguageTag(languageTag).language.equals("ru", ignoreCase = true)

internal fun resolveOfflineRussianLanguageState(
    installed: List<String>,
    pending: List<String>,
    supported: List<String>
): OfflineRussianLanguageState = when {
    installed.any(::isRussianRecognitionLanguage) -> OfflineRussianLanguageState.INSTALLED
    pending.any(::isRussianRecognitionLanguage) -> OfflineRussianLanguageState.PENDING
    supported.any(::isRussianRecognitionLanguage) -> OfflineRussianLanguageState.DOWNLOAD_AVAILABLE
    else -> OfflineRussianLanguageState.UNSUPPORTED
}
