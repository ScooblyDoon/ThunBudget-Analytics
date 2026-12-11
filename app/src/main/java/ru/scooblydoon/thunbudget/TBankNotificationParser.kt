package ru.scooblydoon.thunbudget

import java.math.BigDecimal
import java.math.RoundingMode
import java.text.Normalizer
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.Locale

/**
 * Pure Kotlin parser for locally received T-Bank notification payloads.
 * It only creates review candidates; it never writes to the financial ledger.
 */
object TBankNotificationParser {
    const val T_BANK_PACKAGE = "com.idamob.tinkoff.android"

    enum class OperationType {
        PURCHASE, TRANSFER_OUT, TRANSFER_IN, OWN_ACCOUNT_TRANSFER,
        CASH_WITHDRAWAL, CASH_DEPOSIT, REFUND, REVERSAL, CASHBACK,
        SUBSCRIPTION, BALANCE_NOTICE, UNKNOWN
    }

    enum class Flow { EXPENSE, INCOME, INTERNAL, NONE, REVIEW }

    @Volatile
    private var merchantCatalog: List<OfflineMerchantCatalog.Entry> = OfflineMerchantCatalog.bundledEntries

    /** Installs the versioned app asset after the notification service starts. */
    internal fun installMerchantCatalog(entries: List<OfflineMerchantCatalog.Entry>) {
        if (entries.isNotEmpty()) merchantCatalog = entries
    }

    enum class ReviewReason {
        AMBIGUOUS_DIRECTION, AMBIGUOUS_OPERATION, AMBIGUOUS_AMOUNT,
        POSSIBLE_OWN_ACCOUNT_TRANSFER, REFUND_WITHOUT_ORIGINAL
    }

    data class Input(
        val packageName: String,
        val title: String? = null,
        val text: String? = null,
        val bigText: String? = null,
        val postTimeMillis: Long,
        val notificationKey: String? = null,
        val bankReferenceId: String? = null,
        val maskedAccount: String? = null,
        val availableCategories: List<String> = listOf(
            "Продукты", "Транспорт", "Жильё и ЖКХ", "Кафе и развлечения",
            "Покупки", "Здоровье", "Накопления", "Личные расходы", "Другое", "Прочее"
        ),
        val userCategoryRules: List<UserCategoryKeywordRule> = emptyList(),
        val sourceApplicationLabel: String? = null
    )

    data class ParsedEvent(
        val operationType: OperationType,
        val flow: Flow,
        val amountKopecks: Long?,
        val currency: String?,
        val merchant: String?,
        val category: String?,
        val observedAtMillis: Long,
        val notificationKey: String?,
        val bankReferenceId: String?,
        val maskedAccount: String?,
        val reviewReasons: List<ReviewReason>,
        val confidence: Double,
        val safeDeduplicationKey: String?
    ) {
        val requiresReview: Boolean get() = flow == Flow.REVIEW || reviewReasons.isNotEmpty()
    }


    /**
     * A StatusBarNotification key can be reused when the bank updates one
     * notification slot. Include postTime so a later transaction in that slot
     * is not collapsed into an earlier one. This identity is only for duplicate
     * callback delivery; merchant+amount is never a deduplication key.
     */
    /**
     * Keep both compact and expanded titles: bank applications often use the app
     * name as the compact title and place merchant/operation details in titleBig.
     */
    fun combineNotificationTitles(title: String?, bigTitle: String?): String? =
        listOfNotNull(title, bigTitle)
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString("\n")
            .takeIf { it.isNotBlank() }

    /**
     * Uses Notification.when as the transaction event time when present.
     * StatusBarNotification.postTime is the fallback for notifications that
     * do not carry a reliable event timestamp.
     */
    fun eventTimestampMillis(notificationWhenMillis: Long, postTimeMillis: Long): Long =
        notificationWhenMillis.takeIf { it > 0L } ?: postTimeMillis

    fun notificationDeliveryKey(notificationKey: String?, postTimeMillis: Long): String? =
        notificationDeliveryKey(notificationKey, 0L, postTimeMillis)

    fun notificationDeliveryKey(
        notificationKey: String?,
        notificationWhenMillis: Long,
        postTimeMillis: Long
    ): String? {
        val key = notificationKey?.takeIf { it.isNotBlank() } ?: return null
        // Notification.when can stay unchanged when a bank reuses and updates
        // one notification slot. postTime identifies this Android delivery/update.
        // Keep Notification.when only as a fallback for synthetic/legacy inputs.
        val deliveryTime = postTimeMillis.takeIf { it > 0L }
            ?: notificationWhenMillis.takeIf { it > 0L }
            ?: return null
        return "$key@$deliveryTime"
    }

