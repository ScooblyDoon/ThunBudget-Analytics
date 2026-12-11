package ru.scooblydoon.thunbudget

/**
 * Recognize explicit and common Russian bank names when a Sber push places
 * only the signed amount and counterparty on the first line.
 */
internal fun containsKnownBankCounterpartyCue(value: String): Boolean =
    Regex(
        """(?iu)(?:банк|bank|\bвтб\b|тинькофф|т[\s‐‑‒–—-]?банк|альфа|сбер|газпром|райффайзен|совком|промсвязь|россельхоз|псб|мтс|озон|почта|росбанк|ак\s*барс|урабр|зенит|уралсиб|уральсиб|мкб|московский\s+кредитный|модульбанк|точка|делобанк|дом\s*рф|синара|бспб|bspb|банк\s+санкт[\s-]*петербург|bank\s+saint[\s-]*petersburg|ренессанс|rencredit|crediteuropa|credit\s+europa|cifra|цифра|хоум\s*кредит|home\s*credit|homecredit|хоум\s*банк|home\s*bank|homebank|летобанк|letobank|авангард|бкс|юникредит|ренессанс|хлынов|кубань\s+кредит|открытие|свой\s+банк)"""
    ).containsMatchIn(normalizeBankNotificationWhitespace(value))

/**
 * Limits verbose capture diagnostics to recognizable bank apps and financial
 * candidates. The package name is checked as well as the localized app label,
 * because Android OEMs and banking releases may use different labels.
 */
internal fun isLikelyBankNotificationSource(packageName: String, applicationLabel: String?): Boolean {
    val source = (packageName + " " + applicationLabel.orEmpty()).lowercase()
    val markers = listOf(
        "sber", "sbrf", "сбер", "tinkoff", "тинькофф", "t-bank", "т-банк",
        "alfa", "альфа", "vtb", "втб", "gazprom", "газпром", "raiffeisen", "райффайзен", "uralsib", "уралсиб", "psb", "псб", "sovcom", "совком", "ozon", "озон", "mts", "мтс", "pochta", "почта", "rshb", "россельхоз", "mkb", "мкб", "tochka", "точка", "module", "модульбанк", "delobank", "делобанк", "domrf", "дом рф", "sinara", "синара", "homecredit", "home credit", "хоум кредит", "homebank", "home bank", "хоумбанк", "хоум банк", "letobank", "летобанк", "zhuck.webapp", "ru.zhuck", "akbars", "crediteuropa", "cz.bsc.rc", "bspb", "bankffin", "mcbankrus", "ru.yoo.money", "yoo", "юmoney", "юмани", "ru.mw", "qiwi", "киви", "ru.lewis.dbo", "lewis", "ru.cupis.wallet", "cupis", "цупис", "bank", "банк"
    )
    return markers.any(source::contains)
}

/**
 * Package-specific policy boundary for bank notifications.
 *
 * Adapters normalize the notification payload before the shared transaction
 * parser classifies direction, amount, merchant and category. This keeps
 * source-specific quirks out of the common financial parsing rules.
 */
internal interface BankNotificationSourceAdapter {
    val deduplicationNamespace: String

    fun supports(packageName: String): Boolean

    fun prepare(input: TBankNotificationParser.Input): TBankNotificationParser.Input

    fun accepts(
        operationType: TBankNotificationParser.OperationType,
        amountKopecks: Long?
    ): Boolean
}

/** Existing T-Bank format retains its historical parsing and dedupe behavior. */
internal object TBankNotificationSourceAdapter : BankNotificationSourceAdapter {
    override val deduplicationNamespace: String = "tbank"

    override fun supports(packageName: String): Boolean =
        packageName == TBankNotificationParser.T_BANK_PACKAGE

    override fun prepare(input: TBankNotificationParser.Input): TBankNotificationParser.Input =
        input

    override fun accepts(
        operationType: TBankNotificationParser.OperationType,
        amountKopecks: Long?
    ): Boolean = true
}

/**
 * Sber's outgoing interbank push may show only a signed amount and counterparty:
 * "− 4 ₽ Т-Банк" followed by a card-balance line. The generic parser correctly
 * refuses to infer direction from a bare negative amount, so this adapter adds
 * an explicit outgoing-transfer marker only when a named bank/payee is present.
 */
internal object SberBankNotificationSourceAdapter : BankNotificationSourceAdapter {
    override val deduplicationNamespace: String = "bank"

    override fun supports(packageName: String): Boolean {
        val normalized = packageName.trim().lowercase()
        return normalized.contains("sber") || normalized.contains("sbrf")
    }

    fun supportsApplicationLabel(label: String?): Boolean {
        val normalized = label.orEmpty().lowercase()
        return normalized.contains("сбер") || normalized.contains("sber")
    }

