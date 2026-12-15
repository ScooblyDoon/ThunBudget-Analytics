package ru.scooblydoon.thunbudget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OfflineRussianLanguageSupportTest {
    @Test fun recognizesRussianLocaleTags() {
        assertTrue(isRussianRecognitionLanguage("ru-RU"))
        assertTrue(isRussianRecognitionLanguage("ru"))
        assertTrue(isRussianRecognitionLanguage("RU-ru"))
        assertFalse(isRussianRecognitionLanguage("en-US"))
        assertFalse(isRussianRecognitionLanguage("uk-UA"))
    }

    @Test fun installedRussianModelTakesPriorityOverOtherStates() {
        assertEquals(
            OfflineRussianLanguageState.INSTALLED,
            resolveOfflineRussianLanguageState(
                installed = listOf("en-US", "ru-RU"),
                pending = listOf("ru"),
                supported = listOf("ru")
            )
        )
    }

    @Test fun pendingRussianModelIsReportedSeparately() {
        assertEquals(
            OfflineRussianLanguageState.PENDING,
            resolveOfflineRussianLanguageState(
                installed = listOf("en-US"),
                pending = listOf("ru-RU"),
                supported = emptyList()
            )
        )
    }

    @Test fun supportedButNotInstalledRussianModelCanBeDownloaded() {
        assertEquals(
            OfflineRussianLanguageState.DOWNLOAD_AVAILABLE,
            resolveOfflineRussianLanguageState(
                installed = listOf("en-US"),
                pending = emptyList(),
                supported = listOf("ru-RU")
            )
        )
    }

    @Test fun remoteOnlyRussianRecognitionIsNeverConsideredOfflineSupport() {
        assertEquals(
            OfflineRussianLanguageState.UNSUPPORTED,
            resolveOfflineRussianLanguageState(
                installed = listOf("en-US"),
                pending = emptyList(),
                supported = emptyList()
            )
        )
    }
}
