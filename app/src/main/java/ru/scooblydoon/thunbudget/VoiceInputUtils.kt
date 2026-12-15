package ru.scooblydoon.thunbudget

import java.time.LocalDate
import java.util.Locale

internal data class VoiceRecognitionWordConfidence(
    val text: String,
    val confidenceLevel: Int
)

internal data class VoiceRecognitionSpanAlternative(
    val startPosition: Int,
    val endPosition: Int,
    val alternatives: List<String>
)

internal data class VoiceRecognitionCandidate(
    val text: String,
    val confidence: Float? = null,
    val originalIndex: Int = 0,
    val lowConfidenceAmountToken: Boolean = false
)

internal fun hasLowConfidenceAmountToken(
    parts: List<VoiceRecognitionWordConfidence>
): Boolean = parts.any { part ->
    // Android 14 confidence levels: 1 = LOW, 2 = MEDIUM_LOW.
    part.confidenceLevel in 1..2 && parseSpokenAmount(part.text) != null
}

internal fun buildVoiceRecognitionCandidates(
    recognizedTexts: List<String>,
    confidenceScores: FloatArray?,
    wordConfidenceParts: List<VoiceRecognitionWordConfidence> = emptyList()
): List<VoiceRecognitionCandidate> =
    recognizedTexts.mapIndexedNotNull { index, rawText ->
        val text = rawText.trim()
        if (text.isBlank()) return@mapIndexedNotNull null
        val confidence = confidenceScores
            ?.getOrNull(index)
            ?.takeIf { it.isFinite() && it in 0f..1f }
        VoiceRecognitionCandidate(
            text = text,
            confidence = confidence,
            originalIndex = index,
            lowConfidenceAmountToken = index == 0 && hasLowConfidenceAmountToken(wordConfidenceParts)
        )
    }

internal fun buildVoiceNumericAlternativeCandidates(
    candidates: List<VoiceRecognitionCandidate>,
    alternativesByResult: List<List<VoiceRecognitionSpanAlternative>>,
    maxAdditionalCandidates: Int = 3
): List<VoiceRecognitionCandidate> {
    if (candidates.isEmpty() || maxAdditionalCandidates <= 0) return candidates

    val seenTexts = candidates.mapTo(mutableSetOf()) { it.text }
    val additional = mutableListOf<VoiceRecognitionCandidate>()
    var nextOriginalIndex = (candidates.maxOfOrNull { it.originalIndex } ?: -1) + 1

    for (candidate in candidates.sortedBy { it.originalIndex }) {
        val originalAmount = parseSpokenAmount(candidate.text)
        val spans = alternativesByResult.getOrNull(candidate.originalIndex).orEmpty()
        for (span in spans.sortedBy { it.startPosition }) {
            if (span.startPosition < 0 ||
                span.endPosition <= span.startPosition ||
                span.endPosition > candidate.text.length
            ) continue

            for (alternative in span.alternatives) {
                if (alternative.isBlank()) continue
                val alternativeText = candidate.text.replaceRange(
                    span.startPosition,
                    span.endPosition,
                    alternative
                )
                val alternativeAmount = parseSpokenAmount(alternativeText)
                if (alternativeAmount == null) continue
                val amountChanged = originalAmount == null ||
                    kotlin.math.abs(alternativeAmount - originalAmount) >= 0.0001
                if (amountChanged && seenTexts.add(alternativeText)) {
                    additional += candidate.copy(
                        text = alternativeText,
                        confidence = null,
                        originalIndex = nextOriginalIndex++
                    )
                    if (additional.size >= maxAdditionalCandidates) {
                        return candidates + additional
                    }
                }
            }
        }
    }
    return candidates + additional
}

internal fun rankVoiceRecognitionCandidates(
    candidates: List<VoiceRecognitionCandidate>
): List<VoiceRecognitionCandidate> {
    // Android documents that RESULTS_RECOGNITION is already ordered with
    // the most likely hypothesis first. Keep that order when a service omits
    // confidence scores; only re-rank when usable scores are actually present.
    if (candidates.none { it.confidence != null }) {
        return candidates.sortedBy { it.originalIndex }
    }
    return candidates.sortedWith(
        compareByDescending<VoiceRecognitionCandidate> { it.confidence ?: -1f }
            .thenBy { it.originalIndex }
    )
}

/**
 * Repairs a small set of high-confidence Russian speech-to-text confusions
 * before command parsing. Corrections are contextual to avoid changing
 * ordinary assistant phrases such as greetings.
 */
internal fun normalizeVoiceRecognitionText(phrase: String): String {
    var normalized = phrase.lowercase(Locale("ru", "RU"))
        .replace('ё', 'е')
        .replace(Regex("""[\u00A0\u202F\u2009]+"""), " ")
        .replace(Regex("""\s+"""), " ")
        .trim()

    // On-device recognition can transcribe "добавь расход" as "доброе расход".
    normalized = normalized.replace(
        Regex("""\b(?:доброе|добрый|добрая|добави|дабавь|дабавить)\s+(?=(?:расход|доход|трат[ауые]|поступлен|операци|сумм))"""),
        "добавь "
    )

    // Common phonetic variants observed for the store name "Магнит".
    normalized = normalized.replace(
        Regex("""\bкли(?:м|н)?\s*магнит\b"""),
        "магнит"
    )
    normalized = normalized.replace(
        Regex("""\bмагни(?=\s*(?:$|на\s+продукт))"""),
        "магнит"
    )
    return normalized
}