    fun parse(input: Input): ParsedEvent? {
        val adapter = BankNotificationSourceAdapterRegistry.resolve(
            input.packageName,
            input.sourceApplicationLabel
        ) ?: return null
        val source = adapter.prepare(input)
        if (source.packageName.isBlank()) return null
        val raw = normalizeBankNotificationWhitespace(
            listOfNotNull(source.title, source.text, source.bigText)
                .map { it.trim() }.filter { it.isNotEmpty() }.distinct().joinToString("\n")
        )
        if (raw.isBlank()) return null

        val normalized = normalize(raw)
        if (isNonFinalBankNotice(normalized)) return null
        val signedSberMerchantPurchase = isSignedSberMerchantPurchase(raw, source)
        val classifiedType = classify(normalized)
        val type = if (classifiedType == OperationType.UNKNOWN && signedSberMerchantPurchase) {
            OperationType.PURCHASE
        } else {
            classifiedType
        }
        val amount = parseAmountKopecks(raw, type, signedSberMerchantPurchase)
        // A foreign-currency transaction followed by a RUB exchange rate/balance
        // remains a review candidate, but the converted RUB value is never used as
        // the transaction amount. The user must verify and enter a RUB ledger sum.
        val hasForeignCurrencyTransactionAmount = hasExplicitForeignCurrencyTransactionAmount(raw)
        // A clearly classified operation may be retained for manual review even
        // when its amount is unavailable or ambiguous.
        if (!adapter.accepts(type, amount)) return null
        val currency = when {
            hasForeignCurrencyTransactionAmount -> extractForeignTransactionCurrency(raw)
            Regex("""(?i)(₽|руб(?:\.|лей|ля)?|RUB|RUR|р(?=\s|$|[;:,.]))""").containsMatchIn(raw) -> "RUB"
            else -> null
        }
        val extractedMerchant = extractMerchant(raw, normalized, source.title)
        val catalogMatch = OfflineMerchantCatalog.findMatch(raw, extractedMerchant, merchantCatalog)
        val merchant = catalogMatch?.canonicalName ?: extractedMerchant
        val reasons = mutableListOf<ReviewReason>()

        var flow = when (type) {
            OperationType.PURCHASE, OperationType.TRANSFER_OUT,
            OperationType.CASH_WITHDRAWAL, OperationType.SUBSCRIPTION -> Flow.EXPENSE
            OperationType.TRANSFER_IN, OperationType.CASH_DEPOSIT,
            OperationType.CASHBACK -> Flow.INCOME
            OperationType.OWN_ACCOUNT_TRANSFER -> Flow.INTERNAL
            OperationType.REFUND, OperationType.REVERSAL, OperationType.UNKNOWN -> Flow.REVIEW
            OperationType.BALANCE_NOTICE -> Flow.NONE
        }

        if (type == OperationType.REFUND && amount == null) reasons += ReviewReason.AMBIGUOUS_AMOUNT
        if (type == OperationType.REFUND) reasons += ReviewReason.REFUND_WITHOUT_ORIGINAL
        if (type == OperationType.REVERSAL || type == OperationType.UNKNOWN) reasons += ReviewReason.AMBIGUOUS_OPERATION
        if (type == OperationType.OWN_ACCOUNT_TRANSFER) reasons += ReviewReason.POSSIBLE_OWN_ACCOUNT_TRANSFER
        if (amount == null && type !in setOf(OperationType.BALANCE_NOTICE, OperationType.UNKNOWN)) {
            flow = Flow.REVIEW
            reasons += ReviewReason.AMBIGUOUS_AMOUNT
        }
        if (type == OperationType.UNKNOWN && hasAmountButNoDirection(normalized)) reasons += ReviewReason.AMBIGUOUS_DIRECTION

        val category = when {
            flow != Flow.EXPENSE -> null
            type == OperationType.TRANSFER_OUT ->
                source.availableCategories.firstOrNull { it.equals("Другое", ignoreCase = true) }
                    ?: source.availableCategories.firstOrNull { it.equals("Прочее", ignoreCase = true) }
            else -> resolveExpenseCategory(
                merchant, normalized, source.availableCategories, source.userCategoryRules,
                catalogMatch?.categoryName
            )
        }
        // Prefer an explicitly labelled transaction date from the bank payload;
        // the Android notification timestamp remains the safe fallback.
        val observedAtMillis = parseTransactionTimestamp(raw, source.postTimeMillis)
        // Prefer an explicitly supplied bank reference, otherwise extract only
        // strongly labelled operation IDs from the notification text. Generic
        // numbers, masked cards and authorization codes are never transaction IDs.
        val bankReferenceId = source.bankReferenceId?.takeIf { it.isNotBlank() }
            ?: extractBankReferenceId(raw)
        val stableId = bankReferenceId ?: source.notificationKey?.takeIf { it.isNotBlank() }
        // Each source adapter owns its namespace to preserve legacy keys and prevent cross-bank collisions.
        val dedupeKey = stableId?.let { adapter.deduplicationNamespace + ":" + source.packageName + ":" + it }
        val confidence = when {
            type == OperationType.UNKNOWN -> 0.0
            type in setOf(OperationType.REFUND, OperationType.REVERSAL, OperationType.OWN_ACCOUNT_TRANSFER) -> 0.65
            amount == null && type != OperationType.BALANCE_NOTICE -> 0.45
            merchant != null || type == OperationType.BALANCE_NOTICE -> 0.92
            else -> 0.82
        }

        return ParsedEvent(
            type, flow, amount, currency, merchant, category, observedAtMillis,
            source.notificationKey, bankReferenceId, source.maskedAccount,
            reasons.distinct(), confidence, dedupeKey
        )
    }

    /**
     * Retain a clearly transaction-like notification when the shared parser cannot
     * classify its operation safely. The resulting row is deliberately incomplete:
     * it carries no guessed amount, currency, merchant, category or direction.
     * The user must edit it in the review inbox before it can enter the ledger.
     */
    fun createManualReviewCandidate(input: Input): ParsedEvent? {
        val adapter = BankNotificationSourceAdapterRegistry.resolve(
            input.packageName,
            input.sourceApplicationLabel
        ) ?: return null
        val source = adapter.prepare(input)
        if (source.packageName.isBlank()) return null

        val raw = normalizeBankNotificationWhitespace(
            listOfNotNull(source.title, source.text, source.bigText)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
                .joinToString("\n")
        )
        if (raw.isBlank() ||
            !BankNotificationFinancialCandidateDetector.isPotentialFinancialMessage(raw)
        ) return null

        val bankReferenceId = source.bankReferenceId?.takeIf(String::isNotBlank)
            ?: extractBankReferenceId(raw)
        val stableId = bankReferenceId ?: source.notificationKey?.takeIf(String::isNotBlank)
        val dedupeKey = stableId?.let {
            adapter.deduplicationNamespace + ":" + source.packageName + ":" + it
        }

        return ParsedEvent(
            operationType = OperationType.UNKNOWN,
            flow = Flow.REVIEW,
            amountKopecks = null,
            currency = null,
            merchant = null,
            category = null,
            observedAtMillis = parseTransactionTimestamp(raw, source.postTimeMillis),
            notificationKey = source.notificationKey,
            bankReferenceId = bankReferenceId,
            maskedAccount = source.maskedAccount,
            reviewReasons = listOf(
                ReviewReason.AMBIGUOUS_OPERATION,
                ReviewReason.AMBIGUOUS_DIRECTION,
                ReviewReason.AMBIGUOUS_AMOUNT
            ),
            confidence = 0.0,
            safeDeduplicationKey = dedupeKey
        )
    }

    /**
     * Extract a transaction reference only when a bank explicitly labels it.
     * Do not use authorization codes, card tails, amounts, dates or arbitrary
     * numbers: those are not globally stable transaction identities.
     */
    private val labelledBankReferencePattern = Regex(
        """(?iu)(?:^|[\s;|])(?:id\s+(?:операции|транзакции)|(?:номер|№)\s+(?:операции|транзакции)|(?:операция|транзакция)\s+(?:id|номер)|(?:transaction|operation)\s+(?:id|number|no\.?)|rrn)\s*(?:[:#=№]\s*)?([a-z0-9][a-z0-9-]{5,31})(?![\p{L}\p{N}-])"""
    )

