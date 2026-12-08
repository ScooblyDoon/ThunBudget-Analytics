package ru.scooblydoon.thunbudget

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.time.LocalDate
import java.util.Locale

/**
 * Converts OFX bank statement transactions into the shared table consumed by
 * the existing column detector, parser, duplicate checks and Room writer.
 *
 * The reader handles OFX SGML (1.x, where scalar tags commonly have no closing
 * tag) and XML-like OFX 2.x. It does not write to the financial database.
 */
internal object BankStatementOfxReader {
    fun read(input: InputStream): BankStatementCsvTable = read(input.readBytes())

    fun read(bytes: ByteArray): BankStatementCsvTable {
        require(bytes.isNotEmpty()) { "OFX-файл пуст." }
        val text = decode(bytes)
        require(
            text.contains("OFXHEADER", ignoreCase = true) ||
                Regex("""(?is)<OFX(?:\s|>)""").containsMatchIn(text)
        ) { "Выбранный файл не похож на банковскую выписку OFX." }

        val currency = firstTagValue(text, "CURDEF")
        val blocks = Regex(
            """(?is)<STMTTRN(?:\s[^>]*)?>(.*?)(?=</STMTTRN\s*>|<STMTTRN\b|</BANKTRANLIST\s*>|\z)"""
        ).findAll(text).map { it.groupValues[1] }.toList()
        require(blocks.isNotEmpty()) {
            "В OFX-файле не найдены банковские операции (STMTTRN)."
        }

        val rows = blocks.map { block ->
            val rawDate = firstTagValue(block, "DTPOSTED")
                ?: firstTagValue(block, "DTUSER")
                ?: firstTagValue(block, "DTAVAIL")
            val date = rawDate?.let(::normalizeOfxDate).orEmpty()
            val amount = firstTagValue(block, "TRNAMT").orEmpty()
            val transactionType = normalizeTransactionType(
                firstTagValue(block, "TRNTYPE").orEmpty()
            )
            val name = firstTagValue(block, "NAME").orEmpty()
            val memo = firstTagValue(block, "MEMO").orEmpty()
            val payee = firstTagValue(block, "PAYEE").orEmpty()
            val descriptionParts = listOf(name.ifBlank { payee }, memo)
                .filter(String::isNotBlank)
                .distinct()
            val description = descriptionParts.joinToString(" — ")
            listOf(date, description, amount, transactionType, currency.orEmpty())
        }

        return BankStatementCsvTable(
            headers = listOf(
                "Дата операции",
                "Описание операции",
                "Сумма операции",
                "Тип операции",
                "Валюта"
            ),
            rows = rows,
            delimiter = '\t',
            encoding = detectEncodingLabel(bytes),
            formatLabel = "OFX"
        )
    }

    private fun firstTagValue(source: String, tag: String): String? {
        val pattern = Regex("(?is)<" + Regex.escape(tag) + "(?:\\s[^>]*)?>([^<]*)")
        return pattern.find(source)?.groupValues?.getOrNull(1)
            ?.trim()
            ?.takeIf(String::isNotBlank)
            ?.let(::decodeEntities)
    }

    private fun normalizeOfxDate(raw: String): String? {
        val match = Regex("""^(\d{4})(\d{2})(\d{2})""").find(raw.trim())
            ?: return null
        return runCatching {
            LocalDate.of(
                match.groupValues[1].toInt(),
                match.groupValues[2].toInt(),
                match.groupValues[3].toInt()
            ).toString()
        }.getOrNull()
    }

    private fun normalizeTransactionType(raw: String): String =
        when (raw.trim().uppercase(Locale.ROOT)) {
            "XFER", "TRANSFER", "INTTRN" -> "Перевод"
            "DEBIT", "CHECK", "PAYMENT", "POS", "ATM", "CASH", "FEE", "SRVCHG" -> "Расход"
            "CREDIT", "DEP", "DIRECTDEP", "INT", "INTR", "DIV", "INTEREST", "PAYROLL" -> "Доход"
            else -> raw.trim()
        }

    private fun decodeEntities(value: String): String {
        var result = value
            .replace("&amp;", "&", ignoreCase = true)
            .replace("&lt;", "<", ignoreCase = true)
            .replace("&gt;", ">", ignoreCase = true)
            .replace("&quot;", "\"", ignoreCase = true)
            .replace("&apos;", "'", ignoreCase = true)
        result = Regex("""&#(x[0-9a-fA-F]+|\d+);""").replace(result) { match ->
            runCatching {
                val code = match.groupValues[1]
                val valuePoint = if (code.startsWith("x", true)) {
                    code.drop(1).toInt(16)
                } else code.toInt()
                String(Character.toChars(valuePoint))
            }.getOrDefault(match.value)
        }
        return result.trim()
    }

    private fun decode(bytes: ByteArray): String {
        if (bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() &&
            bytes[2] == 0xBF.toByte()
        ) {
            return decodeStrict(bytes.copyOfRange(3, bytes.size), StandardCharsets.UTF_8)
        }
        val header = String(bytes.copyOfRange(0, minOf(bytes.size, 2_048)), StandardCharsets.ISO_8859_1)
        val charsetName = Regex("""(?im)^\s*CHARSET\s*:\s*([^\r\n]+)""")
            .find(header)?.groupValues?.getOrNull(1)?.trim()?.uppercase(Locale.ROOT)
        val charset = when (charsetName) {
            "1251", "WINDOWS-1251", "CP1251" -> Charset.forName("windows-1251")
            "65001", "UTF-8" -> StandardCharsets.UTF_8
            "UNICODE", "UTF-16", "UTF-16LE" -> StandardCharsets.UTF_16LE
            else -> runCatching { charsetName?.let(Charset::forName) }.getOrNull()
                ?: StandardCharsets.UTF_8
        }
        return runCatching { decodeStrict(bytes, charset) }
            .getOrElse {
                runCatching { decodeStrict(bytes, Charset.forName("windows-1251")) }
                    .getOrElse { String(bytes, StandardCharsets.ISO_8859_1) }
            }
    }

    private fun decodeStrict(bytes: ByteArray, charset: Charset): String =
        charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()

    private fun detectEncodingLabel(bytes: ByteArray): String {
        val header = String(bytes.copyOfRange(0, minOf(bytes.size, 2_048)), StandardCharsets.ISO_8859_1)
        val name = Regex("""(?im)^\s*CHARSET\s*:\s*([^\r\n]+)""")
            .find(header)?.groupValues?.getOrNull(1)?.trim()
        return name?.let { "OFX $it" } ?: "OFX"
    }
}