internal fun detectVoiceMerchantHint(alternatives: List<String>): String? {
    val normalized = alternatives.map { normalizeVoiceRecognitionText(it).trim() }
    val mentionsMagnet = normalized.any { candidate ->
        candidate.replace(Regex("""^(?:магазин|в|на|из)\s+"""), "").trim() == "магнит"
    }
    return "Магнит".takeIf { mentionsMagnet }
}

internal fun parseVoiceDate(phrase: String, today: LocalDate): LocalDate? {
    val normalized = phrase.lowercase(Locale("ru", "RU")).replace('ё', 'е')
    if (Regex("""\b(сегодня|за сегодня)\b""").containsMatchIn(normalized)) return today
    if (Regex("""\b(вчера|за вчера)\b""").containsMatchIn(normalized)) return today.minusDays(1)
    if (Regex("""\b(позавчера|за позавчера)\b""").containsMatchIn(normalized)) return today.minusDays(2)

    val numeric = Regex("""(?<!\d)(\d{1,2})[./-](\d{1,2})(?:[./-](\d{2,4}))?(?!\d)""").find(normalized)?.takeIf { it.groupValues[3].isNotBlank() || Regex("""\b(за|от|дата)\b""").containsMatchIn(normalized) }
    if (numeric != null) {
        val day = numeric.groupValues[1].toIntOrNull() ?: return null
        val month = numeric.groupValues[2].toIntOrNull() ?: return null
        val yearText = numeric.groupValues[3]
        val year = when (yearText.length) {
            0 -> today.year
            2 -> 2000 + (yearText.toIntOrNull() ?: return null)
            else -> yearText.toIntOrNull() ?: return null
        }
        return runCatching { LocalDate.of(year, month, day) }.getOrNull()
    }

    val months = listOf("январ" to 1, "феврал" to 2, "март" to 3, "апрел" to 4,
        "ма" to 5, "июн" to 6, "июл" to 7, "август" to 8, "сентябр" to 9,
        "октябр" to 10, "ноябр" to 11, "декабр" to 12)
    val wordDate = Regex("""\b(\d{1,2})\s+(январ[а-я]*|феврал[а-я]*|март[а-я]*|апрел[а-я]*|ма[йя][а-я]*|июн[а-я]*|июл[а-я]*|август[а-я]*|сентябр[а-я]*|октябр[а-я]*|ноябр[а-я]*|декабр[а-я]*)(?:\s+(\d{4}))?\b""").find(normalized)
    if (wordDate != null) {
        val day = wordDate.groupValues[1].toIntOrNull() ?: return null
        val monthWord = wordDate.groupValues[2]
        val month = months.firstOrNull { monthWord.startsWith(it.first) }?.second ?: return null
        val explicitYear = wordDate.groupValues[3].isNotBlank()
        val year = wordDate.groupValues[3].toIntOrNull() ?: today.year
        val parsed = runCatching { LocalDate.of(year, month, day) }.getOrNull() ?: return null
        return if (!explicitYear && parsed.isAfter(today)) parsed.minusYears(1) else parsed
    }
    return null
}

private fun editDistance(left: String, right: String): Int {
    if (left == right) return 0
    var previous = IntArray(right.length + 1) { it }
    for (i in left.indices) {
        val current = IntArray(right.length + 1)
        current[0] = i + 1
        for (j in right.indices) {
            current[j + 1] = minOf(current[j] + 1, previous[j + 1] + 1,
                previous[j] + if (left[i] == right[j]) 0 else 1)
        }
        previous = current
    }
    return previous[right.length]
}

