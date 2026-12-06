package ru.scooblydoon.thunbudget

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.util.Locale

/**
 * Fully decoded snapshot of the existing SharedPreferences/JSON store.
 *
 * incomeEntries must be the canonical IncomeLedgerRepository journal after
 * migrateLegacyIfNeeded() has completed successfully. period_incomes is
 * intentionally not accepted here: it is a legacy mirror/aggregate, not a
 * second independent income ledger.
 */
internal data class LegacyRoomMigrationSnapshot(
    val expenses: List<Expense>,
    val incomeEntries: List<IncomeEntry>,
    val categories: List<BudgetCategory>,
    val reportingPeriodCategoryPlans: Map<Pair<String, String>, Map<String, Double>>,
    val recurringPayments: List<RecurringPayment>,
    val flexiblePeriods: List<FlexiblePeriodDefinition>,
    val manualCategoryAllocations: List<BudgetCategory>?,
    val budgetRedistributionTransfers: List<AppliedBudgetRedistributionTransfer>,
    val settings: LegacyRoomMigrationSettings
)

internal data class LegacyRoomMigrationSettings(
    val monthlyIncomeRubles: Double,
    val savingsGoalPercent: Double,
    val reportingFirstStartDay: Int,
    val reportingFirstEndDay: Int,
    val currentPeriodStartIso: String?,
    val currentPeriodEndIso: String?,
    val selectedReportingPeriod: Int?,
    val autoRedistributionEnabled: Boolean,
    val analyticsAutoAllocationEnabled: Boolean,
    val incomeLedgerMigrationCompleted: Boolean
)

internal data class LegacyRoomMigrationSummary(
    val expenseCount: Int,
    val expenseTotalMinorUnits: Long,
    val expenseTotalsByCategoryMinorUnits: Map<String, Long>,
    val incomeEntryCount: Int,
    val incomeTotalMinorUnits: Long,
    val incomeTotalsByPeriodMinorUnits: Map<Pair<String, String>, Long>,
    val categoryCount: Int,
    val periodCategoryPlanCount: Int,
    val recurringPaymentCount: Int,
    val recurringPaymentCompletionCount: Int,
    val flexiblePeriodCount: Int,
    val manualCategoryAllocationCount: Int,
    val budgetRedistributionTransferCount: Int,
    val budgetRedistributionTotalMinorUnits: Long
)

/**
 * Deterministic, validated target rows. This type is deliberately just a
 * mapping result: it does not open Room, change SharedPreferences or write a
 * migration marker.
 */
internal data class LegacyRoomMigrationBatch(
    val expenses: List<ExpenseEntity>,
    val incomeEntries: List<IncomeEntryEntity>,
    val categories: List<CategoryEntity>,
    val periodCategoryPlans: List<PeriodCategoryPlanEntity>,
    val recurringPayments: List<RecurringPaymentEntity>,
    val recurringPaymentCompletions: List<RecurringPaymentCompletionEntity>,
    val flexiblePeriods: List<FlexiblePeriodEntity>,
    val manualCategoryAllocations: List<ManualCategoryAllocationEntity>,
    val budgetRedistributionTransfers: List<BudgetRedistributionTransferEntity>,
    val budgetSettings: BudgetSettingsEntity,
    val sourceFingerprint: String,
    val summary: LegacyRoomMigrationSummary
) {
    fun migrationMarker(completedAtEpochMillis: Long): LegacyMigrationMarkerEntity {
        require(completedAtEpochMillis >= 0L)
        return LegacyMigrationMarkerEntity(
            migrationKey = LegacyRoomMigrationMapper.MIGRATION_KEY,
            sourceFingerprint = sourceFingerprint,
            completedAtEpochMillis = completedAtEpochMillis
        )
    }
}

/**
 * Converts the current local models into Room rows. No data is read from the
 * device here, which keeps conversion pure and makes the exact mapping
 * independently testable before a transactional Room import is introduced.
 */
internal object LegacyRoomMigrationMapper {
    const val MIGRATION_KEY = "shared_preferences_to_room_v1"

