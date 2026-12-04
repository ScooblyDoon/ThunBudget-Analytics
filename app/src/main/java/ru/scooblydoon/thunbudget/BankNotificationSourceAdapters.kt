package ru.scooblydoon.thunbudget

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
 * Conservative fallback for other payment/banking apps.
 * A notification is considered a transaction candidate only when both the
 * operation kind and the transaction amount are explicit in the message.
 */
internal object GenericBankNotificationSourceAdapter : BankNotificationSourceAdapter {
    override val deduplicationNamespace: String = "bank"

    override fun supports(packageName: String): Boolean =
        packageName.isNotBlank() && packageName != TBankNotificationParser.T_BANK_PACKAGE

    override fun prepare(input: TBankNotificationParser.Input): TBankNotificationParser.Input =
        input

    override fun accepts(
        operationType: TBankNotificationParser.OperationType,
        amountKopecks: Long?
    ): Boolean =
        operationType != TBankNotificationParser.OperationType.UNKNOWN && amountKopecks != null
}

/** Ordered registry: exact vendor adapters first, conservative generic fallback last. */
internal object BankNotificationSourceAdapterRegistry {
    private val adapters: List<BankNotificationSourceAdapter> = listOf(
        TBankNotificationSourceAdapter,
        GenericBankNotificationSourceAdapter
    )

    fun resolve(packageName: String): BankNotificationSourceAdapter? =
        adapters.firstOrNull { it.supports(packageName) }
}