internal fun extractVoiceExpenseTitle(phrase: String, category: String): String {
    var title = normalizeVoiceRecognitionText(phrase)
    if (category.isNotBlank()) {
        title = title.replace(category.lowercase(Locale("ru", "RU")).replace('ё', 'е'), " ")
    }
    title = title.replace(Regex("[0-9][0-9\\s.,]*"), " ")
        .replace(
            Regex("\\b(?:введи|введите|добавь|добавить|запиши|записать|расход|трату|потратил|потратила|внеси|внести|купил|купила|оплатил|оплатила|на|в|по|рубль|рубля|рублей|руб|р|ноль|один|одна|одно|одну|одного|одной|два|две|двух|три|четыре|пять|шесть|семь|восемь|девять|десять|одиннадцать|двенадцать|тринадцать|четырнадцать|пятнадцать|шестнадцать|семнадцать|восемнадцать|девятнадцать|двадцать|тридцать|сорок|пятьдесят|шестьдесят|семьдесят|восемьдесят|девяносто|сто|двести|триста|четыреста|пятьсот|шестьсот|семьсот|восемьсот|девятьсот|тысяч(?:а|и|у|ей|е)?|тыс|миллион[а-я]*|млн|миллиард[а-я]*|млрд)\\b"), " ")
        .replace(Regex("(^|\\s)и\\s+|\\s+и$"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()
    return title.takeIf { it.length >= 2 }?.replaceFirstChar { it.titlecase(Locale("ru", "RU")) } ?: category
}
internal fun findVoiceCategory(phrase: String, categories: List<BudgetCategory>): BudgetCategory? {
    val normalized = normalizeVoiceRecognitionText(phrase)
    categories.sortedByDescending { it.name.length }.firstOrNull {
        normalized.contains(it.name.lowercase(Locale("ru", "RU")).replace('ё', 'е'))
    }?.let { return it }

    // A named grocery chain can be a reliable category hint when the speech
    // recognizer misses the words "продукты" or "магазин".
    val mentionsGroceryStore = Regex(
        """\b(?:магнит[а-я]*|пят[её]рочк[а-я]*|перекрестк[а-я]*|лента|дикси|окей|командор[а-я]*|ярче)\b"""
    ).containsMatchIn(normalized)
    if (mentionsGroceryStore) {
        categories.firstOrNull {
            val name = it.name.lowercase(Locale("ru", "RU")).replace('ё', 'е')
            name.contains("продукт") || name.contains("еда") || name.contains("питани")
        }?.let { return it }
    }

    val ignored = setOf("добавь", "добавить", "расход", "потратил", "потратила", "купил",
        "купила", "оплатил", "оплатила", "рублей", "рубля", "рубль", "сегодня", "вчера", "позавчера")
    val heard = Regex("""[а-яa-z]{3,}""").findAll(normalized).map { it.value }
        .filterNot { it in ignored }.toList()
    if (heard.isEmpty()) return null

    return categories.mapNotNull { category ->
        val words = Regex("""[а-яa-z]{3,}""").findAll(
            category.name.lowercase(Locale("ru", "RU")).replace('ё', 'е')
        ).map { it.value }.toList()
        if (words.isEmpty()) return@mapNotNull null
        val matched = words.count { target ->
            heard.any { candidate -> editDistance(target, candidate) <= if (target.length >= 7) 2 else 1 }
        }
        val score = matched.toDouble() / words.size
        if (score >= 0.75) category to score else null
    }.maxByOrNull { it.second }?.first
}


internal object DateDigitsVisualTransformation : androidx.compose.ui.text.input.VisualTransformation {
    override fun filter(text: androidx.compose.ui.text.AnnotatedString): androidx.compose.ui.text.input.TransformedText {
        val digits = text.text.filter(Char::isDigit).take(8)
        val display = buildString {
            digits.forEachIndexed { index, char ->
                if (index == 2 || index == 4) append('.')
                append(char)
            }
        }
        val offsetMapping = object : androidx.compose.ui.text.input.OffsetMapping {
            override fun originalToTransformed(offset: Int): Int {
                val safe = offset.coerceIn(0, digits.length)
                return safe + (if (safe > 4) 2 else if (safe > 2) 1 else 0)
            }
            override fun transformedToOriginal(offset: Int): Int {
                val safe = offset.coerceIn(0, display.length)
                return (safe - (if (safe > 5) 2 else if (safe > 2) 1 else 0)).coerceIn(0, digits.length)
            }
        }
        return androidx.compose.ui.text.input.TransformedText(
            androidx.compose.ui.text.AnnotatedString(display),
            offsetMapping
        )
    }
}

internal fun formatDateDigits(input: String): String {
    val digits = input.filter(Char::isDigit).take(8)
    return buildString {
        digits.forEachIndexed { index, char ->
            if (index == 2 || index == 4) append('.')
            append(char)
        }
    }
}

internal fun voiceDateDigits(isoDate: String): String {
    val date = runCatching { LocalDate.parse(isoDate) }.getOrNull() ?: return ""
    return date.format(java.time.format.DateTimeFormatter.ofPattern("ddMMyyyy"))
}

internal fun parseUserDate(input: String): LocalDate? {
    val digits = input.filter(Char::isDigit)
    if (digits.length != 8) return null
    val day = digits.substring(0, 2).toIntOrNull() ?: return null
    val month = digits.substring(2, 4).toIntOrNull() ?: return null
    val year = digits.substring(4, 8).toIntOrNull() ?: return null
    return runCatching { LocalDate.of(year, month, day) }.getOrNull()
}


internal fun assistantSpeechText(message: String): String {
    val spokenDate = java.time.format.DateTimeFormatter.ofPattern("d MMMM yyyy 'года'", Locale("ru", "RU"))
    return Regex("""\b(\d{2})\.(\d{2})\.(\d{4})\b""").replace(message) { match ->
        val date = runCatching {
            LocalDate.of(match.groupValues[3].toInt(), match.groupValues[2].toInt(), match.groupValues[1].toInt())
        }.getOrNull()
        date?.format(spokenDate) ?: match.value
    }
}