    fun map(snapshot: LegacyRoomMigrationSnapshot): LegacyRoomMigrationBatch {
        require(snapshot.settings.incomeLedgerMigrationCompleted) {
            "Сначала необходимо завершить legacy-перенос журнала доходов."
        }

        val settings = mapSettings(snapshot.settings).copy(
            manualCategoryAllocationSnapshotPresent = snapshot.manualCategoryAllocations != null
        )
        val expenses = mapExpenses(snapshot.expenses)
        val incomeEntries = mapIncomeEntries(snapshot.incomeEntries)
        validateCarryoverLinks(expenses, incomeEntries)
        val categories = mapCategories(snapshot.categories)
        val periodPlans = mapPeriodCategoryPlans(snapshot.reportingPeriodCategoryPlans)
        val recurringPayments = mapRecurringPayments(snapshot.recurringPayments)
        val completions = mapRecurringPaymentCompletions(snapshot.recurringPayments)
        val flexiblePeriods = mapFlexiblePeriods(snapshot.flexiblePeriods)
        val manualAllocations = mapManualAllocations(snapshot.manualCategoryAllocations)
        val transfers = mapBudgetTransfers(snapshot.budgetRedistributionTransfers)

        val summary = summarize(
            expenses = expenses,
            incomeEntries = incomeEntries,
            categories = categories,
            periodCategoryPlans = periodPlans,
            recurringPayments = recurringPayments,
            recurringPaymentCompletions = completions,
            flexiblePeriods = flexiblePeriods,
            manualCategoryAllocations = manualAllocations,
            budgetRedistributionTransfers = transfers
        )
        val fingerprint = fingerprint(
            expenses = expenses,
            incomeEntries = incomeEntries,
            categories = categories,
            periodCategoryPlans = periodPlans,
            recurringPayments = recurringPayments,
            recurringPaymentCompletions = completions,
            flexiblePeriods = flexiblePeriods,
            manualCategoryAllocations = manualAllocations,
            budgetRedistributionTransfers = transfers,
            budgetSettings = settings
        )

        return LegacyRoomMigrationBatch(
            expenses = expenses,
            incomeEntries = incomeEntries,
            categories = categories,
            periodCategoryPlans = periodPlans,
            recurringPayments = recurringPayments,
            recurringPaymentCompletions = completions,
            flexiblePeriods = flexiblePeriods,
            manualCategoryAllocations = manualAllocations,
            budgetRedistributionTransfers = transfers,
            budgetSettings = settings,
            sourceFingerprint = fingerprint,
            summary = summary
        )
    }

    private fun mapSettings(source: LegacyRoomMigrationSettings): BudgetSettingsEntity {
        require(source.monthlyIncomeRubles.isFinite() && source.monthlyIncomeRubles > 0.0) {
            "Месячный базовый доход должен быть положительной конечной суммой."
        }
        require(source.savingsGoalPercent.isFinite() && source.savingsGoalPercent in 0.0..100.0) {
            "Процент цели накоплений вне диапазона 0–100."
        }
        require(source.reportingFirstStartDay in 1..31)
        require(source.reportingFirstEndDay in source.reportingFirstStartDay..31)
        require(source.selectedReportingPeriod == null || source.selectedReportingPeriod in -1..1)

        val start = source.currentPeriodStartIso
        val end = source.currentPeriodEndIso
        require((start == null) == (end == null)) {
            "Границы текущего периода должны быть заданы одновременно."
        }
        if (start != null && end != null) {
            require(!parseDate(end, "Окончание текущего периода").isBefore(
                parseDate(start, "Начало текущего периода")
            )) { "Окончание текущего периода раньше его начала." }
        }

        return BudgetSettingsEntity(
            baseIncomeMinorUnits = Money.fromLegacyRubles(source.monthlyIncomeRubles).minorUnits,
            savingsGoalPercent = source.savingsGoalPercent,
            reportingFirstStartDay = source.reportingFirstStartDay,
            reportingFirstEndDay = source.reportingFirstEndDay,
            currentPeriodStartIso = start,
            currentPeriodEndIso = end,
            selectedReportingPeriod = source.selectedReportingPeriod,
            autoRedistributionEnabled = source.autoRedistributionEnabled,
            analyticsAutoAllocationEnabled = source.analyticsAutoAllocationEnabled,
            manualCategoryAllocationSnapshotPresent = false
        )
    }

