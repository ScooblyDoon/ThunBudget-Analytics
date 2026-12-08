package ru.scooblydoon.thunbudget

import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.zip.ZipInputStream

/**
 * Reads the first worksheet of a bank .xlsx file into the same normalized table
 * used by CSV and OFX. It understands shared strings, rich text and inline strings.
 *
 * The ZIP is never extracted to disk. Both compressed and expanded content are
 * bounded before XML parsing so an untrusted workbook cannot exhaust app memory.
 */
internal object BankStatementXlsxReader {
    private const val MAX_COMPRESSED_BYTES = 20 * 1024 * 1024
    private const val MAX_TOTAL_EXPANDED_BYTES = 40 * 1024 * 1024
    private const val MAX_ENTRY_EXPANDED_BYTES = 20 * 1024 * 1024
    private const val MAX_ZIP_ENTRIES = 5_000
    private const val OFFICE_RELATIONSHIP_NS =
        "http://schemas.openxmlformats.org/officeDocument/2006/relationships"

    fun read(input: InputStream): BankStatementCsvTable {
        val archive = readBounded(input, MAX_COMPRESSED_BYTES, "XLSX-файл слишком большой.")
        require(archive.size >= 4 &&
            archive[0] == 0x50.toByte() &&
            archive[1] == 0x4B.toByte()
        ) { "Выбранный файл не является книгой Excel XLSX." }

        val entries = linkedMapOf<String, ByteArray>()
        var expandedBytes = 0L
        var entryCount = 0
        ZipInputStream(ByteArrayInputStream(archive)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                entryCount++
                require(entryCount <= MAX_ZIP_ENTRIES) {
                    "В книге Excel слишком много элементов."
                }
                if (!entry.isDirectory) {
                    val bytes = readBounded(
                        zip,
                        minOf(
                            MAX_ENTRY_EXPANDED_BYTES.toLong(),
                            MAX_TOTAL_EXPANDED_BYTES - expandedBytes
                        ).coerceAtLeast(0L).toInt(),
                        "Распакованное содержимое XLSX превышает допустимый размер."
                    )
                    expandedBytes += bytes.size
                    val name = entry.name.replace('\\', '/')
                    if (
                        name == "xl/workbook.xml" ||
                        name == "xl/_rels/workbook.xml.rels" ||
                        name == "xl/sharedStrings.xml" ||
                        name.startsWith("xl/worksheets/") && name.endsWith(".xml")
                    ) {
                        entries[name] = bytes
                    }
                }
                zip.closeEntry()
                require(expandedBytes <= MAX_TOTAL_EXPANDED_BYTES) {
                    "Распакованное содержимое XLSX превышает допустимый размер."
                }
            }
        }

        val worksheetPath = resolveFirstWorksheet(entries)
        val worksheet = entries[worksheetPath]
            ?: error("В книге Excel не найден первый лист.")
        val sharedStrings = entries["xl/sharedStrings.xml"]?.let(::parseSharedStrings).orEmpty()
        val rawRows = parseWorksheet(worksheet, sharedStrings)
            .filter { row -> row.any(String::isNotBlank) }
        require(rawRows.isNotEmpty()) { "Первый лист Excel пуст." }

        val headerIndex = rawRows.take(20).indexOfFirst { candidate ->
            BankStatementColumnDetector.detect(candidate).hasRequiredFields
        }.takeIf { it >= 0 } ?: 0
        val headers = rawRows[headerIndex].map(String::trim)
        require(headers.count(String::isNotBlank) >= 2) {
            "В книге Excel не найдена строка заголовков."
        }
        val width = headers.size
        val rows = rawRows.drop(headerIndex + 1).map { row ->
            if (row.size >= width) row.take(width)
            else row + List(width - row.size) { "" }
        }

