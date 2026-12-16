package ru.scooblydoon.thunbudget

import java.time.LocalDate
import java.time.YearMonth
import java.util.Locale

/**
 * First offline interpretation layer. It converts common Russian requests into
 * the same validated command contract used by a future remote model.
 */
object AssistantLocalParser {
    fun parse(
        phrase: String,
        availableCategories: List<String>,
        today: LocalDate = LocalDate.now(),
        availablePeriods: List<FlexiblePeriodDefinition> = emptyList(),
        memoryPeriodName: String? = null,
        userCategoryAliases: Map<String, String> = emptyMap()
    ): AssistantCommand? {
        val normalized = normalizeVoiceRecognitionText(phrase)
            .replace(Regex("""[!?.,;:]"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
        if (normalized.isBlank()) return null

        val category = resolveCategory(phrase, availableCategories, userCategoryAliases)?.name
        val mentionedPeriods = availablePeriods
            .sortedByDescending { it.name.length }
            .filter { period -> containsPeriodName(normalized, period.name) }
        val matchedPeriod = mentionedPeriods.firstOrNull()
        val hasExplicitDateScope = listOf(
            "сегодня", "вчера", "на этой неделе", "за неделю", "за последние",
            "в этом месяце", "за этот месяц", "за прошлый месяц", "в прошлом месяце",
            "за квартал", "в этом квартале", "за прошлый квартал",
            "за год", "в этом году", "за прошлый год", "между "
        ).any { normalized.contains(it) } || Regex("""\b\d{1,2}\.\d{1,2}\.\d{2,4}\b""").containsMatchIn(normalized)
        val contextFollowUp = matchedPeriod == null && !hasExplicitDateScope &&
            !memoryPeriodName.isNullOrBlank() &&
            (normalized.startsWith("а ") || normalized.startsWith("и ") ||
                normalized.startsWith("теперь") || normalized.startsWith("еще") ||
                normalized.startsWith("ещё") || normalized.startsWith("тогда") ||
                normalized.startsWith("покажи") || normalized.startsWith("построй") ||
                normalized.startsWith("сколько") || normalized.startsWith("доход"))
        val resolvedPeriod = matchedPeriod ?: if (contextFollowUp) {
            availablePeriods.firstOrNull { it.name.equals(memoryPeriodName, ignoreCase = true) }
        } else null
        val hasFlexibleScope = matchedPeriod != null || (contextFollowUp && resolvedPeriod != null)
        val customPeriodStart = resolvedPeriod?.start?.toString()
        val customPeriodEnd = resolvedPeriod?.end?.toString()

        val parsedDate = parseVoiceDate(phrase, today)
        val mentionsYesterday = Regex("""\b(вчера|за вчера)\b""").containsMatchIn(normalized)
        val mentionsToday = Regex("""\b(сегодня|за сегодня)\b""").containsMatchIn(normalized)
        val date = parsedDate ?: today

        val month = when {
            normalized.contains("прошлом месяце") || normalized.contains("за прошлый месяц") || normalized.contains("в предыдущем месяце") -> YearMonth.from(today).minusMonths(1)
            normalized.contains("в этом месяце") || normalized.contains("за этот месяц") || normalized.contains("за месяц") -> YearMonth.from(today)
            else -> null
        }
        val quarterStart = LocalDate.of(today.year, ((today.monthValue - 1) / 3) * 3 + 1, 1)
        val previousQuarterEnd = quarterStart.minusDays(1)
        val periodBounds = if (resolvedPeriod != null) {
            resolvedPeriod.start to resolvedPeriod.end
        } else when {
            normalized.contains("за прошлый год") || normalized.contains("в прошлом году") ->
                LocalDate.of(today.year - 1, 1, 1) to LocalDate.of(today.year - 1, 12, 31)
            normalized.contains("за год") || normalized.contains("в этом году") || normalized.contains("за текущий год") ->
                LocalDate.of(today.year, 1, 1) to today
            normalized.contains("за прошлый квартал") || normalized.contains("в прошлом квартале") ->
                previousQuarterEnd.minusMonths(2).withDayOfMonth(1) to previousQuarterEnd
            normalized.contains("за квартал") || normalized.contains("в этом квартале") ->
                quarterStart to today
            month != null -> month.atDay(1) to (if (month == YearMonth.from(today)) today else month.atEndOfMonth())
            parsedDate != null -> date to date
            normalized.contains("за последние 30 дней") -> today.minusDays(29) to today
            normalized.contains("за последние 14 дней") || normalized.contains("за две недели") || normalized.contains("за 2 недели") -> today.minusDays(13) to today
            normalized.contains("за прошлую неделю") || normalized.contains("на прошлой неделе") -> today.with(java.time.DayOfWeek.MONDAY).minusDays(7) to today.with(java.time.DayOfWeek.MONDAY).minusDays(1)
            normalized.contains("за неделю") || normalized.contains("за последние 7 дней") || normalized.contains("на этой неделе") -> today.minusDays(6) to today
            else -> null
        }
        val periodStart = periodBounds?.first?.toString()
        val periodEnd = periodBounds?.second?.toString()

        val mentionsChart = listOf("график", "диаграмм", "построй график", "покажи график").any { normalized.contains(it) }

        val mentionsFlexiblePeriods = hasFlexibleScope ||
            listOf("свободн", "гибк", "произвольн", "пользовательск").any { normalized.contains(it) }
        val asksPeriodList = listOf(
            "список свободных периодов", "список периодов", "какие свободные периоды",
            "какие периоды созданы", "покажи свободные периоды", "перечисли периоды",
            "мои периоды", "все периоды"
        ).any { normalized.contains(it) } &&
            !listOf("отчет", "отчёт", "график", "доход", "расход", "сравни").any { normalized.contains(it) }

        if (asksPeriodList) {
            return command(
                AssistantIntent.QUERY_FLEXIBLE_PERIOD_LIST,
                confidence = 0.96
            )
        }

        if (mentionsFlexiblePeriods) {
            val asksCompare = listOf("сравни", "сравнение", "по сравнению", "разница между").any { normalized.contains(it) }
            val asksIncome = listOf("доход", "поступлен", "заработ").any { normalized.contains(it) } &&
                !listOf("добавь", "добавить", "запиши", "внеси", "получил", "получила", "мне перевели").any { normalized.contains(it) }
            val asksNamedCategory = category != null && listOf("сколько", "потрат", "расход", "ушло", "затрат").any { normalized.contains(it) }
            val asksSpending = listOf("сколько потратил", "сколько потратила", "расходы", "потрачено", "сколько ушло").any { normalized.contains(it) }
            if (contextFollowUp && category != null &&
                !listOf("график", "диаграм", "доход", "сравни", "отчет", "отчёт").any { normalized.contains(it) }) {
                return command(
                    AssistantIntent.QUERY_CATEGORY_SPENDING,
                    category = category,
                    periodStart = customPeriodStart,
                    periodEnd = customPeriodEnd,
                    periodName = resolvedPeriod?.name,
                    confidence = 0.91
                )
            }
            if (asksNamedCategory) {
                return command(
                    AssistantIntent.QUERY_CATEGORY_SPENDING,
                    category = category,
                    periodStart = customPeriodStart ?: periodBounds?.first?.toString(),
                    periodEnd = customPeriodEnd ?: periodBounds?.second?.toString(),
                    periodName = resolvedPeriod?.name,
                    confidence = 0.94
                )
            }
            if (asksCompare) {
                val comparePeriod = mentionedPeriods.firstOrNull { it.id != resolvedPeriod?.id }
                return command(
                    AssistantIntent.QUERY_FLEXIBLE_PERIOD_COMPARE,
                    periodStart = customPeriodStart,
                    periodEnd = customPeriodEnd,
                    periodName = resolvedPeriod?.name,
                    comparePeriodName = comparePeriod?.name,
                    confidence = 0.93
                )
            }
            if (mentionsChart) {
                return command(
                    AssistantIntent.QUERY_FLEXIBLE_PERIOD_CHART,
                    periodStart = customPeriodStart,
                    periodEnd = customPeriodEnd,
                    periodName = resolvedPeriod?.name,
                    confidence = 0.94
                )
            }
            if (asksIncome) {
                return command(
                    AssistantIntent.QUERY_FLEXIBLE_PERIOD_INCOME,
                    periodStart = customPeriodStart,
                    periodEnd = customPeriodEnd,
                    periodName = resolvedPeriod?.name,
                    confidence = 0.95
                )
            }
            if (asksSpending) {
                return command(
                    AssistantIntent.QUERY_SPENDING,
                    periodStart = customPeriodStart,
                    periodEnd = customPeriodEnd,
                    periodName = resolvedPeriod?.name,
                    confidence = 0.94
                )
            }
            return command(
                AssistantIntent.QUERY_FLEXIBLE_PERIOD_REPORT,
                periodStart = customPeriodStart,
                periodEnd = customPeriodEnd,
                periodName = resolvedPeriod?.name,
                confidence = 0.91
            )
        }

        if (contextFollowUp && resolvedPeriod != null && category != null &&
            !listOf("график", "диаграм", "доход", "сравни", "отчет", "отчёт").any { normalized.contains(it) }) {
            return command(
                AssistantIntent.QUERY_CATEGORY_SPENDING,
                category = category,
                periodStart = customPeriodStart,
                periodEnd = customPeriodEnd,
                periodName = resolvedPeriod.name,
                confidence = 0.91
            )
        }

        if (listOf("что я могу сказать", "какие команды", "помощь", "справка").any { normalized == it }) {
            return command(AssistantIntent.UNKNOWN, confidence = 0.9)
        }
        if (listOf("самая частая категория", "самая частая категория затрат", "чаще всего трачу", "самая популярная категория", "где чаще всего расходы", "больше всего операций по категории", "категория с наибольшим числом операций").any { normalized.contains(it) }) {
            return command(AssistantIntent.QUERY_TOP_CATEGORY_FREQUENCY, periodStart = periodStart, periodEnd = periodEnd, confidence = 0.94)
        }
        if (listOf("самое частое название", "самое частое название затрат", "название расхода встречается чаще всего", "название встречается чаще всего", "чаще всего покупаю", "частая покупка", "самая частая покупка", "какое название чаще").any { normalized.contains(it) }) {
            return command(AssistantIntent.QUERY_TOP_TITLE_FREQUENCY, periodStart = periodStart, periodEnd = periodEnd, confidence = 0.94)
        }
        if (listOf(
                "какая категория съедает больше всего денег", "на какую категорию больше всего потратил",
                "куда уходит больше всего денег", "куда больше всего уходят деньги",
                "какая категория самая дорогая", "самая затратная категория",
                "где больше всего расходов по сумме", "в какой категории больше всего потрачено",
                "какая статья расходов самая большая"
            ).any { normalized.contains(it) }) {
            return command(AssistantIntent.QUERY_TOP_SPENDING_CATEGORY, periodStart = periodStart, periodEnd = periodEnd, confidence = 0.96)
        }
        if (listOf(
                "в какой день больше всего трат", "в какой день было больше всего трат",
                "какой день самый затратный", "самый затратный день", "день с наибольшими расходами",
                "когда я больше всего потратил", "в какой день я потратил больше всего",
                "в какой день потратил больше всего", "какого дня самые большие расходы",
                "в какой день недели больше всего расходов", "самый дорогой день"
            ).any { normalized.contains(it) }) {
            return command(AssistantIntent.QUERY_TOP_SPENDING_DAY, periodStart = periodStart, periodEnd = periodEnd, confidence = 0.96)
        }
        if (listOf(
                "на чем сэкономить", "на чем можно сэкономить", "что урезать", "где урезать расходы",
                "какие траты сократить", "какие расходы сократить", "как дотянуть до зарплаты",
                "как хватило денег до зарплаты", "хватит ли денег до зарплаты", "как распределить остаток до зарплаты",
                "дай рекомендации по экономии", "дай совет по расходам", "как сократить расходы",
                "где сократить траты", "что можно урезать чтобы хватило", "как прожить до зарплаты", "где я слишком много трачу", "что можно временно не покупать", "на чем можно урезать бюджет"
            ).any { normalized.contains(it) }) {
            return command(AssistantIntent.QUERY_SAVING_RECOMMENDATIONS, periodStart = periodStart, periodEnd = periodEnd, confidence = 0.96)
        }
        if (listOf("самый большой расход", "наибольший расход", "максимальный расход", "самая крупная трата", "самая большая покупка").any { normalized.contains(it) }) {
            return command(AssistantIntent.QUERY_MAX_EXPENSE, category = category, periodStart = periodStart, periodEnd = periodEnd, confidence = 0.94)
        }
        if (listOf("самый маленький расход", "наименьший расход", "минимальный расход", "самая маленькая трата").any { normalized.contains(it) }) {
            return command(AssistantIntent.QUERY_MIN_EXPENSE, category = category, periodStart = periodStart, periodEnd = periodEnd, confidence = 0.94)
        }
        if (listOf("средний расход", "средние расходы", "в среднем трачу", "средняя трата").any { normalized.contains(it) }) {
            return command(AssistantIntent.QUERY_AVERAGE_SPENDING, category = category, periodStart = periodStart, periodEnd = periodEnd, confidence = 0.94)
        }
        if (mentionsChart) {
            return command(AssistantIntent.QUERY_CHART, category = category, periodStart = periodStart, periodEnd = periodEnd, confidence = 0.92)
        }

        if (listOf("удали последний расход", "удалить последний расход", "удали последнюю операцию", "удалить последнюю операцию", "отмени последнюю операцию").any { normalized.contains(it) }) {
            return command(
                AssistantIntent.DELETE_EXPENSE,
                target = "last_expense",
                confidence = 0.9
            )
        }

        val updatesIncome = listOf(
            "измени доход", "изменить доход", "поменяй доход", "поменять доход",
            "исправь доход", "отредактируй доход", "измени поступление", "изменить поступление"
        ).any { normalized.contains(it) }
        if (updatesIncome) {
            val replacementAmount = parseSpokenAmount(phrase)
            return command(
                AssistantIntent.UPDATE_INCOME,
                amount = replacementAmount,
                target = "current_period_income",
                confidence = if (replacementAmount != null) 0.9 else 0.72,
                missingFields = if (replacementAmount == null) listOf("новая сумма дохода") else emptyList()
            )
        }

        if (listOf("измени последний расход", "изменить последний расход", "поменяй последний расход", "исправь последний расход", "измени последнюю операцию").any { normalized.contains(it) }) {
            val replacementAmount = parseSpokenAmount(phrase)
            return command(
                AssistantIntent.UPDATE_EXPENSE,
                amount = replacementAmount,
                target = "last_expense",
                confidence = if (replacementAmount != null) 0.9 else 0.72,
                missingFields = if (replacementAmount == null) listOf("новая сумма") else emptyList()
            )
        }

        if (listOf("сколько осталось", "остаток", "доступно в бюджете", "до зарплаты").any { normalized.contains(it) }) {
            return command(AssistantIntent.QUERY_REMAINING, confidence = 0.92)
        }

        if (listOf("превыш", "превыс", "перерасход", "где вышел за бюджет", "какие категории выше бюджета")
                .any { normalized.contains(it) }) {
            return command(AssistantIntent.QUERY_OVERSPENDING, periodStart = periodStart, periodEnd = periodEnd, confidence = 0.9)
        }

        if (listOf("если буду тратить", "если тратить", "в день", "прогноз", "сколько останется к").any { normalized.contains(it) }) {
            val dailyAmount = parseSpokenAmount(phrase)
            return command(
                AssistantIntent.FORECAST,
                amount = dailyAmount,
                periodStart = periodStart,
                periodEnd = periodEnd,
                confidence = if (dailyAmount != null) 0.88 else 0.72,
                missingFields = if (dailyAmount == null) listOf("сумма расходов в день") else emptyList()
            )
        }

        if (category != null && listOf("сколько потратил", "сколько я потратил", "сколько потратила", "сколько я потратила", "сколько ушло", "сколько денег ушло", "расходы", "потрачено").any { normalized.contains(it) }) {
            return command(
                AssistantIntent.QUERY_CATEGORY_SPENDING,
                category = category,
                periodStart = periodStart,
                periodEnd = periodEnd,
                confidence = 0.9
            )
        }

        if (listOf("сколько потратил", "сколько я потратил", "сколько потратила", "сколько я потратила", "сколько ушло", "сколько денег ушло", "общие расходы", "сумма расходов", "потрачено", "покажи расходы", "все расходы", "расходы за").any { normalized.contains(it) }) {
            return command(
                AssistantIntent.QUERY_SPENDING,
                periodStart = periodStart,
                periodEnd = periodEnd,
                confidence = 0.88
            )
        }

        val isIncome = listOf("доход", "зарплата", "получил", "получила", "поступление", "зачислили", "мне перевели")
            .any { normalized.contains(it) }
        val amount = parseSpokenAmount(phrase)

        if (isIncome && listOf("добавь", "добавить", "запиши", "внеси", "получил", "получила", "мне перевели").any { normalized.contains(it) }) {
            return command(
                AssistantIntent.ADD_INCOME,
                amount = amount,
                title = "Голосовой доход",
                date = date.toString(),
                confidence = if (amount != null) 0.9 else 0.7,
                missingFields = if (amount == null) listOf("сумма дохода") else emptyList()
            )
        }

        val hasExpenseVerb = listOf("добавь", "добавить", "запиши", "записать", "потратил", "потратила", "расход", "внеси", "внести", "купил", "купила", "оплатил", "оплатила")
            .any { normalized.contains(it) }
        // Offline speech recognition can omit the command verb entirely while retaining
        // the amount and category (e.g. "500 руб продукты 17 ноября"). Treat that
        // unambiguous amount + known category combination as an expense request.
        val hasRecognizedExpensePayload = amount != null && category != null && !isIncome
        if (hasExpenseVerb || hasRecognizedExpensePayload) {
            return command(
                AssistantIntent.ADD_EXPENSE,
                amount = amount,
                category = category,
                title = extractExpenseTitle(phrase, category),
                date = date.toString(),
                confidence = if (amount != null && category != null) 0.92 else 0.72,
                missingFields = buildList {
                    if (amount == null) add("сумма расхода")
                    if (category == null) add("категория")
                }
            )
        }

        return null
    }

    private fun resolveCategory(
        phrase: String,
        availableCategories: List<String>,
        userAliases: Map<String, String>
    ): BudgetCategory? {
        val categories = availableCategories.map { BudgetCategory(it, 0.0) }
        findVoiceCategory(phrase, categories)?.let { return it }
        AssistantRecognitionDictionary.resolveCategory(phrase, availableCategories, userAliases)?.let {
            return BudgetCategory(it, 0.0)
        }
        val normalized = phrase.lowercase(Locale("ru", "RU")).replace('ё', 'е')
        val aliases = mapOf(
            "транспорт" to listOf("такси", "автобус", "метро", "проезд", "бензин", "заправка", "парковка", "электричка"),
            "продукт" to listOf("еда", "магазин", "супермаркет", "пятерочка", "магнит", "перекресток"),
            "кафе" to listOf("ресторан", "кофе", "доставка еды", "фастфуд", "столовая"),
            "жиль" to listOf("коммуналка", "жкх", "аренда", "ипотека", "квартплата", "свет", "вода"),
            "здоров" to listOf("аптека", "лекарства", "врач", "поликлиника", "анализы"),
            "покуп" to listOf("одежда", "обувь", "маркетплейс", "озон", "вайлдберриз")
        )
        return categories.firstOrNull { category ->
            val name = category.name.lowercase(Locale("ru", "RU")).replace('ё', 'е')
            aliases.any { (categoryStem, words) ->
                name.contains(categoryStem) && words.any { alias ->
                    Regex("""(?<![а-яa-z])${Regex.escape(alias)}(?![а-яa-z])""").containsMatchIn(normalized)
                }
            }
        }
    }

    private fun containsPeriodName(normalizedPhrase: String, periodName: String): Boolean {
        val normalizedName = periodName.lowercase(Locale("ru", "RU"))
            .replace('ё', 'е')
            .replace(Regex("""\s+"""), " ")
            .trim()
        if (normalizedName.isBlank()) return false
        val pattern = Regex("""(?<![а-яa-z0-9])${Regex.escape(normalizedName)}(?![а-яa-z0-9])""")
        return pattern.containsMatchIn(normalizedPhrase)
    }

    private fun extractExpenseTitle(phrase: String, category: String?): String =
        if (category.isNullOrBlank()) "Расход" else extractVoiceExpenseTitle(phrase, category)
    private fun command(
        intent: AssistantIntent,
        amount: Double? = null,
        category: String? = null,
        title: String? = null,
        date: String? = null,
        periodStart: String? = null,
        periodEnd: String? = null,
        target: String? = null,
        periodName: String? = null,
        comparePeriodName: String? = null,
        confidence: Double,
        missingFields: List<String> = emptyList()
    ) = AssistantCommand(
        intent = intent,
        amount = amount,
        category = category,
        title = title,
        date = date,
        periodStart = periodStart,
        periodEnd = periodEnd,
        target = target,
        periodName = periodName,
        comparePeriodName = comparePeriodName,
        confidence = confidence,
        missingFields = missingFields
    )
}