    private fun mapExpenses(source: List<Expense>): List<ExpenseEntity> {
        require(source.map { it.id }.distinct().size == source.size) {
            "В расходах повторяются идентификаторы."
        }
        return source.map { row ->
            require(row.title.isNotBlank() && row.category.isNotBlank()) {
                "У расхода отсутствует описание или категория."
            }
            ExpenseEntity(
                id = row.id,
                title = row.title,
                categoryName = row.category,
                amountMinorUnits = toPositiveMinorUnits(row.amount, "Расход"),
                dateIso = parseDate(row.date, "Дата расхода").toString()
            )
        }.sortedWith(compareByDescending<ExpenseEntity> { it.dateIso }.thenByDescending { it.id })
    }

    private fun mapIncomeEntries(source: List<IncomeEntry>): List<IncomeEntryEntity> {
        require(source.map { it.id }.distinct().size == source.size) {
            "В журнале доходов повторяются идентификаторы."
        }
        return source.map { row ->
            require(row.id.isNotBlank() && row.title.isNotBlank()) {
                "У поступления отсутствует идентификатор или описание."
            }
            require(!(row.isCarryover && row.isAdditional)) {
                "Перенос средств не может одновременно быть дополнительным доходом."
            }
            require(row.linkedExpenseId == null || (row.isCarryover && row.linkedExpenseId > 0L)) {
                "Некорректная связь переноса с расходом."
            }
            val start = parseDate(row.periodStart, "Начало периода дохода")
            val end = parseDate(row.periodEnd, "Окончание периода дохода")
            val date = parseDate(row.date, "Дата поступления")
            require(!end.isBefore(start) && !date.isBefore(start) && !date.isAfter(end)) {
                "Дата поступления находится за пределами отчётного периода."
            }
            IncomeEntryEntity(
                id = row.id,
                title = row.title,
                amountMinorUnits = toPositiveMinorUnits(row.amount, "Доход"),
                dateIso = date.toString(),
                periodStartIso = start.toString(),
                periodEndIso = end.toString(),
                isLegacyAggregate = row.isLegacyAggregate,
                isCarryover = row.isCarryover,
                isAdditional = row.isAdditional,
                linkedExpenseId = row.linkedExpenseId
            )
        }.sortedBy { it.id }
    }

    /**
     * A carryover row is the income-side mirror of one concrete transfer
     * expense. Import must not create dangling, duplicated or differently
     * valued links: normal Room writes keep this pair in sync atomically.
     */
    private fun validateCarryoverLinks(
        expenses: List<ExpenseEntity>,
        incomeEntries: List<IncomeEntryEntity>
    ) {
        val expensesById = expenses.associateBy { it.id }
        val linkedExpenseIds = mutableSetOf<Long>()
        incomeEntries.forEach { income ->
            val linkedExpenseId = income.linkedExpenseId ?: return@forEach
            require(linkedExpenseIds.add(linkedExpenseId)) {
                "Один расход связан с несколькими записями переноса."
            }
            val expense = expensesById[linkedExpenseId]
                ?: throw IllegalArgumentException(
                    "Для записи переноса «" + income.title + "» не найден связанный расход #" + linkedExpenseId + "."
                )
            require(expense.amountMinorUnits == income.amountMinorUnits) {
                "Сумма переноса «" + income.title + "» не совпадает со связанным расходом #" + linkedExpenseId + "."
            }
        }
    }

    private fun mapCategories(source: List<BudgetCategory>): List<CategoryEntity> {
        require(source.isNotEmpty()) { "В текущем бюджете отсутствуют категории." }
        validateCategoryNamesAndShares(source, "Текущие категории")
        source.forEach {
            require(it.minimumProtectedRemainingPercent.isFinite() &&
                it.minimumProtectedRemainingPercent in 0.0..95.0) {
                "Категория содержит защищённый остаток вне диапазона 0–95%."
            }
        }
        return source.mapIndexed { index, item ->
            CategoryEntity(
                name = item.name,
                percent = item.percent,
                protectedFromRedistribution = item.protectedFromRedistribution,
                priorityCategory = item.priorityCategory,
                minimumProtectedRemainingPercent = item.minimumProtectedRemainingPercent,
                sortOrder = index
            )
        }
    }

