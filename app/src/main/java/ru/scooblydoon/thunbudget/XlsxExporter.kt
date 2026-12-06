package ru.scooblydoon.thunbudget

import android.content.Context
import android.net.Uri
import java.time.LocalDate
import java.time.YearMonth
import java.time.temporal.ChronoUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

data class BudgetCategory(
    val name: String,
    val percent: Double,
    /** null keeps legacy name-based protection defaults; true/false is an explicit user choice. */
    val protectedFromRedistribution: Boolean? = null,
    /** Retain a configured share of this category when it acts as a redistribution donor. */
    val priorityCategory: Boolean = false,
    /** Minimum share of this category's planned budget that must remain available, 0..95%. */
    val minimumProtectedRemainingPercent: Double = 20.0
)
data class Expense(val id: Long, val title: String, val category: String, val amount: Double, val date: String)
private data class FormulaCell(val expression: String)

object XlsxExporter {
    fun write(
        context: Context,
        uri: Uri,
        expenses: List<Expense>,
        categories: List<BudgetCategory>,
        income: Double,
        year: Int,
        periodStart: String,
        periodEnd: String,
        periodIncome: Double,
        monthlyIncomes: Map<String, Double>,
        incomeEntries: List<IncomeEntry> = emptyList(),
        monthlyCategoryPlans: Map<String, Map<String, Double>> = emptyMap(),
        firstPeriodStartDay: Int = 9,
        firstPeriodEndDay: Int = 23,
        reportingPeriodCategoryPlan: Map<String, Double> = emptyMap(),
        budgetRedistributionTransfers: List<AppliedBudgetRedistributionTransfer> = emptyList()
    ) {
        val from = LocalDate.parse(periodStart)
        val to = LocalDate.parse(periodEnd)
        require(!to.isBefore(from)) { "Некорректные даты отчётного периода." }
        val sheets = listOf(
            "Операции" to operations(expenses),
            "Доходы" to incomes(incomeEntries),
            "Отчётный период" to periods(
                expenses, categories, income, from, to, periodIncome,
                categoryPlan = reportingPeriodCategoryPlan,
                budgetTransfers = budgetRedistributionTransfers
            ),
            "Месяцы" to months(
                expenses, categories, income, year, monthlyIncomes,
                categoryPlans = monthlyCategoryPlans,
                firstPeriodStartDay = firstPeriodStartDay,
                firstPeriodEndDay = firstPeriodEndDay,
                budgetTransfers = budgetRedistributionTransfers
            ),
            "Год по категориям" to annual(expenses, categories, income, year),
            "Переводы бюджета" to budgetMovements(budgetRedistributionTransfers),
            "Рекомендации" to recommendations(expenses, categories, income, from, to)
        )
        context.contentResolver.openOutputStream(uri)?.use { output ->
            ZipOutputStream(output).use { zip ->
                entry(zip, "[Content_Types].xml", contentTypes(sheets.size))
                entry(zip, "_rels/.rels", """<?xml version="1.0" encoding="UTF-8"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/></Relationships>""")
                entry(zip, "xl/workbook.xml", workbook(sheets))
                entry(zip, "xl/_rels/workbook.xml.rels", workbookRels(sheets.size))
                entry(zip, "xl/styles.xml", styles())
                sheets.forEachIndexed { index, pair ->
                    entry(zip, "xl/worksheets/sheet${index + 1}.xml", sheet(pair.second))
                }
            }
        } ?: error("Не удалось открыть файл Excel для записи.")
    }

    private fun operations(expenses: List<Expense>): List<List<Any>> {
        val rows = listOf(listOf<Any>("Дата", "Описание", "Категория", "Сумма, ₽")) +
            expenses.sortedBy { it.date }.map { listOf(it.date, it.title, it.category, it.amount) }
        return withTotals(rows, listOf(3))
    }

    internal fun incomes(entries: List<IncomeEntry>): List<List<Any>> {
        val rows = listOf(
            listOf<Any>("Дата", "Поступление", "Тип дохода", "Сумма, ₽", "Начало периода", "Окончание периода")
        ) + entries.sortedBy { it.date }.map { entry ->
            val type = when {
                entry.isCarryover -> "Перенос средств"
                entry.isAdditional -> "Дополнительный доход"
                entry.isLegacyAggregate -> "Перенесённый старый доход"
                else -> "Основной доход"
            }
            listOf(
                entry.date, entry.title, type, entry.amount,
                entry.periodStart, entry.periodEnd
            )
        }
        return withTotals(rows, listOf(3))
    }

