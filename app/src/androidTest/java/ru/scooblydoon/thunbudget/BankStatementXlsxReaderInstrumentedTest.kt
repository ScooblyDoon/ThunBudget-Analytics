package ru.scooblydoon.thunbudget

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BankStatementXlsxReaderInstrumentedTest {
    @Test
    fun readsFirstWorkbookSheetWithSharedAndInlineStringsAndKeepsDecimalAmounts() {
        val archive = xlsxArchive(
            workbook = """<?xml version="1.0" encoding="UTF-8"?>
                <workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"
                    xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
                    <sheets><sheet name="Выписка" sheetId="2" r:id="rId3"/></sheets>
                </workbook>""",
            relationships = """<?xml version="1.0" encoding="UTF-8"?>
                <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                    <Relationship Id="rId3" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet"
                        Target="worksheets/sheet2.xml"/>
                </Relationships>""",
            sharedStrings = """<?xml version="1.0" encoding="UTF-8"?>
                <sst xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
                    <si><t>Дата операции</t></si>
                    <si><t>Описание операции</t></si>
                    <si><t>Сумма операции</t></si>
                    <si><t>Валюта</t></si>
                    <si><t>Тип операции</t></si>
                    <si><t>Пятёрочка</t></si>
                    <si><t>RUB</t></si>
                    <si><t>Расход</t></si>
                </sst>""",
            sheet = """<?xml version="1.0" encoding="UTF-8"?>
                <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
                    <sheetData>
                        <row r="1">
                            <c r="A1" t="s"><v>0</v></c>
                            <c r="B1" t="s"><v>1</v></c>
                            <c r="C1" t="s"><v>2</v></c>
                            <c r="D1" t="s"><v>3</v></c>
                            <c r="E1" t="s"><v>4</v></c>
                        </row>
                        <row r="2">
                            <c r="A2"><v>46361</v></c>
                            <c r="B2" t="s"><v>5</v></c>
                            <c r="C2"><v>-125.50</v></c>
                            <c r="D2" t="s"><v>6</v></c>
                            <c r="E2" t="s"><v>7</v></c>
                        </row>
                        <row r="3">
                            <c r="A3" t="inlineStr"><is><t>2026-12-06</t></is></c>
                            <c r="B3" t="inlineStr"><is><t>Кафе у дома</t></is></c>
                            <c r="C3"><v>-250.75</v></c>
                            <c r="D3" t="inlineStr"><is><t>RUB</t></is></c>
                            <c r="E3" t="inlineStr"><is><t>Расход</t></is></c>
                        </row>
                    </sheetData>
                </worksheet>"""
        )
        val table = BankStatementXlsxReader.read(ByteArrayInputStream(archive))
        assertEquals("XLSX", table.formatLabel)
        assertEquals(
            listOf("Дата операции", "Описание операции", "Сумма операции", "Валюта", "Тип операции"),
            table.headers
        )
        assertEquals(2, table.rows.size)
        assertEquals("-125.50", table.rows[0][2])
        assertEquals("2026-12-06", table.rows[1][0])

        val parsed = BankStatementTransactionParser.parse(
            table,
            BankStatementColumnDetector.detect(table.headers),
            listOf("Продукты", "Кафе и развлечения", "Транспорт")
        )
        assertEquals(12550L, parsed.rows[0].amountMinorUnits)
        assertEquals(BankStatementDirection.EXPENSE, parsed.rows[0].direction)
        assertEquals(25075L, parsed.rows[1].amountMinorUnits)
        assertEquals(BankStatementDirection.EXPENSE, parsed.rows[1].direction)
        assertEquals(BankStatementRowStatus.READY, parsed.rows[0].status)
    }

    @Test
    fun rejectsMalformedWorkbookRelationshipsThatEscapeTheWorkbook() {
        val archive = xlsxArchive(
            workbook = """<workbook xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet r:id="rId1"/></sheets></workbook>""",
            relationships = """<Relationships><Relationship Id="rId1" Target="../outside.xml"/></Relationships>""",
            sharedStrings = null,
            sheet = """<worksheet><sheetData><row r="1"><c r="A1" t="inlineStr"><is><t>Date</t></is></c></row></sheetData></worksheet>"""
        )
        val error = runCatching {
            BankStatementXlsxReader.read(ByteArrayInputStream(archive))
        }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
    }

    private fun xlsxArchive(
        workbook: String,
        relationships: String,
        sharedStrings: String?,
        sheet: String
    ): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            fun add(path: String, content: String) {
                zip.putNextEntry(ZipEntry(path))
                zip.write(content.toByteArray(StandardCharsets.UTF_8))
                zip.closeEntry()
            }
            add("xl/workbook.xml", workbook)
            add("xl/_rels/workbook.xml.rels", relationships)
            sharedStrings?.let { add("xl/sharedStrings.xml", it) }
            add("xl/worksheets/sheet2.xml", sheet)
        }
        return output.toByteArray()
    }
}