    private fun mapPeriodCategoryPlans(
        source: Map<Pair<String, String>, Map<String, Double>>
    ): List<PeriodCategoryPlanEntity> = source.flatMap { (range, shares) ->
        val start = parseDate(range.first, "Начало исторического плана")
        val end = parseDate(range.second, "Окончание исторического плана")
        require(!end.isBefore(start)) { "Исторический план имеет обратный диапазон дат." }
        require(shares.isNotEmpty()) { "Исторический план периода не содержит долей категорий." }
        val entries = shares.entries.map { BudgetCategory(it.key, it.value) }
        validateCategoryNamesAndShares(entries, "Исторический план", maxTotalPercent = 100.0001)
        entries.map { share ->
            PeriodCategoryPlanEntity(
                periodStartIso = start.toString(),
                periodEndIso = end.toString(),
                categoryName = share.name,
                percent = share.percent
            )
        }
    }.sortedWith(
        compareBy<PeriodCategoryPlanEntity> { it.periodStartIso }
            .thenBy { it.periodEndIso }
            .thenBy { it.categoryName.lowercase(Locale.ROOT) }
    )

    private fun mapRecurringPayments(source: List<RecurringPayment>): List<RecurringPaymentEntity> {
        require(source.map { it.id }.distinct().size == source.size) {
            "В регулярных платежах повторяются идентификаторы."
        }
        return source.map { row ->
            require(row.id.isNotBlank() && row.title.isNotBlank() && row.category.isNotBlank())
            require(row.dayOfMonth in 1..31)
            row.completedMonths.forEach { completed ->
                require(runCatching { YearMonth.parse(completed) }.isSuccess) {
                    "Некорректный месяц подтверждения регулярного платежа."
                }
            }
            RecurringPaymentEntity(
                id = row.id,
                title = row.title,
                amountMinorUnits = toPositiveMinorUnits(row.amount, "Регулярный платёж"),
                categoryName = row.category,
                dayOfMonth = row.dayOfMonth,
                active = row.active
            )
        }.sortedBy { it.id }
    }

    private fun mapRecurringPaymentCompletions(
        source: List<RecurringPayment>
    ): List<RecurringPaymentCompletionEntity> {
        val paymentIds = source.map { it.id }
        require(paymentIds.distinct().size == paymentIds.size) {
            "Нельзя перенести подтверждения: ID регулярных платежей повторяются."
        }
        return source.flatMap { payment ->
            payment.completedMonths.map { month ->
                YearMonth.parse(month)
                RecurringPaymentCompletionEntity(paymentId = payment.id, yearMonth = month)
            }
        }.sortedWith(compareBy<RecurringPaymentCompletionEntity> { it.paymentId }.thenBy { it.yearMonth })
    }

    private fun mapFlexiblePeriods(source: List<FlexiblePeriodDefinition>): List<FlexiblePeriodEntity> =
        FlexiblePeriodRules.validateSequence(source).map {
            FlexiblePeriodEntity(
                id = it.id,
                name = it.name,
                startDateIso = it.start.toString(),
                endDateIso = it.end.toString()
            )
        }

    private fun mapManualAllocations(source: List<BudgetCategory>?): List<ManualCategoryAllocationEntity> {
        if (source == null) return emptyList()
        require(source.map { it.name.trim().lowercase(Locale.ROOT) }.distinct().size == source.size) {
            "Ручной снимок распределения содержит повторяющиеся категории."
        }
        source.forEach {
            require(it.name.isNotBlank() && it.percent.isFinite() && it.percent in 0.0..100.0) {
                "Ручной снимок распределения содержит некорректную категорию или долю."
            }
            require(it.minimumProtectedRemainingPercent.isFinite() &&
                it.minimumProtectedRemainingPercent in 0.0..95.0) {
                "Ручной снимок содержит защищённый остаток вне диапазона 0–95%."
            }
        }
        return source.mapIndexed { index, item ->
            ManualCategoryAllocationEntity(
                categoryName = item.name,
                percent = item.percent,
                protectedFromRedistribution = item.protectedFromRedistribution,
                priorityCategory = item.priorityCategory,
                minimumProtectedRemainingPercent = item.minimumProtectedRemainingPercent,
                sortOrder = index
            )
        }
    }

    private fun mapBudgetTransfers(
        source: List<AppliedBudgetRedistributionTransfer>
    ): List<BudgetRedistributionTransferEntity> {
        BudgetRedistributionLedgerCodec.validate(source)
        return source.map { row ->
            val start = row.periodStart.toString()
            val end = row.periodEnd.toString()
            Instant.parse(row.appliedAt) // validate without normalizing the source representation
            BudgetRedistributionTransferEntity(
                id = deterministicTransferId(row),
                periodStartIso = start,
                periodEndIso = end,
                fromCategoryName = row.fromCategory,
                toCategoryName = row.toCategory,
                amountMinorUnits = toPositiveMinorUnits(row.amount, "Перераспределение бюджета"),
                proposalFingerprint = row.proposalFingerprint,
                appliedAtIso = row.appliedAt
            )
        }.sortedBy { it.id }
    }