    internal fun periods(
        expenses: List<Expense>,
        cats: List<BudgetCategory>,
        income: Double,
        start: LocalDate,
        end: LocalDate,
        periodIncome: Double,
        categoryPlan: Map<String, Double> = emptyMap(),
        budgetTransfers: List<AppliedBudgetRedistributionTransfer> = emptyList(),
        asOf: LocalDate = LocalDate.now()
    ): List<List<Any>> {
        require(!end.isBefore(start))
        val rows = mutableListOf<List<Any>>(
            listOf("Начало", "Окончание", "Категория", "План, ₽", "Факт, ₽", "Не выбрано, ₽", "Превышение, ₽")
        )
        cats.forEach { category ->
            val actualEnd = minOf(end, asOf)
            val fact = if (actualEnd.isBefore(start)) 0.0 else expenses.asSequence()
                .filter { it.category == category.name && it.date >= start.toString() && it.date <= actualEnd.toString() }
                .sumOf { it.amount }
            val percent = categoryPlan[category.name]
                ?.takeIf { it.isFinite() && it >= 0.0 } ?: category.percent
            val basePlan = if (periodIncome > 0.0) periodIncome * percent / 100.0
                else planned(income, percent, start, end)
            val planAdjustments = BudgetRedistributionCalculator.netAdjustments(start, end, budgetTransfers)
            val plan = (basePlan + (planAdjustments[category.name] ?: 0.0)).coerceAtLeast(0.0)
            rows.add(
                listOf(
                    start.toString(), end.toString(), category.name, plan, fact,
                    (plan - fact).coerceAtLeast(0.0), (fact - plan).coerceAtLeast(0.0)
                )
            )
        }
        return withTotals(rows, listOf(3, 4, 5, 6))
    }

    internal fun months(
        expenses: List<Expense>,
        cats: List<BudgetCategory>,
        income: Double,
        year: Int,
        monthlyIncomes: Map<String, Double>,
        asOf: LocalDate = LocalDate.now(),
        categoryPlans: Map<String, Map<String, Double>> = emptyMap(),
        firstPeriodStartDay: Int = 9,
        firstPeriodEndDay: Int = 23,
        budgetTransfers: List<AppliedBudgetRedistributionTransfer> = emptyList()
    ): List<List<Any>> {
        val cashCategories = cats.filterNot { it.name.equals("Перенос средств", ignoreCase = true) }
        val rows = mutableListOf<List<Any>>(
            listOf("Отчётный месяц", "Категория", "План, ₽", "Факт, ₽", "Не выбрано, ₽", "Превышение, ₽")
        )
        for (month in 1..12) {
            val ym = YearMonth.of(year, month)
            val cycle = ReportingPeriodCalculator.propose(ym, firstPeriodStartDay, firstPeriodEndDay)
            val from = cycle.first.start
            val cycleEnd = cycle.second.end
            val actualEnd = when {
                from.isAfter(asOf) -> from.minusDays(1)
                cycleEnd.isBefore(asOf) -> cycleEnd
                else -> asOf
            }
            val monthIncome = monthlyIncomes[ym.toString()]?.takeIf { it.isFinite() && it > 0.0 } ?: income
            val cycleBudgetAdjustments = BudgetRedistributionCalculator.netAdjustmentsForPeriods(
                listOf(cycle.first.start to cycle.first.end, cycle.second.start to cycle.second.end),
                budgetTransfers
            )
            cashCategories.forEach { category ->
                val fact = if (actualEnd.isBefore(from)) 0.0 else expenses.asSequence()
                    .filter {
                        it.category == category.name &&
                            it.date >= from.toString() && it.date <= actualEnd.toString()
                    }
                    .sumOf { it.amount }
                val basePlan = categoryPlans[ym.toString()]?.get(category.name)
                    ?.takeIf { it.isFinite() && it >= 0.0 }
                    ?: monthIncome * category.percent / 100.0
                val plan = (basePlan + (cycleBudgetAdjustments[category.name] ?: 0.0)).coerceAtLeast(0.0)
                rows.add(
                    listOf(
                        ym.toString(), category.name, plan, fact,
                        (plan - fact).coerceAtLeast(0.0), (fact - plan).coerceAtLeast(0.0)
                    )
                )
            }
        }
        return withTotals(rows, listOf(2, 3, 4, 5))
    }