    override fun prepare(input: TBankNotificationParser.Input): TBankNotificationParser.Input {
        val raw = listOfNotNull(input.title, input.text, input.bigText)
            .filter { it.isNotBlank() }
            .joinToString("\n")
            .let(::normalizeBankNotificationWhitespace)

        // Sber's published friendly notification style includes the exact phrase
        // "Перевели деньги со скоростью света" for a completed outgoing transfer.
        // Keep this interpretation source-specific; do not generalize it to other apps.
        val hasFriendlyOutgoingTransferPhrase = Regex(
            """(?iu)\bперевели\s+деньги\s+со\s+скоростью\s+света\b"""
        ).containsMatchIn(raw)
        if (hasFriendlyOutgoingTransferPhrase) {
            val title = listOf("Исходящий перевод", input.title?.trim()?.takeIf(String::isNotBlank))
                .filterNotNull()
                .joinToString("\n")
            return input.copy(title = title)
        }

        // Sber's Cat and Anime styles use salary wording without the usual
        // "зачисление/поступление" terms. Restrict this mapping to Sber so a
        // generic app cannot turn a motivational message into a financial income.
        val hasFriendlySalaryPhrase = Regex(
            """(?iu)(?:зарплата\s+на\s+твои\s+хотелки|зарплата\s*[,!:—-]?\s*пусть\s+хватит\s+на\s+вс[её]|твоя\s+награда\s+за\s+труд)"""
        ).containsMatchIn(raw)
        if (hasFriendlySalaryPhrase) {
            val title = listOf("Зачисление зарплаты", input.title?.trim()?.takeIf(String::isNotBlank))
                .filterNotNull()
                .joinToString("\n")
            return input.copy(title = title)
        }

        val hasSignedNegativeAmount = Regex(
            """(?iu)(?:^|[\s:])[-−–—]\s*\d[\d\s\u00A0]*(?:[.,]\d{1,2})?\s*(?:₽|руб(?:\.|лей|ля)?|RUB)"""
        ).containsMatchIn(raw)
        // Sber's counterparty is not always T-Bank/Tinkoff. Some pushes use
        // a bank brand directly after the signed amount, e.g. "− 3 ₽ Альфа-Банк".
        // Recognize a bank marker on that same amount line instead of maintaining
        // a brittle allowlist of every Russian bank brand.
        val signedAmountCounterparty = Regex(
            """(?imu)^[\t \u00A0]*[-−–—][\t \u00A0]*\d[\d\t \u00A0]*(?:[.,]\d{1,2})?[\t \u00A0]*(?:₽|руб(?:\.|лей|ля)?|RUB)[\t \u00A0]+([^\r\n]{2,64})[\t ]*$"""
        ).find(raw)?.groupValues?.getOrNull(1)?.trim()
        val hasBankBrandAfterSignedAmount = signedAmountCounterparty
            ?.let(::containsKnownBankCounterpartyCue) == true
        val hasNamedCounterparty =
            hasBankBrandAfterSignedAmount ||
                Regex(
                    """(?iu)(?:т[\s‐‑‒–—-]?банк|тинькофф|перевод|получател|кому\s*:)"""
                ).containsMatchIn(raw)
        val alreadyHasDirection = Regex(
            """(?iu)(?:исходящ[а-яё]*\s+перевод|перевод\s+с\s+карт)"""
        ).containsMatchIn(raw)

        if (!hasSignedNegativeAmount || !hasNamedCounterparty || alreadyHasDirection) {
            return input
        }

        val title = listOf("Исходящий перевод", input.title?.trim()?.takeIf(String::isNotBlank))
            .filterNotNull()
            .joinToString("\n")
        return input.copy(title = title)
    }

    @Suppress("UNUSED_PARAMETER")
    override fun accepts(
        operationType: TBankNotificationParser.OperationType,
        amountKopecks: Long?
    ): Boolean =
        operationType != TBankNotificationParser.OperationType.UNKNOWN &&
            operationType != TBankNotificationParser.OperationType.BALANCE_NOTICE
}

/**
 * Conservative fallback for other payment/banking apps.
 * A clearly classified operation is retained even when its amount is absent
 * or ambiguous, so the review queue can ask the user to correct it manually.
 * Unknown messages and pure balance notices are still excluded.
 */
internal object GenericBankNotificationSourceAdapter : BankNotificationSourceAdapter {
    override val deduplicationNamespace: String = "bank"

    override fun supports(packageName: String): Boolean =
        packageName.isNotBlank() && packageName != TBankNotificationParser.T_BANK_PACKAGE

    override fun prepare(input: TBankNotificationParser.Input): TBankNotificationParser.Input =
        input

    @Suppress("UNUSED_PARAMETER")
    override fun accepts(
        operationType: TBankNotificationParser.OperationType,
        amountKopecks: Long?
    ): Boolean =
        operationType != TBankNotificationParser.OperationType.UNKNOWN &&
            operationType != TBankNotificationParser.OperationType.BALANCE_NOTICE
}

/** Ordered registry: exact vendor adapters first, conservative generic fallback last. */
internal object BankNotificationSourceAdapterRegistry {
    private val adapters: List<BankNotificationSourceAdapter> = listOf(
        TBankNotificationSourceAdapter,
        SberBankNotificationSourceAdapter,
        GenericBankNotificationSourceAdapter
    )

    fun resolve(
        packageName: String,
        sourceApplicationLabel: String? = null
    ): BankNotificationSourceAdapter? {
        adapters.firstOrNull { it === TBankNotificationSourceAdapter && it.supports(packageName) }
            ?.let { return it }
        if (
            SberBankNotificationSourceAdapter.supports(packageName) ||
            SberBankNotificationSourceAdapter.supportsApplicationLabel(sourceApplicationLabel)
        ) return SberBankNotificationSourceAdapter
        return GenericBankNotificationSourceAdapter.takeIf { it.supports(packageName) }
    }
}