    private fun validateCategoryNamesAndShares(
        rows: List<BudgetCategory>,
        label: String,
        maxTotalPercent: Double = 100.0
    ) {
        require(rows.map { it.name.trim().lowercase(Locale.ROOT) }.distinct().size == rows.size) {
            "$label содержит повторяющиеся категории."
        }
        var total = 0.0
        rows.forEach { row ->
            require(row.name.isNotBlank()) { "$label содержит пустое имя категории." }
            require(row.percent.isFinite() && row.percent in 0.0..100.0) {
                "$label содержит долю вне диапазона 0–100."
            }
            total += row.percent
        }
        require(total.isFinite() && total <= maxTotalPercent) {
            "$label содержит сумму долей больше 100%."
        }
    }

    private fun toPositiveMinorUnits(amountRubles: Double, label: String): Long {
        require(amountRubles.isFinite() && amountRubles > 0.0) {
            "$label должен иметь положительную конечную сумму."
        }
        val minorUnits = Money.fromLegacyRubles(amountRubles).minorUnits
        require(minorUnits > 0L) {
            "$label после округления до копеек не может быть нулём."
        }
        return minorUnits
    }

    private fun parseDate(raw: String, label: String): LocalDate = try {
        LocalDate.parse(raw)
    } catch (error: Exception) {
        throw IllegalArgumentException("$label содержит некорректную дату.", error)
    }

    private fun deterministicTransferId(row: AppliedBudgetRedistributionTransfer): String {
        val canonical = stableFields(
            "budget-transfer-v1",
            row.periodStart.toString(),
            row.periodEnd.toString(),
            row.fromCategory,
            row.toCategory,
            Money.fromLegacyRubles(row.amount).minorUnits.toString(),
            row.proposalFingerprint,
            row.appliedAt
        )
        return "legacy-${sha256(canonical)}"
    }

    private fun summarize(
        expenses: List<ExpenseEntity>,
        incomeEntries: List<IncomeEntryEntity>,
        categories: List<CategoryEntity>,
        periodCategoryPlans: List<PeriodCategoryPlanEntity>,
        recurringPayments: List<RecurringPaymentEntity>,
        recurringPaymentCompletions: List<RecurringPaymentCompletionEntity>,
        flexiblePeriods: List<FlexiblePeriodEntity>,
        manualCategoryAllocations: List<ManualCategoryAllocationEntity>,
        budgetRedistributionTransfers: List<BudgetRedistributionTransferEntity>
    ): LegacyRoomMigrationSummary {
        fun exactSum(values: Iterable<Long>): Long =
            values.fold(0L) { total, value -> Math.addExact(total, value) }

        return LegacyRoomMigrationSummary(
            expenseCount = expenses.size,
            expenseTotalMinorUnits = exactSum(expenses.map { it.amountMinorUnits }),
            expenseTotalsByCategoryMinorUnits = expenses.groupBy { it.categoryName }
                .mapValues { (_, rows) -> exactSum(rows.map { it.amountMinorUnits }) }
                .toSortedMap(),
            incomeEntryCount = incomeEntries.size,
            incomeTotalMinorUnits = exactSum(incomeEntries.map { it.amountMinorUnits }),
            incomeTotalsByPeriodMinorUnits = incomeEntries
                .groupBy { it.periodStartIso to it.periodEndIso }
                .mapValues { (_, rows) -> exactSum(rows.map { it.amountMinorUnits }) }
                .toSortedMap(compareBy<Pair<String, String>> { it.first }.thenBy { it.second }),
            categoryCount = categories.size,
            periodCategoryPlanCount = periodCategoryPlans.size,
            recurringPaymentCount = recurringPayments.size,
            recurringPaymentCompletionCount = recurringPaymentCompletions.size,
            flexiblePeriodCount = flexiblePeriods.size,
            manualCategoryAllocationCount = manualCategoryAllocations.size,
            budgetRedistributionTransferCount = budgetRedistributionTransfers.size,
            budgetRedistributionTotalMinorUnits = exactSum(
                budgetRedistributionTransfers.map { it.amountMinorUnits }
            )
        )
    }

