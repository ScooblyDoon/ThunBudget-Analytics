package ru.scooblydoon.thunbudget

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * Single entry point for bank statement files selected by Android's document
 * picker. The byte signature takes precedence over MIME type because Android
 * document providers frequently report application/octet-stream.
 */
internal object BankStatementFileReader {
    private const val MAX_INPUT_BYTES = 20 * 1024 * 1024

    fun read(
        input: InputStream,
        displayName: String? = null,
        mimeType: String? = null
    ): BankStatementCsvTable {
        val bytes = readBounded(input, MAX_INPUT_BYTES)
        require(bytes.isNotEmpty()) { "Файл банковской выписки пуст." }

        val extension = displayName
            ?.substringAfterLast('.', "")
            ?.trim()
            ?.lowercase(Locale.ROOT)
            .orEmpty()
        val zipSignature = bytes.size >= 4 &&
            bytes[0] == 0x50.toByte() &&
            bytes[1] == 0x4B.toByte() &&
            bytes[2] in setOf(0x03.toByte(), 0x05.toByte(), 0x07.toByte()) &&
            bytes[3] in setOf(0x04.toByte(), 0x06.toByte(), 0x08.toByte())

        if (extension == "xlsx" || zipSignature ||
            mimeType.equals(
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                ignoreCase = true
            )
        ) {
            return BankStatementXlsxReader.read(ByteArrayInputStream(bytes))
        }

        val sniffText = String(bytes.copyOfRange(0, minOf(bytes.size, 4_096)), StandardCharsets.ISO_8859_1)
        val looksLikeOfx = extension == "ofx" ||
            sniffText.contains("OFXHEADER", ignoreCase = true) ||
            Regex("""(?is)<OFX(?:\s|>)""").containsMatchIn(sniffText) ||
            mimeType.equals("application/x-ofx", ignoreCase = true) ||
            mimeType.equals("application/ofx", ignoreCase = true)
        if (looksLikeOfx) return BankStatementOfxReader.read(bytes)

        if (
            extension == "csv" || extension == "txt" ||
            mimeType.equals("text/csv", ignoreCase = true) ||
            mimeType.equals("text/plain", ignoreCase = true) ||
            mimeType.equals("application/vnd.ms-excel", ignoreCase = true) ||
            mimeType.equals("application/octet-stream", ignoreCase = true) ||
            extension.isBlank()
        ) {
            return BankStatementCsvReader.read(ByteArrayInputStream(bytes))
        }

        throw IllegalArgumentException(
            "Формат файла не поддерживается. Выбери банковскую выписку CSV, XLSX или OFX."
        )
    }

    private fun readBounded(input: InputStream, limit: Int): ByteArray {
        val output = ByteArrayOutputStream(minOf(limit, 64 * 1024))
        val buffer = ByteArray(8 * 1024)
        var total = 0
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            require(total <= limit) {
                "Файл выписки превышает 20 МБ. Раздели выписку на несколько файлов."
            }
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }
}
