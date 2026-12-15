package ru.scooblydoon.thunbudget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class VoiceInputUtilsTest {
    private val today = LocalDate.parse("2026-11-20")
    private val categories = listOf(
        BudgetCategory("Продукты", 25.0),
        BudgetCategory("Транспорт", 10.0),
        BudgetCategory("Кафе и развлечения", 10.0)
    )

    @Test fun extractsExpenseTitleSeparatelyFromVoiceCategory() {
        assertEquals("Автобус", extractVoiceExpenseTitle("Введи расход автобус 100 рублей в транспорт", "Транспорт"))
    }

    @Test fun buildsRecognitionCandidatesWithAlignedConfidenceScores() {
        val candidates = buildVoiceRecognitionCandidates(
            listOf("  расход бензин 2550  ", "расход бензин 250", " "),
            floatArrayOf(0.42f, 0.91f, 0.99f)
        )
        assertEquals(2, candidates.size)
        assertEquals("расход бензин 2550", candidates[0].text)
        assertEquals(0.42f, candidates[0].confidence)
        assertEquals(1, candidates[1].originalIndex)
        assertEquals(0.91f, candidates[1].confidence)
    }

    @Test fun ranksCandidatesByConfidenceWhenScoresAreAvailable() {
        val ranked = rankVoiceRecognitionCandidates(
            listOf(
                VoiceRecognitionCandidate("2550", 0.42f, 0),
                VoiceRecognitionCandidate("250", 0.91f, 1),
                VoiceRecognitionCandidate("2500", 0.70f, 2)
            )
        )
        assertEquals(listOf("250", "2500", "2550"), ranked.map { it.text })
    }

    @Test fun preservesRecognizerOrderWhenConfidenceScoresAreUnavailable() {
        val ranked = rankVoiceRecognitionCandidates(
            listOf(
                VoiceRecognitionCandidate("2500", null, 2),
                VoiceRecognitionCandidate("250", null, 0),
                VoiceRecognitionCandidate("2550", null, 1)
            )
        )
        assertEquals(listOf("250", "2550", "2500"), ranked.map { it.text })
    }

    @Test fun invalidConfidenceScoresAreTreatedAsUnavailable() {
        val candidates = buildVoiceRecognitionCandidates(
            listOf("a", "b", "c"),
            floatArrayOf(-1f, Float.NaN, 1.2f)
        )
        assertEquals(listOf(null, null, null), candidates.map { it.confidence })
    }

    @Test fun flagsLowConfidenceNumericWordButNotLowConfidenceMerchant() {
        assertTrue(
            hasLowConfidenceAmountToken(
                listOf(VoiceRecognitionWordConfidence("2550", 1))
            )
        )
        assertTrue(
            hasLowConfidenceAmountToken(
                listOf(VoiceRecognitionWordConfidence("тысячи", 2))
            )
        )
        assertFalse(
            hasLowConfidenceAmountToken(
                listOf(VoiceRecognitionWordConfidence("Магнит", 1))
            )
        )
        assertFalse(
            hasLowConfidenceAmountToken(
                listOf(VoiceRecognitionWordConfidence("2550", 3))
            )
        )
        assertFalse(
            hasLowConfidenceAmountToken(
                listOf(VoiceRecognitionWordConfidence("2550", 0))
            )
        )
    }

    @Test fun attachesWordConfidenceWarningOnlyToTopRecognitionCandidate() {
        val candidates = buildVoiceRecognitionCandidates(
            listOf("расход бензин 2550", "расход бензин 250"),
            floatArrayOf(0.9f, 0.8f),
            listOf(VoiceRecognitionWordConfidence("2550", 1))
        )
        assertTrue(candidates[0].lowConfidenceAmountToken)
        assertFalse(candidates[1].lowConfidenceAmountToken)
    }

    @Test fun buildsFullTextCandidatesFromNumericAlternativeSpans() {
        val original = VoiceRecognitionCandidate(
            text = "расход бензин 2550",
            confidence = 0.94f,
            originalIndex = 0
        )
        val candidates = buildVoiceNumericAlternativeCandidates(
            candidates = listOf(original),
            alternativesByResult = listOf(
                listOf(
                    VoiceRecognitionSpanAlternative(14, 18, listOf("250", "2500", "бензин"))
                )
            )
        )
        assertEquals(
            listOf("расход бензин 2550", "расход бензин 250", "расход бензин 2500"),
            candidates.map { it.text }
        )
        assertEquals(null, candidates[1].confidence)
        assertEquals(1, candidates[1].originalIndex)
    }

    @Test fun ignoresInvalidOrNonNumericAlternativeSpans() {
        val original = VoiceRecognitionCandidate("расход бензин 2550", 0.94f, 0)
        val candidates = buildVoiceNumericAlternativeCandidates(
            candidates = listOf(original),
            alternativesByResult = listOf(
                listOf(
                    VoiceRecognitionSpanAlternative(-1, 4, listOf("250")),
                    VoiceRecognitionSpanAlternative(14, 99, listOf("250")),
                    VoiceRecognitionSpanAlternative(14, 18, listOf("бензин", "2550"))
                )
            )
        )
        assertEquals(listOf("расход бензин 2550"), candidates.map { it.text })
    }

    @Test fun repairsMisheardAddCommandBeforeParsing() {
        assertEquals(
            "добавь расход 1.500 руб магнит",
            normalizeVoiceRecognitionText("Доброе расход 1.500 руб магнит")
        )
    }

    @Test fun repairsCommonMagnetStoreTranscriptions() {
        assertEquals("магнит", normalizeVoiceRecognitionText("Клим магнит"))
        assertEquals("магнит", normalizeVoiceRecognitionText("Клин магнит"))
        assertEquals("магнит", normalizeVoiceRecognitionText("магни"))
        assertEquals("Магнит", detectVoiceMerchantHint(listOf("магнит", "климагнит", "Клин магнит", "магни")))
    }

    @Test fun keepsMerchantNameAndRemovesMisheardCommandFromExpenseTitle() {
        assertEquals(
            "Магнит",
            extractVoiceExpenseTitle("Доброе расход 1.500 руб магнит", "Продукты")
        )
    }

    @Test fun recognizesGroceryStoreAsProductCategoryHint() {
        assertEquals(
            "Продукты",
            findVoiceCategory("Доброе расход 1.500 руб Клим магнит", categories)?.name
        )
    }
    @Test fun parsesDecimalAmountWithKopecks() {
        assertEquals(1250.50, (parseSpokenAmount("добавь расход 1 250 рублей 50 копеек") ?: 0.0), 0.001)
    }

    @Test fun preservesDotDecimalAmount() {
        assertEquals(1.25, (parseSpokenAmount("добавь расход 1.25 рубля") ?: 0.0), 0.001)
        assertNull(parseVoiceDate("добавь расход 1.25 рубля", today))
    }

    @Test fun parsesDecimalCommaAmount() {
        assertEquals(1250.75, (parseSpokenAmount("добавь расход 1 250,75 рублей") ?: 0.0), 0.001)
    }

    @Test fun parsesSpokenThousandsAndGroupedThousands() {
        assertEquals(54000.0, parseSpokenAmount("54 тысячи рублей") ?: 0.0, 0.001)
        assertEquals(54000.0, parseSpokenAmount("54 тысяч рублей") ?: 0.0, 0.001)
        assertEquals(54000.0, parseSpokenAmount("54 тыс. рублей") ?: 0.0, 0.001)
        assertEquals(54000.0, parseSpokenAmount("54 000 рублей") ?: 0.0, 0.001)
    }

    @Test fun parsesMixedDigitAndWordAmountsAfterMultipliers() {
        assertEquals(1500.0, parseSpokenAmount("1 тысяча пятьсот рублей") ?: 0.0, 0.001)
        assertEquals(1500.0, parseSpokenAmount("1 тысяча 500 рублей") ?: 0.0, 0.001)
        assertEquals(1500.0, parseSpokenAmount("1,5 тысячи рублей") ?: 0.0, 0.001)
        assertEquals(1200000.0, parseSpokenAmount("1 миллион 200 тысяч рублей") ?: 0.0, 0.001)
    }

    @Test fun spokenAmountWordsAreNotUsedAsExpenseDescription() {
        assertEquals(
            "Продукты",
            extractVoiceExpenseTitle(
                "Добавь расход пятьдесят четыре тысячи рублей на продукты",
                "Продукты"
            )
        )
    }


    @Test fun parsesMixedNumericAndSpokenDecimalAmountAfterMultiplier() {
        assertEquals(1500.50, parseSpokenAmount("1 тысяча 500,50 рублей") ?: 0.0, 0.001)
    }

    @Test fun removesSpokenAmountWordsButKeepsMerchantName() {
        assertEquals(
            "Магните",
            extractVoiceExpenseTitle(
                "Добавь расход одна тысяча пятьсот рублей в Магните на продукты",
                "Продукты"
            )
        )
    }

    @Test fun parsesAmountWrittenInWords() {
        assertEquals(2550.0, (parseSpokenAmount("две тысячи пятьсот пятьдесят рублей") ?: 0.0), 0.001)
    }

    @Test fun parsesYesterdayAndDayBeforeYesterday() {
        assertEquals(LocalDate.parse("2026-11-19"), parseVoiceDate("вчера", today))
        assertEquals(LocalDate.parse("2026-11-18"), parseVoiceDate("позавчера", today))
    }

    @Test fun parsesExplicitNumericDate() {
        assertEquals(LocalDate.parse("2026-11-05"), parseVoiceDate("расход за 05.11.2026", today))
    }

    @Test fun parsesDateWithMonthName() {
        assertEquals(LocalDate.parse("2026-11-05"), parseVoiceDate("за 5 ноября", today))
    }

    @Test fun parsesDayAndMonthWithoutYearAsMostRecentPastDate() {
        assertEquals(LocalDate.parse("2026-11-15"), parseVoiceDate("внеси 500 рублей в транспорт за 15 ноября", today))
        assertEquals(LocalDate.parse("2025-12-15"), parseVoiceDate("за 15 декабря", today))
    }

    @Test fun rejectsInvalidDate() {
        assertNull(parseVoiceDate("за 32.13.2026", today))
    }

    @Test fun fuzzyMatchesCategoryInflection() {
        assertEquals("Продукты", findVoiceCategory("добавь расход на продукт", categories)?.name)
    }

    @Test fun doesNotGuessUnrelatedCategory() {
        assertNull(findVoiceCategory("добавь расход 500 рублей на авиабилет", categories))
    }

    @Test fun formatsDigitsAsRussianDate() {
        assertEquals("05.11.2026", formatDateDigits("05112026"))
        assertEquals("05.11.2026", formatDateDigits("05.11.2026"))
    }

    @Test fun convertsIsoVoiceDateToDigitsInDayMonthYearOrder() {
        assertEquals("17112026", voiceDateDigits("2026-11-17"))
        assertEquals("", voiceDateDigits("not-a-date"))
    }

    @Test fun assistantFormatsDatesForDisplayAndSpeech() {
        assertEquals("Период 09.11.2026 — 23.11.2026", "Период 09.11.2026 — 23.11.2026")
        assertEquals("Период 9 ноября 2026 года — 23 ноября 2026 года", assistantSpeechText("Период 09.11.2026 — 23.11.2026"))
    }

    @Test fun parsesMaskedDate() {
        assertEquals(LocalDate.parse("2026-11-05"), parseUserDate("05.11.2026"))
        assertNull(parseUserDate("32.13.2026"))
    }
}