    private fun extractBankReferenceId(raw: String): String? =
        labelledBankReferencePattern.find(raw)
            ?.groupValues
            ?.getOrNull(1)
            ?.uppercase(Locale.ROOT)

    private val signedSberMerchantLinePattern = Regex(
        """(?imu)^[\t \u00A0]*[-−–—][\t \u00A0]*\d[\d\t \u00A0]*(?:[.,]\d{1,2})?[\t \u00A0]*(?:₽|руб(?:\.|лей|ля)?|RUB|RUR|р(?=\s|$|[;:,.]))[\t \u00A0]+([^\r\n]{2,64})[\t ]*$"""
    )

    /**
     * Some Sber purchase pushes contain only a signed debit, merchant and
     * following card balance (for example "− 94,99 ₽ Магнит"). Infer PURCHASE
     * only when the payee exactly matches the bundled/installed merchant catalog.
     * Transfers keep their explicit SBP/transfer cues and bank-name handling;
     * unknown names are not guessed to be purchases.
     */
    private fun isSignedSberMerchantPurchase(
        raw: String,
        source: Input
    ): Boolean {
        if (
            !SberBankNotificationSourceAdapter.supports(source.packageName) &&
            !SberBankNotificationSourceAdapter.supportsApplicationLabel(source.sourceApplicationLabel)
        ) return false

        val normalized = normalize(raw)
        if (containsAny(
                normalized,
                "сбп", "система быстрых платежей", "перевод", "перевели",
                "перечисление", "поступление", "зачисление", "получатель",
                "отправитель", "исходящий", "входящий", "кому:"
            )
        ) return false

        val merchantOnSignedLine = signedSberMerchantLinePattern.find(raw)
            ?.groupValues?.getOrNull(1)
            ?.trim()
            ?.takeIf(String::isNotBlank)
            ?: return false

        return OfflineMerchantCatalog.findMatch(
            description = merchantOnSignedLine,
            entries = merchantCatalog
        ) != null
    }

    /**
     * Exclude notices that describe an attempted, scheduled or pending action,
     * not a completed financial event. They may contain both an operation word
     * and a currency amount, so the guard must run before classification.
     */
    internal fun isNonFinalNotice(raw: String): Boolean =
        isNonFinalBankNotice(normalize(raw))

    private fun isNonFinalBankNotice(s: String): Boolean {
        val verificationNotice = containsAny(
            s,
            "код подтверждения", "код для подтверждения", "подтвердите перевод",
            "подтвердите операцию", "подтвердите платеж", "подтвердите платёж",
            "одноразовый код", "одноразовый пароль", "никому не сообщайте код",
            "не сообщайте код", "код из смс", "код из sms"
        )
        val scheduledOrReminderNotice = containsAny(
            s,
            "будет выполнен платеж", "будет выполнен платёж",
            "будет исполнен платеж", "будет исполнен платёж",
            "внесите платеж", "внесите платёж",
            "напоминание о платеже", "напоминание о платёже",
            "напоминаем о платеже", "напоминаем о платёже"
        ) || (
            containsAny(s, "по расписанию", "по графику") &&
                containsAny(s, "будет", "запланирован", "следующий", "предстоящий")
        )
        val requestOrProcessingNotice = containsAny(
            s,
            "запрос на перевод", "запрос на пополнение", "заявка на перевод",
            "отправили запрос", "отправлен запрос на перевод",
            "принят в обработку", "принято в обработку",
            "перевод обрабатывается", "заявка обрабатывается"
        )
        val authorizationHoldNotice = containsAny(
            s,
            "предавторизац", "зарезервировано", "зарезервирован",
            "резерв по карте", "ожидает подтверждения",
            "authorization hold", "pre-authorization", "preauthorization",
            "unlock amount", "unlock authorization", "authorization released",
            "разблокировка суммы", "разблокировка авторизации", "сумма разблокирована"
        )
        val failedOperationWithAmountBeforeStatus = Regex(
            """(?iu)(?:^|[.!?;])\\s*(?:перевод[а-я]*|покупк[а-я]*|оплат[а-я]*|списан[а-я]*|операци[а-я]*|транзакци[а-я]*|transfer|purchase|payment|transaction)\\b[^.!?;]{0,80}(?:отклон[а-я]*|не\\s+(?:выполн[а-я]*|прош[а-я]*)|отказ[а-я]*|failed|declined)(?:$|[.!?;])"""
        ).containsMatchIn(s)
        val failedOperationNotice = containsAny(
            s,
            "недостаточно средств", "недостаточно денег",
            "не хватает средств", "не хватает денег",
            "оплата не прошла", "платеж не выполнен", "платёж не выполнен",
            "не удалось оплатить", "не удалось провести оплату",
            "перевод отклонен", "перевод не выполнен", "перевод не прошел",
            "отказано в переводе", "операция отклонена", "транзакция отклонена",
            "платеж отклонен", "покупка отклонена",
            "not enough money", "invalid pin code", "wrong pin code", "incorrect pin code",
            "transfer declined", "transfer failed", "operation declined"
        ) || failedOperationWithAmountBeforeStatus
        return verificationNotice || scheduledOrReminderNotice ||
            requestOrProcessingNotice || authorizationHoldNotice || failedOperationNotice
    }

