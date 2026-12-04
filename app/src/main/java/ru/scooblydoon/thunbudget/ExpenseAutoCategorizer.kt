package ru.scooblydoon.thunbudget

enum class CategorySuggestionSource { USER_RULE, BUILT_IN }
enum class CategorySuggestionConfidence { HIGH }

enum class UserCategoryRuleOrigin { MANUAL, HISTORY }

data class UserCategoryKeywordRule(
    val categoryName: String,
    val keywords: List<String>,
    val enabled: Boolean = true,
    val origin: UserCategoryRuleOrigin = UserCategoryRuleOrigin.MANUAL
)

data class AutoCategorySuggestion(
    val categoryName: String,
    val matchedKeyword: String,
    val source: CategorySuggestionSource,
    val confidence: CategorySuggestionConfidence = CategorySuggestionConfidence.HIGH
)

object ExpenseAutoCategorizer {
    private data class BuiltInRule(
        val key: String,
        val categoryLabels: List<String>,
        val keywords: List<String>
    )

    private val builtInRules = listOf(
        BuiltInRule(
            key = "products",
            categoryLabels = listOf("Продукты", "Продукты питания", "Еда", "Продовольствие"),
            keywords = listOf(
                "пятерочка", "pyaterochka", "магнит", "magnit", "разгуляйка", "русский разгуляйка",
                "империя", "imperiya", "дикси", "dixy",
                "лента", "lenta", "ашан", "auchan", "перекресток", "perekrestok",
                "чижик", "супермаркет", "продукты", "grocery", "supermarket"
            )
        ),
        BuiltInRule(
            key = "transport",
            categoryLabels = listOf("Транспорт", "Автомобиль", "Транспорт и авто"),
            keywords = listOf(
                "яндекс такси", "яндекс go", "yandex go", "yandex taxi", "uber", "газпромнефть", "автоуслуги", "местный транспорт",
                "такси", "автобус", "метро", "трамвай", "троллейбус",
                "азс", "заправка", "бензин", "топливо", "газпромнефть",
                "роснефть", "лукойл", "gazpromneft", "rosneft", "lukoil"
            )
        ),
        BuiltInRule(
            key = "housing",
            categoryLabels = listOf("Жильё и ЖКХ", "Жилье и ЖКХ", "ЖКХ", "Коммунальные услуги"),
            keywords = listOf(
                "жкх", "водоканал", "энергосбыт", "электроэнергия", "ук перспектива", "сибирская теплосбытовая", "ук жск", "гис жкх", "связь", "мобильная связь", "интернет",
                "электричество", "газоснабжение", "капремонт",
                "управляющая компания", "коммунальные услуги", "utilities"
            )
        ),
        BuiltInRule(
            key = "cafe_entertainment",
            categoryLabels = listOf("Кафе и развлечения", "Кафе", "Рестораны", "Развлечения"),
            keywords = listOf(
                "кафе", "ресторан", "кофейня", "столовая", "доставка еды", "кула бар", "kula bar", "перцы", "genatcvale", "торговый павильон", "фастфуд",
                "яндекс еда", "кинопоиск", "кинотеатр", "театр", "боулинг",
                "развлечения", "restaurant", "cafe", "coffee shop", "cinema"
            )
        ),
        BuiltInRule(
            key = "health",
            categoryLabels = listOf("Здоровье", "Медицина", "Аптеки"),
            keywords = listOf(
                "аптека", "фарма", "лекарство", "медси", "клиника",
                "поликлиника", "стоматология", "стоматолог", "медицинский центр",
                "pharmacy", "health", "medical"
            )
        ),
        BuiltInRule(
            key = "shopping",
            categoryLabels = listOf("Покупки", "Товары", "Одежда и покупки"),
            keywords = listOf(
                "wildberries", "wildberries ru", "озон", "ozon", "мегамаркет",
                "market yandex", "aliexpress", "dns", "мвидео", "эльдорадо",
                "детский мир", "магазин одежды", "shopping"
            )
        ),
        BuiltInRule(
            key = "savings",
            categoryLabels = listOf("Накопления", "Сбережения", "Резервные средства"),
            keywords = listOf(
                "накопительный счет", "пополнение вклада", "на вклад",
                "на накопления", "сбережения", "savings deposit"
            )
        )
    )

    fun suggest(
        description: String,
        availableCategories: Collection<String>,
        userRules: List<UserCategoryKeywordRule> = emptyList()
    ): AutoCategorySuggestion? {
        val normalizedDescription = normalize(description)
        if (normalizedDescription.isBlank()) return null
        val available = availableCategories.filter { it.isNotBlank() }

        val custom = userRules.asSequence()
            .filter { it.enabled && it.categoryName.isNotBlank() }
            .filter { rule -> available.any { it.equals(rule.categoryName, ignoreCase = true) } }
            .flatMap { rule ->
                rule.keywords.asSequence()
                    .filter { it.isNotBlank() }
                    .map { keyword -> rule to keyword }
            }
            .filter { (_, keyword) -> containsPhrase(normalizedDescription, normalize(keyword)) }
            .maxWithOrNull(
                compareBy<Pair<UserCategoryKeywordRule, String>> { (rule, _) ->
                    if (rule.origin == UserCategoryRuleOrigin.MANUAL) 1 else 0
                }.thenBy { (_, keyword) -> normalize(keyword).length }
            )

        if (custom != null) {
            return AutoCategorySuggestion(
                categoryName = available.first { it.equals(custom.first.categoryName, ignoreCase = true) },
                matchedKeyword = custom.second,
                source = CategorySuggestionSource.USER_RULE
            )
        }

        val bestBuiltIn = builtInRules.asSequence()
            .flatMap { rule ->
                rule.keywords.asSequence()
                    .filter { it.isNotBlank() }
                    .map { keyword -> rule to keyword }
            }
            .filter { (_, keyword) -> containsPhrase(normalizedDescription, normalize(keyword)) }
            .mapNotNull { (rule, keyword) ->
                val resolvedCategory = rule.categoryLabels.firstNotNullOfOrNull { label ->
                    available.firstOrNull { it.equals(label, ignoreCase = true) }
                } ?: return@mapNotNull null
                Triple(rule, keyword, resolvedCategory)
            }
            .maxByOrNull { (_, keyword, _) -> normalize(keyword).length }
            ?: return null

        return AutoCategorySuggestion(
            categoryName = bestBuiltIn.third,
            matchedKeyword = bestBuiltIn.second,
            source = CategorySuggestionSource.BUILT_IN
        )
    }

    private fun normalize(value: String): String =
        value.trim()
            .lowercase(java.util.Locale.ROOT)
            .replace('ё', 'е')
            .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
            .trim()
            .replace(Regex("\\s+"), " ")

    private fun containsPhrase(text: String, phrase: String): Boolean {
        if (phrase.isBlank()) return false
        return " $text ".contains(" $phrase ")
    }
}
