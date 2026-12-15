package ru.scooblydoon.thunbudget

import java.text.Normalizer
import java.util.Locale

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
/**
 * Positive identification of banking applications. Notification body text is
 * never used to decide whether an app is a bank: ordinary mail, browser,
 * marketplace and advertising notifications must be rejected before parsing.
 *
 * Known package/brand markers cover common Russian bank apps. The explicit
 * "bank/банк" token fallback admits new or less common banking apps without
 * treating words such as "Почта", "Ozon" or "МТС" alone as bank identity.
 */
internal object BankNotificationApplicationRegistry {
    private val knownPackageMarkers = listOf(
        "sber", "sbrf", "tinkoff", "tbank", "t-bank", "vtb", "alfa", "alfabank", "alfa-bank",
        "gazprombank", "raiffeisen", "uralsib", "psbank", "psb", "sovcombank", "sovcom",
        "rshb", "rosselhoz", "mkb", "modulebank", "delobank", "domrf", "sinara", "bspb",
        "bankffin", "mcbankrus", "akbars", "crediteuropa", "rencredit", "homecredit",
        "letobank", "avangard", "zenit", "unicredit", "pochtabank", "mtsbank",
        "ozonbank", "ozon.fintech", "ozon.finance", "kubankredit", "ubrir", "zhuck.webapp", "cz.bsc.rc",
        "otkritie", "openbank", "ru.tochka", "hlynov", "russtandard", "rncbbank",
        "novikom", "lockobank", "centroinvest", "primsoc", "tavrichesky", "banksoyuz"
    )

    // Additional confirmed Android package IDs from the NSPK C2B member
    // directory. Several regional banks publish under a platform/vendor package
    // that does not contain "bank" and may have a short app label.
    private val knownPackageNames = setOf(
        "ru.mts.money",                         // МТС Банк
        "ru.artsofte.russiafl",                 // АБ Россия
        "ru.sngb.dbo.client.android",           // Сургутнефтегазбанк
        "ru.nbd.android",                       // НБД Банк
        "ru.sbi.android",                       // Эс-Би-Ай Банк
        "ru.ucb.android",                       // ЮниКредит Банк
        "ru.rosbank.android",                   // Росбанк
        "com.openwaygroup.ic.panda.poidem",     // Банк Пойдём
        "com.bifit.rncbbeta",                   // РНКБ
        "com.bssys.vbrrretail",                 // ВБРР
        "com.bssys.roscapretail",               // Банк ДОМ.РФ
        "com.bifit.pmobile.isbank",             // Ишбанк
        "ru.ilb.bbmobile",                      // Быстробанк
        "com.bpc.crossplatform_trading.bpc_trading", // Севергазбанк
        "com.mob.android",                      // Мособлбанк
        "ru.krk.ubsmobile"                      // Крокус-Банк
    )

    // Banking-app platforms used by multiple Russian banks. These are package
    // namespaces, not message-text heuristics; ordinary mail/retail apps do not
    // share them. Their presence is corroborated by the NSPK participant directory.
    private val knownBankingPlatformPrefixes = listOf(
        "ru.ftc.faktura.",
        "com.bifit.",
        "com.bssys.",
        "com.isimplelab.ibank.",
        "com.isimplelab.ionic.",
        "com.intervale.packages"
    )

    private val knownLabelMarkers = listOf(
        "сбер", "sber", "тинькофф", "tinkoff", "т-банк", "т банк", "t-bank", "t bank",
        "втб", "vtb", "альфа", "alfa", "газпромбанк", "gazprombank", "райффайзен",
        "raiffeisen", "уралсиб", "uralsib", "совкомбанк", "совком", "псб",
        "россельхозбанк", "россельхоз", "московский кредитный банк", "мкб", "модульбанк",
        "делобанк", "дом.рф", "дом рф", "синара", "бспб", "банк санкт-петербург",
        "кредит европа", "credit europa", "crediteuropa", "ренессанс кредит", "rencredit",
        "home credit", "хоум кредит", "летобанк", "лето банк", "авангард", "зенит",
        "юникредит", "ак барс", "банк точка", "точка банк", "почта банк", "мтс банк",
        "озон банк", "кубань кредит", "банк россия", "открытие", "свой банк", "хлынов",
        "русский стандарт", "рнкб", "новикомбанк", "локобанк", "центр-инвест",
        "примсоцбанк", "таврический"
    )

    private val explicitBankToken = Regex(
        """(?iu)(?:^|[^\p{L}\p{N}])(?:банк|bank|banking)(?:$|[^\p{L}\p{N}])"""
    )

    fun isBankApplication(packageName: String, applicationLabel: String? = null): Boolean {
        val normalizedPackage = normalize(packageName)
        if (normalizedPackage.isBlank()) return false
        if (normalizedPackage in knownPackageNames) return true
        if (knownBankingPlatformPrefixes.any(normalizedPackage::startsWith)) return true
        if (knownPackageMarkers.any(normalizedPackage::contains)) return true
        // Covers packages such as com.vendor.unknownbank and
        // com.vendor.mobilebanking, but not ordinary mail/retail app IDs.
        val packageSegments = normalizedPackage.split(Regex("""[^a-z0-9а-я]+"""))
        if (
            packageSegments.any {
                it == "bank" || it.startsWith("bank") || it.endsWith("bank") || it.contains("banking")
            }
        ) return true

        val normalizedLabel = normalize(applicationLabel.orEmpty())
        if (normalizedLabel.isBlank()) return false
        if (knownLabelMarkers.any(normalizedLabel::contains)) return true
        return explicitBankToken.containsMatchIn(normalizedLabel)
    }

    private fun normalize(value: String): String =
        Normalizer.normalize(
            value.lowercase(Locale.ROOT).replace('ё', 'е'),
            Normalizer.Form.NFKC
        ).replace(Regex("""\s+"""), " ").trim()
}

/**
 * Limits verbose capture diagnostics to verified bank apps. This is deliberately
 * separate from message parsing: a financial-looking message from a mail or
 * advertising app is not a banking source.
 */
internal fun isLikelyBankNotificationSource(packageName: String, applicationLabel: String?): Boolean =
    BankNotificationApplicationRegistry.isBankApplication(packageName, applicationLabel)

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

    override fun accepts(
        operationType: TBankNotificationParser.OperationType,
        amountKopecks: Long?
    ): Boolean =
        operationType != TBankNotificationParser.OperationType.UNKNOWN && amountKopecks != null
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
        BankNotificationApplicationRegistry.isBankApplication(packageName) &&
            packageName != TBankNotificationParser.T_BANK_PACKAGE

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
    fun resolve(
        packageName: String,
        sourceApplicationLabel: String? = null
    ): BankNotificationSourceAdapter? {
        if (!BankNotificationApplicationRegistry.isBankApplication(packageName, sourceApplicationLabel)) {
            return null
        }
        if (TBankNotificationSourceAdapter.supports(packageName)) return TBankNotificationSourceAdapter
        if (
            SberBankNotificationSourceAdapter.supports(packageName) ||
            SberBankNotificationSourceAdapter.supportsApplicationLabel(sourceApplicationLabel)
        ) return SberBankNotificationSourceAdapter
        return GenericBankNotificationSourceAdapter
    }
}