    /**
     * A transfer is internal only with explicit own-account wording, an explicit
     * "between accounts" phrase, or an exact match between normalized sender and
     * beneficiary names. The last rule handles bank templates such as
     * "from account Individual Entrepreneur X in favour of X".
     */
    private fun isOwnAccountTransfer(s: String): Boolean {
        if (containsAny(
                s,
                "между своими счетами", "перевод между своими", "перевод себе", "с собственного счета на свой",
                "перевод на свой счет", "перевод на собственный счет", "между своими картами",
                "пополнение своего счета", "пополнение собственного счета",
                "пополнение со своего счета", "пополнение со своего счёта",
                "пополнение со своего счета через сбп", "пополнение со своего счёта через сбп",
                "mezhdu svoimi schetami", "perevod mezhdu svoimi", "perevod sebe", "so sobstvennogo scheta na svoi",
                "perevod na svoi schet", "perevod na sobstvennyy schet", "mezhdu svoimi kartami",
                "popolnenie svoego scheta", "popolnenie sobstvennogo scheta"
            )
        ) return true

        if (
            containsAny(s, "перевод", "перевели", "perevod") &&
            containsAny(s, "между счетами", "mezhdu schetami")
        ) return true

        // Incoming SBP credits explicitly sourced from the user's own account
        // are transfers between owned accounts, not external income.
        if (
            containsAny(s, "поступление", "поступило", "зачисление", "зачислено", "пополнение") &&
            containsAny(s, "со своего счета", "со своего счёта", "с собственного счета", "с собственного счёта", "so svoego scheta") &&
            containsAny(s, "сбп", "система быстрых платежей", "sbp")
        ) return true

        val parties = Regex(
            """(?iu)\bперевод\b.{0,120}?\bсо\s+сч[её]та\s+(.+?)\s+в\s+пользу\s+(.+?)(?=\.|║|\||\s+(?:остаток|баланс|доступно)\b|$)"""
        ).find(s) ?: return false

        fun normalizedParty(value: String): String = normalize(value)
            .replace(Regex("""^(?:ип|индивидуальный предприниматель)\s+"""), "")
            .replace(Regex("""[^\p{L}\p{N}\s]"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()

        val sender = normalizedParty(parties.groupValues[1])
        val beneficiary = normalizedParty(parties.groupValues[2])
        return sender.isNotBlank() && sender == beneficiary
    }

    private fun classify(s: String): OperationType = when {
        // Some card issuers use an explicit "Auth:" prefix for a completed
        // card operation. Require the accompanying masked-card and balance
        // fields so generic authorization/OTP notices are never treated as spend.
        Regex("""(?iu)\bauth\s*:\s*.+?\bcard\s*\*{1,2}\s*\d{4}\b.+?\bbal\s*:""")
            .containsMatchIn(s) -> OperationType.PURCHASE
        containsAny(s, "кэшбэк", "кешбэк", "cashback", "начислен бонус", "бонусы за покуп", "keshbek", "cash back") &&
            !containsAny(s, "покупка", "оплата", "оплачено", "списание", "платеж", "платёж", "purchase", "payment", "oplata", "pokupka") -> OperationType.CASHBACK
        containsAny(s, "возврат", "возвращено", "вернули", "refund", "vozvrat", "vozvrashcheno", "vernuli") -> OperationType.REFUND
        containsAny(s, "отмен", "аннулирован", "операция отклонена", "реверс", "reversal", "otmena", "annulirovan", "operatsiya otklonena") -> OperationType.REVERSAL
        isOwnAccountTransfer(s) -> OperationType.OWN_ACCOUNT_TRANSFER
        containsAny(s, "снятие наличных", "выдача наличных", "cash withdrawal", "snyatie nalichnyh", "vydacha nalichnyh") ||
            (containsAny(s, "raskhod", "racxod", "rashod", "rasxod") &&
                (containsAny(s, "банкомат") || Regex("""(?iu)(?:^|[^\p{L}\d])atm\d*(?:$|[^\p{L}\d])""").containsMatchIn(s))) -> OperationType.CASH_WITHDRAWAL
        containsAny(s, "внесение наличных", "пополнение наличными", "cash deposit", "vnesenie nalichnyh", "popolnenie nalichnymi") -> OperationType.CASH_DEPOSIT
        containsAny(s, "подписка", "subscription", "ежемесячное списание", "podpiska", "ezhemesyachnoe spisanie") -> OperationType.SUBSCRIPTION
        containsAny(s, "баланс", "остаток", "доступно на счете", "доступно на карте", "ostatok", "dostupno", "balans") &&
            !containsAny(
                s,
                "покупка", "оплата", "оплатили", "оплатил", "оплатила",
                "заплатили", "заплатил", "заплатила", "списание", "перевод",
                "поступление", "поступило", "поступил", "зачисление", "зачислено", "зачислены средства",
                "зарплата пришла", "пришла зарплата", "зарплата поступила", "зачислена зарплата",
                "деньги прилетели от", "деньги пришли от", "вам пришли деньги", "вам поступили деньги",
                "карта пополнена", "счет пополнен", "счёт пополнен", "пополнение", "внесение наличных",
                "вам перевели", "входящий перевод", "получен перевод",
                "oplata", "pokupka", "spisanie", "perevod", "postuplenie", "postupilo", "zachislenie", "zachisleno", "popolnenie"
            ) && !containsWholeWord(s, "приход") && !containsWholeWord(s, "расход") &&
            !containsAny(s, "prihod", "prixod", "prikhod", "raskhod", "racxod", "rashod", "rasxod", "octatok") -> OperationType.BALANCE_NOTICE
        (containsWholeWord(s, "приход") || containsWholeWord(s, "prihod") ||
            containsWholeWord(s, "prixod") || containsWholeWord(s, "prikhod") || containsAny(
            s,
            "поступление", "зачисление", "пополнение на", "пополнение счета",
            "пополнение счёта", "пополнение карты", "зачисление на карту",
            "зачисление карты", "зачисление средств", "зачислено", "зачислены средства",
            "зарплата пришла", "пришла зарплата", "зарплата поступила", "зачислена зарплата",
            "деньги прилетели от", "деньги пришли от", "вам пришли деньги", "вам поступили деньги",
            "поступило", "поступил", "пополнение через сбп", "пополнение по сбп",
            "пополнение через систему быстрых платежей",
            "карта пополнена", "счет пополнен", "счёт пополнен",
            "пополнена карта", "вам перевели", "перевод от", "входящий перевод", "получен перевод",
            "postuplenie", "postupleniye", "postupilo", "zachislenie", "zachisleno", "popolnenie",
            "popolneniye", "vam pereveli", "perevod ot", "vkhodyashchiy perevod", "poluchen perevod"
        )) -> OperationType.TRANSFER_IN
        // Signed SBP amounts are directional only when the notification explicitly identifies SBP.
        containsAny(s, "сбп", "система быстрых платежей", "sbp") &&
            Regex("""(?iu)(?:^|[\s:])[-−]\s*\d[\d\s\u00A0]*(?:[.,]\d{1,2})?\s*(?:₽|руб(?:\.|лей|ля)?|RUB|RUR|р(?=\s|$|[;:,.]))""")
                .containsMatchIn(s) -> OperationType.TRANSFER_OUT
        containsAny(s, "сбп", "система быстрых платежей", "sbp") &&
            Regex("""(?iu)(?:^|[\s:])\+\s*\d[\d\s\u00A0]*(?:[.,]\d{1,2})?\s*(?:₽|руб(?:\.|лей|ля)?|RUB|RUR|р(?=\s|$|[;:,.]))""")
                .containsMatchIn(s) -> OperationType.TRANSFER_IN
        containsAny(s, "исходящий перевод", "перевод исходящий", "iskhodyashchiy perevod", "perevod iskhodyashchiy", "otpravlen perevod") -> OperationType.TRANSFER_OUT
        containsAny(
            s,
            "перевод с карты", "перевод с банковской карты", "перевод со счета", "перевод со счёта",
            "перевели с карты", "с карты переведено", "вы перевели",
            "perevod s karty", "perevod so scheta", "s karty perevedeno", "vy pereveli",
            "perevod na kartu", "perevod na schet"
        ) -> OperationType.TRANSFER_OUT
        containsAny(s, "перевод", "перевели", "перечисление", "perevod", "pereveli", "perechislenie") &&
            containsAny(
                s,
                "кому:", "получатель", "перевод на", "в пользу", "отправлен",
                "списано", "клиенту", "получателю", "контрагенту",
                "poluchatel", "komu", "otpravlen", "spisano"
            ) -> OperationType.TRANSFER_OUT
        (containsWholeWord(s, "расход") || containsWholeWord(s, "raskhod") ||
            containsWholeWord(s, "racxod") || containsWholeWord(s, "rashod") ||
            containsWholeWord(s, "rasxod") || containsAny(
            s,
            "покупка", "оплата", "оплачено", "оплатили", "оплатил", "оплатила",
            "заплатили", "заплатил", "заплатила", "списание", "списано",
            "платеж", "платёж", "purchase", "payment",
            "pokupka", "oplata", "spisanie", "spisano", "platezh"
        )) -> OperationType.PURCHASE
        else -> OperationType.UNKNOWN
    }
    private fun resolveExpenseCategory(
        merchant: String?,
        normalized: String,
        availableCategories: Collection<String>,
        userRules: List<UserCategoryKeywordRule>,
        catalogCategory: String?
    ): String {
        val description = "${merchant.orEmpty()} $normalized"
        val learned = ExpenseAutoCategorizer.suggest(
            description = description,
            availableCategories = availableCategories,
            userRules = userRules
        )?.takeIf { it.source == CategorySuggestionSource.USER_RULE }
        if (learned != null) return learned.categoryName

        val catalog = catalogCategory?.let { candidate ->
            availableCategories.firstOrNull { it.equals(candidate, ignoreCase = true) }
        }
        if (catalog != null) return catalog

        val builtIn = ExpenseAutoCategorizer.suggest(
            description = description,
            availableCategories = availableCategories
        )
        return builtIn?.categoryName
            ?: availableCategories.firstOrNull { it.equals("Другое", ignoreCase = true) }
            ?: availableCategories.firstOrNull { it.equals("Прочее", ignoreCase = true) }
            ?: availableCategories.firstOrNull()
            ?: "Другое"
    }

    private fun extractMerchant(raw: String, normalized: String, title: String?): String? {
        // Legacy Latin-labelled card alerts place the merchant before the
        // amount, then the masked card and cardholder ("Auth: SHOP 586 RUR
        // Card **1234 NAME BAL: ..."). Capture only the merchant segment.
        val authFormatMerchant = Regex(
            """(?imu)^[\t ]*auth\s*:\s*(.+?)\s+\d[\d\t \u00A0]*(?:[.,]\d{1,2})?\s*(?:₽|руб(?:\.|лей|ля)?|RUB|RUR|р(?=\s|$|[;:,.]))\s+card\s*\*{1,2}\s*\d{4}\b"""
        ).find(raw)?.groupValues?.getOrNull(1)?.trim()
            ?.let(::usableMerchantCandidate)
        if (authFormatMerchant != null) return authFormatMerchant.take(80)

        // Preserve a named transfer counterparty as the operation title.
        val counterpartyPattern = Regex("""(?iu)(?:поступление\s+от|зачисление\s+от|деньги\s+(?:прилетели|пришли)\s+от|перевод\s+(?:от|на)|в\s+пользу|отправитель|от\s+кого|по\s+сбп\s+от|получатель|кому|postuplenie\s+ot|zachislenie\s+ot|perevod\s+(?:ot|na)|otpravitel|ot\s+kogo|poluchatel|komu)\s*[:—-]?\s*([A-Za-zА-Яа-яЁё][A-Za-zА-Яа-яЁё0-9 .'-]{1,48}?)(?=\s+(?:\d[\d\s.,]*\s*(?:₽|руб|RUB|RUR|р(?=\s|$|[;:,.]))|карта\s*\*|\*\d{4}|баланс|остаток|balans|ostatok)|$)""")
        val counterparty = counterpartyPattern.findAll(raw)
            .mapNotNull { match ->
                match.groupValues.getOrNull(1)
                    ?.trim(' ', '.', ',', ':', '—', '-')
                    ?.takeIf {
                        it.length >= 2 &&
                            !Regex("""\d{4,}""").containsMatchIn(it) &&
                            usableMerchantCandidate(it) != null
                    }
            }
            .firstOrNull()
        if (
            counterparty != null &&
            !isOwnAccountTransfer(normalized) &&
            containsAny(normalized, "перевод", "поступление", "зачисление", "прилетели", "пришли", "сбп", "perevod", "postuplenie", "zachislenie")
        ) {
            return counterparty.take(80)
        }

        // Some Sber interbank pushes put the recipient immediately after
        // the signed amount: "− 3 ₽ Альфа-Банк". Preserve that bank name
        // as the visible counterparty instead of leaving a generic transfer title.
        val signedBankCounterparty = Regex(
            """(?imu)^[\t \u00A0]*[-−–—][\t \u00A0]*\d[\d\t \u00A0]*(?:[.,]\d{1,2})?[\t \u00A0]*(?:₽|руб(?:\.|лей|ля)?|RUB|RUR|р(?=\s|$|[;:,.]))[\t \u00A0]+([^\r\n]{2,64})[\t ]*$"""
        ).find(raw)?.groupValues?.getOrNull(1)?.trim()
        if (
            signedBankCounterparty != null &&
            containsAny(normalized, "исходящий перевод") &&
            containsKnownBankCounterpartyCue(signedBankCounterparty)
        ) {
            return signedBankCounterparty.take(80)
        }
        if (containsAny(normalized, "входящий перевод", "исходящий перевод", "поступление", "зачисление", "пополнение на", "vkhodyashchiy perevod", "iskhodyashchiy perevod", "postuplenie", "zachislenie", "popolnenie")) {
            return null
        }
        // Common card/SMS templates put the amount before the merchant:
        // "Oplata 141 RUB; UBER BV; data: ...; dostupno ...".
        // Stop at separators and informational fields to avoid capturing balances.
        val amountFirstMerchant = Regex(
            """(?iu)(?:покупка|оплата|оплачено|списание|списано|плат[её]ж|purchase|payment|pokupka|oplata|spisanie|spisano|platezh)\s*[:—-]?\s*[-+]?\d[\d\s\u00A0]*(?:[.,]\d{1,2})?\s*(?:₽|руб(?:\.|лей|ля)?|RUB|RUR|р(?=\s|$|[;:,.]))\s*[;,:|—-]?\s*([^\r\n;|]{2,64}?)(?=\s*(?:[;|]|\b(?:дата|data|date|доступно|dostupno|остаток|ostatok|баланс|balans|комиссия|komissiya|лимит|limit)\b)|$)"""
        ).find(raw)?.groupValues?.getOrNull(1)?.trim()
            ?.let(::usableMerchantCandidate)
        if (amountFirstMerchant != null) return amountFirstMerchant.take(80)

        // Corporate/card alerts may put the merchant before a separate operation token.
        val delimitedParts = raw.split(Regex("""[;|]"""))
            .map { it.trim().trim('.', ',', ':') }
            .filter(String::isNotBlank)
        val operationPartIndex = delimitedParts.indexOfFirst { part ->
            containsAny(part, "оплата", "покупка", "списание", "платеж", "oplata", "pokupka", "spisanie", "platezh", "payment", "purchase")
        }
        val merchantBeforeOperation = delimitedParts.getOrNull(operationPartIndex - 1)
            ?.let(::usableMerchantCandidate)
        if (merchantBeforeOperation != null) return merchantBeforeOperation.take(80)

        val lines = raw.lines().map { it.trim() }.filter { it.isNotBlank() }
        val candidates = lines.flatMap { line ->
            listOf(
                Regex("""(?iu)(?:покупка|оплата|оплачено|перевод на|перевод от|списание|плат[её]ж|pokupka|oplata|perevod na|perevod ot|spisanie|platezh)\s*[:—-]?\s*(.+?)(?=\s+(?:\d[\d\s.,]*\s*(?:₽|руб|RUB|RUR|р(?=\s|$|[;:,.]))|карта\s*\*|\*\d{4})|$)""").find(line)?.groupValues?.get(1),
                Regex("""(?i)(?:в|у)\s+([A-Za-zА-Яа-яЁё0-9 .&'-]{3,40})\s*$""").find(line)?.groupValues?.get(1)
            )
        }.filterNotNull().mapNotNull(::usableMerchantCandidate)

        // The bank's notification title usually contains the merchant/terminal,
        // while the body can say only "Покупка на 48 ₽". Prefer a meaningful
        // title over a word captured from the transaction preposition.
        val titleMerchant = title
            ?.takeIf {
                containsAny(normalized, "покупка", "оплата", "оплачено", "списание", "purchase", "payment")
            }
            ?.lineSequence()
            ?.flatMap { line -> line.split(Regex("""\s*[·•|—]\s*""")).asSequence() }
            ?.map { segment ->
                segment.replace(
                    Regex("""(?iu)^\s*т-?банк\s*[:—-]\s*"""),
                    ""
                ).trim()
            }
            ?.mapNotNull { segment ->
                val operationPrefixed = Regex(
                    """(?iu)^(?:покупка|оплата|оплачено|списание|плат[её]ж)\s+(.+)$"""
                ).find(segment)?.groupValues?.get(1) ?: segment
                usableMerchantCandidate(operationPrefixed)
            }
            ?.firstOrNull()

        val extracted = titleMerchant ?: candidates.firstOrNull()
        return extracted?.take(80)
    }

    private fun usableMerchantCandidate(value: String): String? {
        val rawCandidate = value.trim(' ', '.', ',', ':', '—', '-', '·', '•')
        // Strip a grammatical preposition, but never turn a bare amount clause
        // ("на 48 ₽") into a merchant name.
        val candidate = rawCandidate.replace(
            Regex("""(?iu)^(?:на|в|у|по|за|с|со|от|до|к|из|для|при|через|na|v|u|po|za|s|so|ot|do|k|iz|dlya|pri|cherez)\s+"""),
            ""
        ).trim()
        if (candidate.length < 2) return null
        if (
            Regex("""(?iu)\d[\d\s.,]*\s*(?:₽|руб(?:\.|лей|ля)?|RUB|RUR|р(?=\s|$|[;:,.]))|\bкарта\s*\*""")
                .containsMatchIn(candidate)
        ) return null

        if (Regex("""(?iu)^(?:доступно|остаток|баланс|дата|комиссия|dostupno|ostatok|balans|data|date|komissiya)\b""").containsMatchIn(candidate)) return null
        val normalizedCandidate = normalize(candidate)
            .replace(Regex("""[\s-]+"""), "")
        val genericWords = setOf(
            "на", "в", "у", "по", "за", "с", "со", "от", "до", "к", "из",
            "для", "при", "через", "покупка", "оплата", "оплачено", "списание",
            "платеж", "перевод", "операция", "сумма", "сумму", "summu",
            "карту", "счет", "счёт", "счета", "тбанк", "тинькофф", "альфабанк",
            "сбербанк", "втб", "банк", "card", "karta", "ostatok", "balans", "dostupno",
            "date", "data", "summa", "rur", "rub", "telecard",
            "alfa bank", "alfa-bank", "alfabank", "sber bank", "sberbank", "t bank", "t-bank", "tinkoff",
            "gazprombank", "gazprom bank", "raiffeisen", "uralsib", "psb", "promsvyazbank",
            "sovcombank", "mts bank", "pochta bank", "rosselkhozbank", "rshb", "mkb",
            "tochka", "modulbank", "delobank", "yandex bank", "sinara", "dom rf",
            "russian standard", "otp bank", "unicredit", "zenit", "avangard", "bks bank"
        )
        if (normalizedCandidate in genericWords) return null
        if (candidate.matches(Regex("""(?iu)(\d[\d\s.,]*\s*(?:₽|руб.*)|карта.*)"""))) return null
        return candidate.takeIf { it.any(Char::isLetter) }
    }

    /**
     * Select only amounts whose immediately preceding clause describes the
     * transaction. Informational labels are evaluated per amount, not by
     * deleting broad regex spans from the whole notification.
     */
    private val explicitForeignCurrencyAmountPattern = Regex(
        """(?iu)(?<![\p{L}\d])(?:(?:USD|EUR|GBP|CNY|CNH|KZT|BYN|AMD|GEL|TRY|AED|THB|INR|JPY|CHF|CAD|AUD|HKD|SGD|KRW|VND|UZS|AZN|PLN|CZK|SEK|NOK|DKK)\s*\d+(?:[\s\u00A0]\d{3})*(?:[.,]\d{1,2})?|\d+(?:[\s\u00A0]\d{3})*(?:[.,]\d{1,2})?\s*(?:USD|EUR|GBP|CNY|CNH|KZT|BYN|AMD|GEL|TRY|AED|THB|INR|JPY|CHF|CAD|AUD|HKD|SGD|KRW|VND|UZS|AZN|PLN|CZK|SEK|NOK|DKK|[$€£¥₸])(?![\p{L}\d])|[$€£¥₸]\s*\d+(?:[.,]\d{1,2})?)(?![\p{L}\d])"""
    )

    private val foreignCurrencyCodePattern = Regex(
        """(?iu)(?<![A-Z])(?:USD|EUR|GBP|CNY|CNH|KZT|BYN|AMD|GEL|TRY|AED|THB|INR|JPY|CHF|CAD|AUD|HKD|SGD|KRW|VND|UZS|AZN|PLN|CZK|SEK|NOK|DKK)(?![A-Z])"""
    )

    private fun extractForeignTransactionCurrency(raw: String): String? {
        val transactionAmount = explicitForeignCurrencyAmountPattern.find(raw)?.value ?: return null
        return foreignCurrencyCodePattern.find(transactionAmount)?.value?.uppercase(Locale.ROOT)
    }

    private fun hasExplicitForeignCurrencyTransactionAmount(raw: String): Boolean {
        val match = explicitForeignCurrencyAmountPattern.find(raw) ?: return false
        val prefix = raw.substring(0, match.range.first).lowercase(Locale.ROOT)
        val transactionLabels = listOf(
            "покупка", "оплата", "оплачено", "оплатили", "оплатил", "оплатила",
            "заплатили", "заплатил", "заплатила", "списание", "списано",
            "перевод", "перевели", "поступление", "зачисление",
            "purchase", "payment", "transfer", "withdrawal", "cash withdrawal"
        )
        val informationalLabels = listOf(
            "курс", "обменный курс", "курс обмена", "exchange rate",
            "комиссия", "комисс", "остаток", "баланс", "доступно"
        )
        val transactionPosition = transactionLabels.maxOfOrNull { prefix.lastIndexOf(it) } ?: -1
        val informationalPosition = informationalLabels.maxOfOrNull { prefix.lastIndexOf(it) } ?: -1
        return transactionPosition >= 0 && transactionPosition > informationalPosition
    }

    private fun parseAmountKopecks(
        raw: String,
        type: OperationType,
        signedSberMerchantPurchase: Boolean = false
    ): Long? {
        val amountPattern =
            """(?<![\p{L}\d])(?:\+|[-−–—])?\s*(\d{1,3}(?:[\s\u00A0]\d{3})+|\d+)(?:[.,](\d{1,2}))?\s*(?:₽|руб(?:\.|лей|ля)?|RUB|RUR|р(?=\s|$|[;:,.]))"""
        val matches = Regex(amountPattern, RegexOption.IGNORE_CASE).findAll(raw).toList()
        if (matches.isEmpty()) return null

        if (type == OperationType.BALANCE_NOTICE) return null

        // For a catalog-confirmed Sber merchant purchase, the debit sign is the
        // transaction marker. The next unsigned currency amount is card balance.
        if (signedSberMerchantPurchase) {
            val signedDebits = matches.filter { match ->
                match.value.trimStart().firstOrNull() in setOf('-', '−', '–', '—')
            }
            return signedDebits.singleOrNull()?.let(::amountToKopecks)
        }

        val transactionLabels = buildList {
            addAll(
                listOf(
                    "приход", "расход", "prihod", "prixod", "prikhod",
                    "raskhod", "racxod", "rashod", "rasxod",
                    "покупка", "оплата", "оплачено", "оплатили", "оплатил", "оплатила",
                    "заплатили", "заплатил", "заплатила", "списание", "списано",
                    "purchase", "payment", "перевод", "переведено", "перевели",
                    "поступление", "поступило", "поступил", "зачисление", "зачислено",
                    "зачислены средства", "зарплата пришла", "пришла зарплата",
                    "зарплата поступила", "зачислена зарплата", "деньги прилетели", "деньги пришли", "карта пополнена", "счет пополнен", "счёт пополнен", "пополнение",
                    "снятие наличных", "выдача наличных", "внесение наличных",
                    "перечисление", "подписка", "возврат", "возвращено", "вернули", "refund",
                    "отмена", "аннулирован", "otmena", "annulirovan",
                    "pokupka", "oplata", "spisanie", "spisano", "platezh", "auth",
                    "perevod", "perevedeno", "pereveli", "postuplenie", "zachislenie", "zachisleno",
                    "popolnenie", "snyatie nalichnyh", "vydacha nalichnyh", "vnesenie nalichnyh",
                    "perechislenie", "podpiska", "vozvrat", "vozvrashcheno", "vernuli"
                )
            )
            if (type == OperationType.CASHBACK) addAll(listOf("кэшбэк", "кешбэк", "cashback", "keshbek"))
        }
        val informationalLabels = buildList {
            addAll(
                listOf(
                    "баланс", "остаток", "доступно на счете",
                    "доступно на карте", "комиссия", "комисс",
                    "курс", "обменный курс", "exchange rate", "kurs",
                    "лимит", "задолженность",
                    "balans", "ostatok", "octatok", "dostupno", "komissiya", "komiss", "limit", "zadolzhennost"
                )
            )
            if (type != OperationType.CASHBACK) addAll(listOf("кэшбэк", "кешбэк", "cashback", "keshbek"))
        }
        // Some general bank notifications mark an incoming top-up by a leading
        // plus sign ("+5 188.50 RUR Пополнение") and then show a separate balance.
        // Direction must already have been established from incoming-operation text.
        if (type == OperationType.TRANSFER_IN) {
            val signedCredits = matches.filter { match ->
                match.value.trimStart().firstOrNull() == '+'
            }
            if (signedCredits.size == 1) return amountToKopecks(signedCredits.single())
        }

        // Sber SBP notifications may show the transaction amount with a sign
        // and then a separate card-balance amount. Use only the signed transaction
        // amount; for outgoing transfers the stored amount remains positive.
        if (
            type in setOf(OperationType.TRANSFER_IN, OperationType.TRANSFER_OUT) &&
            containsAny(raw, "сбп", "система быстрых платежей")
        ) {
            val expectedSign = if (type == OperationType.TRANSFER_IN) "+" else "-"
            val signedAmounts = matches.filter { match ->
                val prefix = match.value.trimStart().firstOrNull()
                if (expectedSign == "+") prefix == '+'
                else prefix in setOf('-', '−', '–', '—')
            }
            if (signedAmounts.size == 1) return amountToKopecks(signedAmounts.single())
        }

        // Each candidate is evaluated against the text since the previous amount.
        // This distinguishes a transaction amount from later balance/fee/cashback
        // values for every operation type, not just purchases.
        val candidates = matches.filterIndexed { index, match ->
            val clauseStart = if (index == 0) 0 else matches[index - 1].range.last + 1
            val prefix = raw.substring(clauseStart, match.range.first).lowercase(Locale.ROOT)
            val transactionPosition = transactionLabels.maxOfOrNull { prefix.lastIndexOf(it) } ?: -1
            val informationalPosition = informationalLabels.maxOfOrNull { prefix.lastIndexOf(it) } ?: -1
            transactionPosition >= 0 && transactionPosition > informationalPosition
        }

        if (candidates.size != 1) return null
        val match = candidates.single()
        return amountToKopecks(match)
    }

    /**
     * Extract an operation date only when the bank labels the date/time field
     * explicitly (or for the documented Auth card template where the ISO
     * timestamp is the final field). Otherwise preserve Android's event time.
     *
     * Date-only values are intentionally not guessed: without a time they can
     * refer to statement dates, card dates, or reminder dates rather than the
     * actual operation timestamp.
     */
    private val labelledIsoTimestampPattern = Regex(
        """(?iu)(?:^|[\s;|])(?:дата(?:\s+и\s+время)?(?:\s+операции)?|время\s+операции|transaction\s+date|operation\s+date|date|data)\s*[:=]\s*(\d{4})[-/.](\d{1,2})[-/.](\d{1,2})[ T]+(\d{1,2}):(\d{2})(?::(\d{2}))?"""
    )

    private val labelledDayFirstTimestampPattern = Regex(
        """(?iu)(?:^|[\s;|])(?:дата(?:\s+и\s+время)?(?:\s+операции)?|время\s+операции|transaction\s+date|operation\s+date|date|data)\s*[:=]\s*(\d{1,2})[./-](\d{1,2})[./-](\d{2,4})\s+(\d{1,2}):(\d{2})(?::(\d{2}))?"""
    )

    private val authTrailingIsoTimestampPattern = Regex(
        """(?iu)\bauth\s*:[\s\S]*?(\d{4})-(\d{2})-(\d{2})\s+(\d{1,2}):(\d{2}):(\d{2})\s*$"""
    )

    private fun parseTransactionTimestamp(raw: String, fallbackMillis: Long): Long {
        val iso = labelledIsoTimestampPattern.find(raw)
        if (iso != null) {
            return timestampFromParts(
                year = iso.groupValues[1].toInt(),
                month = iso.groupValues[2].toInt(),
                day = iso.groupValues[3].toInt(),
                hour = iso.groupValues[4].toInt(),
                minute = iso.groupValues[5].toInt(),
                second = iso.groupValues[6].takeIf(String::isNotBlank)?.toInt() ?: 0
            ) ?: fallbackMillis
        }

        val dayFirst = labelledDayFirstTimestampPattern.find(raw)
        if (dayFirst != null) {
            val parsedYear = dayFirst.groupValues[3].toInt()
            val year = if (parsedYear < 100) {
                if (parsedYear >= 70) 1900 + parsedYear else 2000 + parsedYear
            } else {
                parsedYear
            }
            return timestampFromParts(
                year = year,
                month = dayFirst.groupValues[2].toInt(),
                day = dayFirst.groupValues[1].toInt(),
                hour = dayFirst.groupValues[4].toInt(),
                minute = dayFirst.groupValues[5].toInt(),
                second = dayFirst.groupValues[6].takeIf(String::isNotBlank)?.toInt() ?: 0
            ) ?: fallbackMillis
        }

        // A known legacy Auth card template puts an ISO operation timestamp
        // at the very end without a "Date:" label. Do not generalize this rule
        // to arbitrary messages, where a trailing date may be informational.
        val authTimestamp = authTrailingIsoTimestampPattern.find(raw) ?: return fallbackMillis
        return timestampFromParts(
            year = authTimestamp.groupValues[1].toInt(),
            month = authTimestamp.groupValues[2].toInt(),
            day = authTimestamp.groupValues[3].toInt(),
            hour = authTimestamp.groupValues[4].toInt(),
            minute = authTimestamp.groupValues[5].toInt(),
            second = authTimestamp.groupValues[6].toInt()
        ) ?: fallbackMillis
    }

    private fun timestampFromParts(
        year: Int,
        month: Int,
        day: Int,
        hour: Int,
        minute: Int,
        second: Int
    ): Long? = runCatching {
        LocalDate.of(year, month, day)
            .atTime(LocalTime.of(hour, minute, second))
            .atZone(ZoneId.systemDefault())
            .toInstant()
            .toEpochMilli()
    }.getOrNull()

    private fun amountToKopecks(match: MatchResult): Long? {
        val whole = match.groupValues[1].replace(Regex("""[\s\u00A0]"""), "")
        val fraction = match.groupValues[2].ifBlank { "0" }.padEnd(2, '0')
        return runCatching {
            BigDecimal(whole).add(BigDecimal("0.$fraction"))
                .movePointRight(2).setScale(0, RoundingMode.UNNECESSARY).longValueExact()
        }.getOrNull()
    }

    private fun hasAmountButNoDirection(s: String): Boolean =
        containsAny(s, "руб", "₽", "rub") && !containsAny(s, "покупка", "оплата", "списание", "перевод", "поступление", "зачисление", "зарплата пришла", "пришла зарплата", "деньги прилетели от", "деньги пришли от", "возврат", "prihod", "prixod", "prikhod", "raskhod", "racxod", "rashod", "rasxod") && !containsWholeWord(s, "приход") && !containsWholeWord(s, "расход")

    private fun normalize(value: String): String =
        Normalizer.normalize(value.lowercase(Locale("ru", "RU")).replace('ё', 'е'), Normalizer.Form.NFKC)
            .replace(Regex("""\s+"""), " ").trim()

    private fun containsAny(value: String, vararg needles: String): Boolean =
        needles.any { normalize(value).contains(normalize(it)) }

    private fun containsWholeWord(value: String, word: String): Boolean =
        Regex("""(?iu)(?:^|[^\p{L}\p{N}])${Regex.escape(word)}(?:$|[^\p{L}\p{N}])""")
            .containsMatchIn(normalize(value))
}
