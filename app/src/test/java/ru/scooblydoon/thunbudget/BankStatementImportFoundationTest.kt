package ru.scooblydoon.thunbudget

import java.io.ByteArrayInputStream
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BankStatementImportFoundationTest {
    @Test
    fun readsSemicolonDelimitedRussianCsvAndDetectsCommonColumns() {
        val csv = """Дата операции;Описание операции;Сумма операции;Валюта;Категория
02.12.2026;Пятёрочка;−1 250,50;RUB;Супермаркеты
03.12.2026;Аптека Апрель;−349,00;RUB;Аптеки"""
        val table = BankStatementCsvReader.parse(csv)
        val mapping = BankStatementColumnDetector.detect(table.headers)

        assertEquals(';', table.delimiter)
        assertEquals(5, table.headers.size)
        assertEquals("Пятёрочка", table.rows[0][1])
        assertEquals(0, mapping.date)
        assertEquals(1, mapping.description)
        assertEquals(2, mapping.signedAmount)
        assertEquals(3, mapping.currency)
        assertTrue(mapping.hasRequiredFields)
    }

    @Test
    fun readsCommaDelimitedCsvWithoutSplittingQuotedDescriptions() {
        val csv = listOf(
            "Date,Description,Amount",
            "2026-12-01,\"Cafe, Main Street\",-12.50",
            "2026-12-02,\"Merchant \"\"Best Shop\"\"\",-25.00"
        ).joinToString("\n")
        val table = BankStatementCsvReader.parse(csv)

        assertEquals(',', table.delimiter)
        assertEquals("Cafe, Main Street", table.rows[0][1])
        assertEquals("Merchant \"Best Shop\"", table.rows[1][1])
    }

    @Test
    fun supportsQuotedFieldsContainingNewLines() {
        val csv = "Дата;Описание;Сумма\r\n2026-12-01;\"Кафе\nна углу\";-100"
        val table = BankStatementCsvReader.parse(csv)

        assertEquals(1, table.rows.size)
        assertEquals("Кафе\nна углу", table.rows[0][1])
    }

    @Test
    fun readsUtf8BomAndWindows1251Exports() {
        val utf8 = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
            "Дата;Описание;Сумма\n01.12.2026;Магнит;-500".toByteArray(StandardCharsets.UTF_8)
        val utf8Table = BankStatementCsvReader.read(ByteArrayInputStream(utf8))
        assertEquals("Дата", utf8Table.headers[0])

        val legacyBytes = "Дата;Описание;Сумма\n01.12.2026;Магнит;-500"
            .toByteArray(Charset.forName("windows-1251"))
        val legacyTable = BankStatementCsvReader.read(ByteArrayInputStream(legacyBytes))
        assertEquals("Магнит", legacyTable.rows[0][1])
    }

    @Test
    fun detectsDebitAndCreditColumnsWhenThereIsNoSignedAmountColumn() {
        val mapping = BankStatementColumnDetector.detect(
            listOf("Дата платежа", "Назначение платежа", "Списание", "Зачисление", "Валюта")
        )

        assertEquals(0, mapping.date)
        assertEquals(1, mapping.description)
        assertEquals(2, mapping.debitAmount)
        assertEquals(3, mapping.creditAmount)
        assertEquals(4, mapping.currency)
        assertTrue(mapping.hasRequiredFields)
    }

    @Test
    fun marksIncompleteColumnMappingForManualReview() {
        val mapping = BankStatementColumnDetector.detect(listOf("Дата", "Описание", "Получатель"))
        assertEquals(0, mapping.date)
        assertEquals(1, mapping.description)
        assertNull(mapping.signedAmount)
        assertFalse(mapping.hasRequiredFields)
    }

    private val defaultCategories = listOf(
        "Продукты", "Транспорт", "Жильё и ЖКХ", "Кафе и развлечения",
        "Покупки", "Здоровье", "Накопления", "Прочее"
    )

    @Test
    fun recognizesRussianSupermarketAndTransportNames() {
        assertEquals("Продукты", ExpenseAutoCategorizer.suggest("Пятёрочка 1234", defaultCategories)?.categoryName)
        assertEquals("Продукты", ExpenseAutoCategorizer.suggest("MAGNIT MOSCOW", defaultCategories)?.categoryName)
        assertEquals("Транспорт", ExpenseAutoCategorizer.suggest("Яндекс Go поездка", defaultCategories)?.categoryName)
        assertEquals("Транспорт", ExpenseAutoCategorizer.suggest("АЗС Газпромнефть", defaultCategories)?.categoryName)
    }

    @Test
    fun recognizesHealthCafeShoppingAndSavingsNames() {
        assertEquals("Здоровье", ExpenseAutoCategorizer.suggest("Аптека Апрель", defaultCategories)?.categoryName)
        assertEquals("Кафе и развлечения", ExpenseAutoCategorizer.suggest("Кофейня у дома", defaultCategories)?.categoryName)
        assertEquals("Покупки", ExpenseAutoCategorizer.suggest("Wildberries", defaultCategories)?.categoryName)
        assertEquals("Накопления", ExpenseAutoCategorizer.suggest("Пополнение вклада", defaultCategories)?.categoryName)
    }

    @Test
    fun doesNotInventOrGuessCategoryForUnknownMerchant() {
        assertNull(ExpenseAutoCategorizer.suggest("ИП Иванов перевод", defaultCategories))
    }

    @Test
    fun customUserRuleOverridesBuiltInMappingAndUsesExistingCategory() {
        val categories = defaultCategories + "Домашние животные"
        val suggestion = ExpenseAutoCategorizer.suggest(
            description = "Ветаптека Питомец",
            availableCategories = categories,
            userRules = listOf(UserCategoryKeywordRule("Домашние животные", listOf("ветаптека", "зоомагазин")))
        )

        assertEquals("Домашние животные", suggestion?.categoryName)
        assertEquals(CategorySuggestionSource.USER_RULE, suggestion?.source)
    }

    @Test
    fun doesNotReturnBuiltInSuggestionWhenItsCategoryWasRemoved() {
        assertNull(ExpenseAutoCategorizer.suggest("Пятёрочка", listOf("Транспорт", "Прочее")))
    }
}