        return BankStatementCsvTable(
            headers = headers,
            rows = rows,
            delimiter = '\t',
            encoding = "OOXML",
            formatLabel = "XLSX"
        )
    }

    private fun resolveFirstWorksheet(entries: Map<String, ByteArray>): String {
        val fallback = "xl/worksheets/sheet1.xml"
        val workbook = entries["xl/workbook.xml"] ?: return fallback
        val firstRelationshipId = parseFirstSheetRelationshipId(workbook) ?: return fallback
        val relationships = entries["xl/_rels/workbook.xml.rels"] ?: return fallback
        val target = parseRelationshipTarget(relationships, firstRelationshipId) ?: return fallback
        val normalized = normalizeWorkbookTarget(target)
        require(normalized.startsWith("xl/worksheets/") && normalized.endsWith(".xml")) {
            "В книге Excel указан неподдерживаемый путь первого листа."
        }
        return normalized
    }

    private fun parseFirstSheetRelationshipId(bytes: ByteArray): String? {
        val parser = newSafeXmlParser(bytes)
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG && parser.name == "sheet") {
                return parser.getAttributeValue(OFFICE_RELATIONSHIP_NS, "id")
                    ?: parser.getAttributeValue(null, "r:id")
                    ?: parser.getAttributeValue(null, "id")
            }
            event = parser.next()
        }
        return null
    }

    private fun parseRelationshipTarget(bytes: ByteArray, relationshipId: String): String? {
        val parser = newSafeXmlParser(bytes)
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG && parser.name == "Relationship") {
                val id = parser.getAttributeValue(null, "Id")
                if (id == relationshipId) return parser.getAttributeValue(null, "Target")
            }
            event = parser.next()
        }
        return null
    }

    private fun normalizeWorkbookTarget(target: String): String {
        val rawSegments = if (target.startsWith("/")) {
            target.removePrefix("/").split('/')
        } else {
            ("xl/" + target).split('/')
        }
        val normalized = mutableListOf<String>()
        rawSegments.forEach { segment ->
            when (segment) {
                "", "." -> Unit
                ".." -> {
                    require(normalized.isNotEmpty()) {
                        "Путь листа Excel выходит за пределы книги."
                    }
                    normalized.removeAt(normalized.lastIndex)
                }
                else -> normalized += segment
            }
        }
        return normalized.joinToString("/")
    }

    private fun parseSharedStrings(bytes: ByteArray): List<String> {
        val parser = newSafeXmlParser(bytes)
        val values = mutableListOf<String>()
        val current = StringBuilder()
        var inString = false
        var inText = false
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> when (parser.name) {
                    "si" -> {
                        current.setLength(0)
                        inString = true
                    }
                    "t" -> if (inString) inText = true
                }
                XmlPullParser.TEXT -> if (inString && inText) current.append(parser.text)
                XmlPullParser.END_TAG -> when (parser.name) {
                    "t" -> inText = false
                    "si" -> {
                        values += current.toString()
                        inString = false
                    }
                }
            }
            event = parser.next()
        }
        return values
    }

    private fun parseWorksheet(bytes: ByteArray, sharedStrings: List<String>): List<List<String>> {
        val parser = newSafeXmlParser(bytes)
        val rows = mutableListOf<List<String>>()
        var row: MutableMap<Int, String>? = null
        var column = -1
        var nextColumn = 0
        var cellType = ""
        var value = StringBuilder()
        var inValue = false
        var inInlineText = false
        var event = parser.eventType

        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> when (parser.name) {
                    "row" -> {
                        row = linkedMapOf()
                        nextColumn = 0
                    }
                    "c" -> {
                        val reference = parser.getAttributeValue(null, "r").orEmpty()
                        column = if (reference.isBlank()) nextColumn else columnIndex(reference)
                        nextColumn = column + 1
                        cellType = parser.getAttributeValue(null, "t").orEmpty()
                        value = StringBuilder()
                    }
                    "v" -> inValue = true
                    "t" -> if (cellType == "inlineStr") inInlineText = true
                }
                XmlPullParser.TEXT -> if (inValue || inInlineText) value.append(parser.text)
                XmlPullParser.END_TAG -> when (parser.name) {
                    "v" -> inValue = false
                    "t" -> inInlineText = false
                    "c" -> {
                        val raw = value.toString()
                        val resolved = if (cellType == "s") {
                            sharedStrings.getOrNull(raw.toIntOrNull() ?: -1).orEmpty()
                        } else raw
                        if (column >= 0) row?.set(column, resolved)
                        column = -1
                        cellType = ""
                        value = StringBuilder()
                    }
                    "row" -> {
                        val current = row.orEmpty()
                        val maxColumn = current.keys.maxOrNull() ?: -1
                        rows += if (maxColumn >= 0) {
                            (0..maxColumn).map { current[it].orEmpty() }
                        } else emptyList()
                        row = null
                    }
                }
            }
            event = parser.next()
        }
        return rows
    }

    private fun columnIndex(reference: String): Int {
        val letters = reference.takeWhile { it.isLetter() }
        if (letters.isBlank()) return -1
        return letters.fold(0) { result, char ->
            result * 26 + (char.uppercaseChar() - 'A' + 1)
        } - 1
    }

    private fun newSafeXmlParser(bytes: ByteArray): XmlPullParser =
        Xml.newPullParser().apply {
            setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
            setInput(ByteArrayInputStream(bytes), "UTF-8")
        }

    private fun readBounded(input: InputStream, maxBytes: Int, message: String): ByteArray {
        require(maxBytes > 0) { message }
        val output = ByteArrayOutputStream(minOf(maxBytes, 64 * 1024))
        val buffer = ByteArray(8 * 1024)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            require(total <= maxBytes) { message }
            output.write(buffer, 0, read)
        }
        return output.toByteArray()
    }
}