    internal fun budgetMovements(transfers: List<AppliedBudgetRedistributionTransfer>): List<List<Any>> {
        val rows = mutableListOf<List<Any>>(
            listOf("Начало периода", "Конец периода", "Откуда", "Куда", "Сумма, ₽", "Время применения", "Идентификатор предложения")
        )
        transfers.sortedWith(compareBy<AppliedBudgetRedistributionTransfer> { it.periodStart }.thenBy { it.appliedAt })
            .forEach { movement ->
                rows.add(listOf(
                    movement.periodStart.toString(), movement.periodEnd.toString(),
                    movement.fromCategory, movement.toCategory, movement.amount,
                    movement.appliedAt, movement.proposalFingerprint
                ))
            }
        return rows
    }

    private fun annual(
        expenses: List<Expense>,
        cats: List<BudgetCategory>,
        income: Double,
        year: Int
    ): List<List<Any>> {
        val from = LocalDate.of(year, 1, 1)
        val to = minOf(LocalDate.now(), LocalDate.of(year, 12, 31))
        val cashCategories = cats.filterNot { it.name.equals("Перенос средств", ignoreCase = true) }
        val rows = mutableListOf<List<Any>>(
            listOf("Категория", "Доля бюджета, %", "План за год, ₽", "Факт за год, ₽", "Не выбрано, ₽", "Превышение, ₽")
        )
        cashCategories.forEach { category ->
            val fact = expenses.asSequence()
                .filter { it.category == category.name && it.date >= from.toString() && it.date <= to.toString() }
                .sumOf { it.amount }
            val plan = if (to.isBefore(from)) 0.0 else planned(income, category.percent, from, to)
            rows.add(
                listOf(
                    category.name, category.percent, plan, fact,
                    (plan - fact).coerceAtLeast(0.0), (fact - plan).coerceAtLeast(0.0)
                )
            )
        }
        return withTotals(rows, listOf(2, 3, 4, 5))
    }

    private fun recommendations(
        expenses: List<Expense>,
        cats: List<BudgetCategory>,
        income: Double,
        from: LocalDate,
        to: LocalDate,
    ): List<List<Any>> {
        val rows = mutableListOf<List<Any>>(
            listOf("Категория с превышением", "Сумма превышения, ₽", "Категория-донор", "Доступный остаток, ₽", "Рекомендуемый перенос, ₽")
        )
        val cashCategories = cats.filterNot { it.name.equals("Перенос средств", ignoreCase = true) }
        val spent = cashCategories.associate { category ->
            category.name to expenses.asSequence()
                .filter { it.category == category.name && it.date >= from.toString() && it.date <= to.toString() }
                .sumOf { it.amount }
        }
        val caps = cashCategories.associate { category ->
            category.name to planned(income, category.percent, from, to)
        }
        val donors = cashCategories.filter { (caps[it.name] ?: 0.0) > (spent[it.name] ?: 0.0) }
            .map { it.name to ((caps[it.name] ?: 0.0) - (spent[it.name] ?: 0.0)) }.toMutableList()
        cashCategories.filter { (spent[it.name] ?: 0.0) > (caps[it.name] ?: 0.0) }.forEach { over ->
            var deficit = (spent[over.name] ?: 0.0) - (caps[over.name] ?: 0.0)
            donors.toList().forEach { donor ->
                if (deficit > 0.0 && donor.first != over.name) {
                    val transfer = minOf(deficit, donor.second)
                    if (transfer > 0.0) {
                        rows.add(
                            listOf(
                                over.name, (spent[over.name] ?: 0.0) - (caps[over.name] ?: 0.0),
                                donor.first, donor.second, transfer
                            )
                        )
                        deficit -= transfer
                        val index = donors.indexOfFirst { it.first == donor.first }
                        if (index >= 0) donors[index] = donor.first to (donor.second - transfer)
                    }
                }
            }
        }
        return rows
    }

