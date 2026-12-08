package ru.scooblydoon.thunbudget

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets

data class BankStatementCsvTable(
    val headers: List<String>,
    val rows: List<List<String>>,
    val delimiter: Char,
    val encoding: String,
    val formatLabel: String = "CSV"
)

object BankStatementCsvReader {
    private val delimiters = listOf(';', '\t', ',', '|')

    fun read(input: InputStream): BankStatementCsvTable =
        parse(decode(input.readBytes()))

    fun parse(text: String): BankStatementCsvTable {
        val content = text.removePrefix("\uFEFF").trimStart('\u0000')
        require(content.isNotBlank()) { "Файл выписки пуст." }

        val parsed = delimiters.mapNotNull { delimiter ->
            runCatching {
                val rows = parseRecords(content, delimiter)
                    .filter { row -> row.any { it.isNotBlank() } }
                if (rows.isEmpty()) return@runCatching null
                val widths = rows.map { it.size }
                val modeWidth = widths.groupingBy { it }.eachCount()
                    .maxByOrNull { it.value }?.key ?: 0
                if (modeWidth < 2) return@runCatching null
                val consistency = widths.count { it == modeWidth }
                val score = consistency * 10_000 + modeWidth * 100 + rows.size
                Triple(delimiter, rows, score)
            }.getOrNull()?.takeIf { it != null }
        }.filterNotNull()

        val best = parsed.maxByOrNull { it.third }
            ?: throw IllegalArgumentException(
                "Не удалось определить разделитель столбцов. Поддерживаются CSV с точкой с запятой, запятой или табуляцией."
            )

        val rawHeaders = best.second.first().map { it.trim().removePrefix("\uFEFF") }
        require(rawHeaders.count { it.isNotBlank() } >= 2) {
            "В выписке не найдена строка заголовков."
        }
        val width = rawHeaders.size
        val rows = best.second.drop(1).map { row ->
            if (row.size >= width) row
            else row + List(width - row.size) { "" }
        }

        return BankStatementCsvTable(
            headers = rawHeaders,
            rows = rows,
            delimiter = best.first,
            encoding = "Unicode"
        )
    }

    private fun decode(bytes: ByteArray): String {
        require(bytes.isNotEmpty()) { "Файл выписки пуст." }

        if (bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() &&
            bytes[2] == 0xBF.toByte()
        ) {
            return decodeStrict(bytes.copyOfRange(3, bytes.size), StandardCharsets.UTF_8)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return decodeStrict(bytes.copyOfRange(2, bytes.size), StandardCharsets.UTF_16LE)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return decodeStrict(bytes.copyOfRange(2, bytes.size), StandardCharsets.UTF_16BE)
        }

        return runCatching { decodeStrict(bytes, StandardCharsets.UTF_8) }
            .getOrElse { decodeStrict(bytes, Charset.forName("windows-1251")) }
    }

    private fun decodeStrict(bytes: ByteArray, charset: Charset): String =
        charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()

    private fun parseRecords(text: String, delimiter: Char): List<List<String>> {
        val records = mutableListOf<List<String>>()
        var row = mutableListOf<String>()
        val field = StringBuilder()
        var inQuotes = false
        var index = 0

        fun finishField() {
            row += field.toString().trim()
            field.setLength(0)
        }

        fun finishRow() {
            finishField()
            if (row.any { it.isNotBlank() }) records += row
            row = mutableListOf()
        }

        while (index < text.length) {
            val char = text[index]
            if (inQuotes) {
                when {
                    char == '"' && index + 1 < text.length && text[index + 1] == '"' -> {
                        field.append('"')
                        index++
                    }
                    char == '"' -> inQuotes = false
                    else -> field.append(char)
                }
            } else {
                when {
                    char == '"' && field.isBlank() -> {
                        field.setLength(0)
                        inQuotes = true
                    }
                    char == delimiter -> finishField()
                    char == '\n' -> finishRow()
                    char == '\r' -> {
                        if (index + 1 < text.length && text[index + 1] == '\n') index++
                        finishRow()
                    }
                    else -> field.append(char)
                }
            }
            index++
        }

        require(!inQuotes) { "В CSV обнаружена незакрытая кавычка." }
        if (field.isNotEmpty() || row.isNotEmpty()) finishRow()
        return records
    }
}
