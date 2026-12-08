package ru.scooblydoon.thunbudget

import java.io.ByteArrayInputStream
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BankStatementImportFileReaderTest {
    private val categories = listOf(
        "Продукты", "Транспорт", "Жильё и ЖКХ", "Кафе и развлечения",
        "Покупки", "Здоровье", "Накопления", "Прочее"
    )

    @Test
    fun routesCsvIntoTheExistingNormalizedTable() {
        val table = BankStatementFileReader.read(
            ByteArrayInputStream(
                "Дата;Описание;Сумма;Валюта\n05.12.2026;Магнит;-125,50;RUB"
                    .toByteArray(StandardCharsets.UTF_8)
            ),
            displayName = "statement.csv",
            mimeType = "text/csv"
        )
        assertEquals("CSV", table.formatLabel)
        val parsed = BankStatementTransactionParser.parse(
            table, BankStatementColumnDetector.detect(table.headers), categories
        )
        assertEquals(BankStatementRowStatus.READY, parsed.rows.single().status)
        assertEquals(12_550L, parsed.rows.single().amountMinorUnits)
    }

    @Test
    fun readsOfxSgmlWithDebitCreditCurrencyAndMerchantText() {
        val ofx = """
            OFXHEADER:100
            DATA:OFXSGML
            VERSION:102
            SECURITY:NONE
            ENCODING:USASCII
            CHARSET:1251
            COMPRESSION:NONE
            OLDFILEUID:NONE
            NEWFILEUID:NONE

            <OFX>
              <BANKMSGSRSV1>
                <STMTTRNRS>
                  <STMTRS>
                    <CURDEF>RUB
                    <BANKTRANLIST>
                      <STMTTRN>
                        <TRNTYPE>DEBIT
                        <DTPOSTED>20261205120000.000[-5:EST]
                        <TRNAMT>-125.50
                        <FITID>txn-001
                        <NAME>MAGNIT &amp; CO
                        <MEMO>Покупка продуктов
                      <STMTTRN>
                        <TRNTYPE>CREDIT
                        <DTPOSTED>20261206100000.000[-5:EST]
                        <TRNAMT>8500.00
                        <FITID>txn-002
                        <NAME>Зачисление от работодателя
                    </BANKTRANLIST>
                  </STMTRS>
                </STMTTRNRS>
              </BANKMSGSRSV1>
            </OFX>
        """.trimIndent().toByteArray(Charset.forName("windows-1251"))
        val table = BankStatementFileReader.read(
            ByteArrayInputStream(ofx), "account.ofx", "application/x-ofx"
        )
        assertEquals("OFX", table.formatLabel)
        assertEquals(2, table.rows.size)
        assertEquals("2026-12-05", table.rows[0][0])
        assertEquals("MAGNIT & CO — Покупка продуктов", table.rows[0][1])
        assertEquals("Расход", table.rows[0][3])
        assertEquals("RUB", table.rows[0][4])

        val parsed = BankStatementTransactionParser.parse(
            table, BankStatementColumnDetector.detect(table.headers), categories
        )
        assertEquals(BankStatementDirection.EXPENSE, parsed.rows[0].direction)
        assertEquals(BankStatementRowStatus.READY, parsed.rows[0].status)
        assertEquals(12_550L, parsed.rows[0].amountMinorUnits)
        assertEquals(BankStatementDirection.INCOME, parsed.rows[1].direction)
        assertEquals(BankStatementRowStatus.READY, parsed.rows[1].status)
    }

    @Test
    fun ofxTransfersAreSentToReviewRatherThanImportedAsIncomeOrExpense() {
        val ofx = """
            OFXHEADER:100
            DATA:OFXSGML
            VERSION:102
            <OFX><BANKMSGSRSV1><STMTTRNRS><STMTRS><CURDEF>RUB<BANKTRANLIST>
            <STMTTRN><TRNTYPE>XFER<DTPOSTED>20261205120000<TRNAMT>-5000.00<NAME>My own account
            </BANKTRANLIST></STMTRS></STMTTRNRS></BANKMSGSRSV1></OFX>
        """.trimIndent().toByteArray(StandardCharsets.UTF_8)
        val table = BankStatementOfxReader.read(ofx)
        val parsed = BankStatementTransactionParser.parse(
            table, BankStatementColumnDetector.detect(table.headers), categories
        ).rows.single()
        assertEquals(BankStatementDirection.REVIEW, parsed.direction)
        assertEquals(BankStatementRowStatus.NEEDS_REVIEW, parsed.status)
        assertTrue(parsed.reviewReasons.contains("POSSIBLE_TRANSFER_REQUIRES_DIRECTION_REVIEW"))
    }

    @Test
    fun missingOfxCurrencyStillRequiresExplicitRubConfirmationInPreviewParser() {
        val ofx = """
            OFXHEADER:100
            DATA:OFXSGML
            VERSION:102
            <OFX><BANKMSGSRSV1><STMTTRNRS><STMTRS><BANKTRANLIST>
            <STMTTRN><TRNTYPE>DEBIT<DTPOSTED>20261205<TRNAMT>-100.00<NAME>MAGNIT
            </BANKTRANLIST></STMTRS></STMTTRNRS></BANKMSGSRSV1></OFX>
        """.trimIndent().toByteArray(StandardCharsets.UTF_8)
        val table = BankStatementOfxReader.read(ofx)
        val mapping = BankStatementColumnDetector.detect(table.headers)
        val withoutConfirmation = BankStatementTransactionParser.parse(table, mapping, categories)
        assertEquals(BankStatementRowStatus.NEEDS_REVIEW, withoutConfirmation.rows.single().status)
        assertTrue(withoutConfirmation.rows.single().reviewReasons.contains("CURRENCY_ASSUMED_RUB"))
        val confirmed = BankStatementTransactionParser.parse(
            table, mapping, categories, assumeRubWhenMissing = true
        )
        assertEquals(BankStatementRowStatus.READY, confirmed.rows.single().status)
    }

    @Test
    fun rejectsMalformedOfxWithoutTransactions() {
        val error = runCatching {
            BankStatementOfxReader.read("not an OFX statement".toByteArray(StandardCharsets.UTF_8))
        }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
    }

    @Test
    fun rejectsUnsupportedCurrenciesInOfx() {
        val ofx = """
            OFXHEADER:100
            DATA:OFXSGML
            VERSION:102
            <OFX><BANKMSGSRSV1><STMTTRNRS><STMTRS><CURDEF>USD<BANKTRANLIST>
            <STMTTRN><TRNTYPE>DEBIT<DTPOSTED>20261205<TRNAMT>-10.00<NAME>COFFEE
            </BANKTRANLIST></STMTRS></STMTTRNRS></BANKMSGSRSV1></OFX>
        """.trimIndent().toByteArray(StandardCharsets.UTF_8)
        val table = BankStatementOfxReader.read(ofx)
        val parsed = BankStatementTransactionParser.parse(
            table, BankStatementColumnDetector.detect(table.headers), categories
        )
        assertEquals(BankStatementRowStatus.INVALID, parsed.rows.single().status)
    }
}