    private fun fingerprint(
        expenses: List<ExpenseEntity>,
        incomeEntries: List<IncomeEntryEntity>,
        categories: List<CategoryEntity>,
        periodCategoryPlans: List<PeriodCategoryPlanEntity>,
        recurringPayments: List<RecurringPaymentEntity>,
        recurringPaymentCompletions: List<RecurringPaymentCompletionEntity>,
        flexiblePeriods: List<FlexiblePeriodEntity>,
        manualCategoryAllocations: List<ManualCategoryAllocationEntity>,
        budgetRedistributionTransfers: List<BudgetRedistributionTransferEntity>,
        budgetSettings: BudgetSettingsEntity
    ): String {
        val canonical = buildString {
            fun row(vararg values: String?) {
                append(values.size).append('#')
                append(stableFields(*values))
            }

            row("thunbudget-room-migration-v1")
            expenses.forEach {
                row("expense", it.id.toString(), it.title, it.categoryName, it.amountMinorUnits.toString(), it.dateIso)
            }
            incomeEntries.forEach {
                row(
                    "income", it.id, it.title, it.amountMinorUnits.toString(), it.dateIso,
                    it.periodStartIso, it.periodEndIso, it.isLegacyAggregate.toString(),
                    it.isCarryover.toString(), it.isAdditional.toString(), it.linkedExpenseId?.toString()
                )
            }
            categories.forEach {
                row(
                    "category", it.name, java.lang.Double.toHexString(it.percent),
                    it.protectedFromRedistribution?.toString(), it.priorityCategory.toString(),
                    java.lang.Double.toHexString(it.minimumProtectedRemainingPercent), it.sortOrder.toString()
                )
            }
            periodCategoryPlans.forEach {
                row("period-plan", it.periodStartIso, it.periodEndIso, it.categoryName, java.lang.Double.toHexString(it.percent))
            }
            recurringPayments.forEach {
                row(
                    "recurring-payment", it.id, it.title, it.amountMinorUnits.toString(),
                    it.categoryName, it.dayOfMonth.toString(), it.active.toString()
                )
            }
            recurringPaymentCompletions.forEach {
                row("recurring-completion", it.paymentId, it.yearMonth)
            }
            flexiblePeriods.forEach {
                row("flexible-period", it.id, it.name, it.startDateIso, it.endDateIso)
            }
            manualCategoryAllocations.forEach {
                row(
                    "manual-allocation", it.categoryName, java.lang.Double.toHexString(it.percent),
                    it.protectedFromRedistribution?.toString(), it.priorityCategory.toString(),
                    java.lang.Double.toHexString(it.minimumProtectedRemainingPercent), it.sortOrder.toString()
                )
            }
            budgetRedistributionTransfers.forEach {
                row(
                    "budget-transfer", it.id, it.periodStartIso, it.periodEndIso, it.fromCategoryName,
                    it.toCategoryName, it.amountMinorUnits.toString(), it.proposalFingerprint, it.appliedAtIso
                )
            }
            row(
                "budget-settings", budgetSettings.settingsId.toString(),
                budgetSettings.baseIncomeMinorUnits?.toString(),
                budgetSettings.savingsGoalPercent?.let { java.lang.Double.toHexString(it) },
                budgetSettings.reportingFirstStartDay?.toString(),
                budgetSettings.reportingFirstEndDay?.toString(),
                budgetSettings.currentPeriodStartIso,
                budgetSettings.currentPeriodEndIso,
                budgetSettings.selectedReportingPeriod?.toString(),
                budgetSettings.autoRedistributionEnabled?.toString(),
                budgetSettings.analyticsAutoAllocationEnabled?.toString(),
                budgetSettings.manualCategoryAllocationSnapshotPresent.toString()
            )
        }
        return sha256(canonical)
    }

    /**
     * Length-prefix every value so arbitrary Russian names and delimiters
     * cannot produce ambiguous fingerprints. Null differs from empty string.
     */
    private fun stableFields(vararg values: String?): String = buildString {
        values.forEach { value ->
            if (value == null) {
                append("-1:")
            } else {
                append(value.length).append(':').append(value)
            }
        }
    }

    private fun sha256(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
    }
}