    private fun withTotals(rows: List<List<Any>>, formulaColumns: List<Int>): List<List<Any>> {
        if (rows.size <= 1) return rows
        val lastDataRow = rows.size
        val total = MutableList<Any>(rows.first().size) { "" }
        total[0] = "ИТОГО"
        formulaColumns.forEach { index ->
            val letter = col(index)
            total[index] = FormulaCell("SUM(${letter}2:${letter}${lastDataRow})")
        }
        return rows + listOf(total)
    }

    internal fun planned(income: Double, percent: Double, from: LocalDate, to: LocalDate): Double {
        if (to.isBefore(from)) return 0.0
        var day = from
        var total = 0.0
        while (!day.isAfter(to)) {
            total += income * percent / 100.0 / day.lengthOfMonth()
            day = day.plusDays(1)
        }
        return total
    }

    private fun entry(zip: ZipOutputStream, name: String, content: String) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(content.toByteArray(Charsets.UTF_8))
        zip.closeEntry()
    }

    private fun xml(value: String) = value
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;").replace("'", "&apos;")

    private fun col(number: Int): String {
        var value = number + 1
        var result = ""
        while (value > 0) {
            val remainder = (value - 1) % 26
            result = ('A'.code + remainder).toChar() + result
            value = (value - 1) / 26
        }
        return result
    }

    internal fun sheet(rows: List<List<Any>>): String = buildString {
        val columnCount = rows.maxOfOrNull { it.size } ?: 1
        val lastColumn = col(columnCount - 1)
        val widths = (0 until columnCount).map { column ->
            val longest = rows.maxOfOrNull { it.getOrNull(column)?.toString()?.length ?: 0 } ?: 10
            (longest + 2).coerceIn(10, 42)
        }
        append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?><worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetPr><pageSetUpPr fitToPage="1"/></sheetPr><dimension ref="A1:${lastColumn}${rows.size}"/><sheetViews><sheetView workbookViewId="0"><pane ySplit="1" topLeftCell="A2" activePane="bottomLeft" state="frozen"/><selection pane="bottomLeft" activeCell="A2" sqref="A2"/></sheetView></sheetViews><sheetFormatPr defaultRowHeight="18"/><cols>""")
        widths.forEachIndexed { index, width ->
            append("<col min=\"${index + 1}\" max=\"${index + 1}\" width=\"${width}.0\" customWidth=\"1\"/>")
        }
        append("</cols><sheetData>")
        rows.forEachIndexed { rowIndex, row ->
            val rowNumber = rowIndex + 1
            append("<row r=\"$rowNumber\"")
            if (rowIndex == 0) append(" ht=\"30\" customHeight=\"1\"")
            append(">")
            row.forEachIndexed { columnIndex, value ->
                val reference = col(columnIndex) + rowNumber
                val header = rows.firstOrNull()?.getOrNull(columnIndex)?.toString().orEmpty()
                val isTotalRow = row.firstOrNull() == "ИТОГО"
                val style = when {
                    rowIndex == 0 -> 1
                    isTotalRow -> 6
                    value is FormulaCell -> 6
                    value is Number && header.contains("%") -> 3
                    value is Number && header.contains("₽") -> 2
                    value is String && header in setOf("Дата", "Начало", "Окончание") -> 4
                    value is String -> 5
                    else -> 0
                }
                when (value) {
                    is FormulaCell -> append("<c r=\"$reference\" s=\"$style\"><f>${xml(value.expression)}</f></c>")
                    is Number -> append("<c r=\"$reference\" s=\"$style\"><v>${value.toDouble()}</v></c>")
                    else -> {
                        val dateSerial = if (header in setOf("Дата", "Начало", "Окончание")) {
                            runCatching {
                                ChronoUnit.DAYS.between(LocalDate.of(1899, 12, 30), LocalDate.parse(value.toString()))
                            }.getOrNull()
                        } else null
                        if (dateSerial != null) {
                            append("<c r=\"$reference\" s=\"4\"><v>$dateSerial</v></c>")
                        } else {
                            append("<c r=\"$reference\" s=\"$style\" t=\"inlineStr\"><is><t xml:space=\"preserve\">${xml(value.toString())}</t></is></c>")
                        }
                    }
                }
            }
            append("</row>")
        }
        val filterLastRow = if (rows.lastOrNull()?.firstOrNull() == "ИТОГО") rows.size - 1 else rows.size
        append("</sheetData><autoFilter ref=\"A1:$lastColumn$filterLastRow\"/><pageMargins left=\"0.25\" right=\"0.25\" top=\"0.5\" bottom=\"0.5\" header=\"0.2\" footer=\"0.2\"/><pageSetup paperSize=\"9\" orientation=\"landscape\" fitToWidth=\"1\" fitToHeight=\"0\"/></worksheet>")
    }

    internal fun styles() = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><numFmts count="2"><numFmt numFmtId="164" formatCode="#,##0.00&quot; ₽&quot;"/><numFmt numFmtId="165" formatCode="0.00&quot;%&quot;"/></numFmts><fonts count="3"><font><sz val="11"/><name val="Calibri"/></font><font><b/><color rgb="FFFFFFFF"/><sz val="11"/><name val="Calibri"/></font><font><b/><sz val="11"/><name val="Calibri"/></font></fonts><fills count="3"><fill><patternFill patternType="none"/></fill><fill><patternFill patternType="gray125"/></fill><fill><patternFill patternType="solid"><fgColor rgb="FF5145A8"/><bgColor indexed="64"/></patternFill></fill></fills><borders count="3"><border><left/><right/><top/><bottom/><diagonal/></border><border><left/><right/><top/><bottom style="thin"><color rgb="FFD7D3EA"/></bottom><diagonal/></border><border><left/><right/><top style="thin"><color rgb="FFD7D3EA"/></top><bottom/><diagonal/></border></borders><cellStyleXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0"/></cellStyleXfs><cellXfs count="7"><xf numFmtId="0" fontId="0" fillId="0" borderId="0" xfId="0"/><xf numFmtId="0" fontId="1" fillId="2" borderId="1" xfId="0" applyAlignment="1"><alignment horizontal="center" vertical="center" wrapText="1"/></xf><xf numFmtId="164" fontId="0" fillId="0" borderId="0" xfId="0" applyNumberFormat="1"/><xf numFmtId="165" fontId="0" fillId="0" borderId="0" xfId="0" applyNumberFormat="1"/><xf numFmtId="14" fontId="0" fillId="0" borderId="0" xfId="0" applyNumberFormat="1"/><xf numFmtId="0" fontId="0" fillId="0" borderId="0" xfId="0" applyAlignment="1"><alignment vertical="top" wrapText="1"/></xf><xf numFmtId="164" fontId="2" fillId="0" borderId="2" xfId="0" applyNumberFormat="1" applyAlignment="1"><alignment vertical="center" wrapText="1"/></xf></cellXfs><cellStyles count="1"><cellStyle name="Normal" xfId="0" builtinId="0"/></cellStyles></styleSheet>"""

    private fun contentTypes(count: Int) = buildString {
        append("""<?xml version="1.0" encoding="UTF-8"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/><Override PartName="/xl/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml"/>""")
        for (index in 1..count) append("<Override PartName=\"/xl/worksheets/sheet$index.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/>")
        append("</Types>")
    }

    private fun workbook(sheets: List<Pair<String, List<List<Any>>>>) = buildString {
        append("""<?xml version="1.0" encoding="UTF-8"?><workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><bookViews><workbookView/></bookViews><sheets>""")
        sheets.forEachIndexed { index, sheet ->
            append("<sheet name=\"${xml(sheet.first)}\" sheetId=\"${index + 1}\" r:id=\"rId${index + 1}\"/>")
        }
        append("</sheets><definedNames>")
        sheets.forEachIndexed { index, sheet ->
            val safeName = sheet.first.replace("'", "''")
            append("<definedName name=\"_xlnm.Print_Titles\" localSheetId=\"$index\">'$safeName'!$1:$1</definedName>")
        }
        append("</definedNames><calcPr calcMode=\"auto\" fullCalcOnLoad=\"1\" forceFullCalc=\"1\"/></workbook>")
    }

    private fun workbookRels(count: Int) = buildString {
        append("""<?xml version="1.0" encoding="UTF-8"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">""")
        for (index in 1..count) {
            append("<Relationship Id=\"rId$index\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" Target=\"worksheets/sheet$index.xml\"/>")
        }
        append("<Relationship Id=\"rId${count + 1}\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles\" Target=\"styles.xml\"/></Relationships>")
    }
}
