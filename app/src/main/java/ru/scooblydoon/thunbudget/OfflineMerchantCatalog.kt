package ru.scooblydoon.thunbudget

import android.content.Context
import org.json.JSONObject
import java.text.Normalizer
import java.util.Locale

/** Offline merchant aliases; the bundled regional seed is intentionally not an exhaustive POI register. */
internal object OfflineMerchantCatalog {
    data class Entry(
        val canonicalName: String,
        val categoryName: String,
        val aliases: List<String>,
        val regionCode: String = "RU"
    )

    val bundledEntries: List<Entry> = listOf(
        Entry("Академия кофе", "Кафе и развлечения", listOf("академия кофе", "akademiya kofe", "academy coffee")),
        Entry("Аллея", "Продукты", listOf("аллея", "alleya"), "RU-KYA"),
        Entry("Аптека от склада", "Здоровье", listOf("аптека от склада", "от склада аптека"), "RU-KYA"),
        Entry("Ашан", "Продукты", listOf("ашан", "auchan")),
        Entry("Батон", "Продукты", listOf("батон", "baton"), "RU-KYA"),
        Entry("БигСи", "Продукты", listOf("бигси", "bigsi", "big c", "bigc"), "RU-KYA"),
        Entry("Бодрый день", "Кафе и развлечения", listOf("бодрый день", "bodry den", "bodryi den", "bodryy den")),
        Entry("Газпромнефть", "Транспорт", listOf("газпромнефть", "gazpromneft")),
        Entry("Генацвале", "Кафе и развлечения", listOf("генатцвале", "генацвале", "genatcvale"), "RU-KYA"),
        Entry("Губернские аптеки", "Здоровье", listOf("губернские аптеки", "gubernskie apteki"), "RU-KYA"),
        Entry("Детский мир", "Покупки", listOf("детский мир", "detskiy mir")),
        Entry("Дикси", "Продукты", listOf("дикси", "dixy")),
        Entry("Живика", "Здоровье", listOf("живика", "zhivika"), "RU-KYA"),
        Entry("КинзаЗа", "Кафе и развлечения", listOf("кинзаза", "кинза за", "kinzaza"), "RU-KYA"),
        Entry("Командор", "Продукты", listOf("командор", "commandor", "komandor"), "RU-KYA"),
        Entry("Красноярскнефтепродукт", "Транспорт", listOf("красноярскнефтепродукт", "krasnoyarsknefteprodukt", "кнп", "knp", "кнп азс"), "RU-KYA"),
        Entry("Красный Яр", "Продукты", listOf("красный яр", "красныйяр", "krasyar"), "RU-KYA"),
        Entry("Лента", "Продукты", listOf("лента", "lenta")),
        Entry("Лукойл", "Транспорт", listOf("лукойл", "lukoil")),
        Entry("М.Видео", "Покупки", listOf("м видео", "mvideo")),
        Entry("Магнит", "Продукты", listOf("магнит", "magnit")),
        Entry("МЕТРО", "Продукты", listOf("metro cash carry", "metro c&c", "метро кэш энд кэрри", "метро кэш энд керри")),
        Entry("Окей", "Продукты", listOf("окей", "о кей", "okey")),
        Entry("Перекрёсток", "Продукты", listOf("перекресток", "perekrestok")),
        Entry("Перцы", "Кафе и развлечения", listOf("перцы", "перцы ресторан"), "RU-KYA"),
        Entry("Перчини", "Кафе и развлечения", listOf("перчини", "perchini")),
        Entry("Пион-фарма", "Здоровье", listOf("пион фарма", "pion pharma"), "RU-KYA"),
        Entry("Провинция Солгон", "Продукты", listOf("провинция солгон", "провинция24", "provinciya24", "solgon", "солгон"), "RU-KYA"),
        Entry("Пятёрочка", "Продукты", listOf("пятерочка", "pyaterochka")),
        Entry("Роснефть", "Транспорт", listOf("роснефть", "rosneft")),
        Entry("Русский Разгуляйка", "Продукты", listOf("разгуляйка", "русский разгуляйка", "razgulyayka"), "RU-KYA"),
        Entry("Светофор", "Продукты", listOf("светофор", "svetofor")),
        Entry("ФАРМЭКОНОМ", "Здоровье", listOf("фармеконом", "фармэконом", "pharmeconom", "farmekonom")),
        Entry("Фасоль", "Продукты", listOf("фасоль", "fasol", "fasol market"), "RU-KYA"),
        Entry("Хороший", "Продукты", listOf("хороший", "магазин хороший"), "RU-KYA"),
        Entry("Хочу Пури", "Кафе и развлечения", listOf("хочу пури", "hochu puri", "khachu puri")),
        Entry("Чижик", "Продукты", listOf("чижик", "chizhik")),
        Entry("Чистые Луга", "Продукты", listOf("чистые луга", "chistye luga"), "RU-KYA"),
        Entry("Эльсити", "Покупки", listOf("эльсити", "elcity", "elsiti"), "RU-KYA"),
        Entry("Яндекс Go", "Транспорт", listOf("яндекс go", "yandex go", "яндекс такси", "yandex taxi")),
        Entry("Ярче", "Продукты", listOf("ярче", "yarche"), "RU-KYA"),
        Entry("DNS", "Покупки", listOf("dns", "днс")),
        Entry("Fix Price", "Покупки", listOf("fix price", "фикс прайс")),
        Entry("Green House", "Кафе и развлечения", listOf("green house", "greenhouse", "грин хаус", "гринхаус"), "RU-KYA"),
        Entry("Kula Bar", "Кафе и развлечения", listOf("kula bar", "кула бар"), "RU-KYA"),
        Entry("Ozon", "Покупки", listOf("ozon", "озон")),
        Entry("Travelers Coffee", "Кафе и развлечения", listOf("travelers coffee", "travellers coffee", "трэвелерс кофе", "тревелерс кофе")),
        Entry("Wildberries", "Покупки", listOf("wildberries", "wildberries ru", "вайлдберриз"))
    )

    @Volatile private var cachedEntries: List<Entry>? = null

    /** Reads the versioned JSON asset once per process; the Kotlin seed remains a safe fallback. */
    fun load(context: Context): List<Entry> {
        cachedEntries?.let { return it }
        return synchronized(this) {
            cachedEntries ?: runCatching {
                val json = context.applicationContext.assets.open("merchant_catalog.json")
                    .bufferedReader(Charsets.UTF_8).use { it.readText() }
                val root = JSONObject(json)
                val rows = root.optJSONArray("entries") ?: return@runCatching emptyList<Entry>()
                buildList {
                    for (i in 0 until rows.length()) {
                        val row = rows.optJSONObject(i) ?: continue
                        val canonical = row.optString("canonicalName").trim()
                        val category = row.optString("categoryName").trim()
                        val aliasRows = row.optJSONArray("aliases") ?: continue
                        val aliases = buildList {
                            for (j in 0 until aliasRows.length()) {
                                aliasRows.optString(j).trim().takeIf(String::isNotBlank)?.let(::add)
                            }
                        }.distinct()
                        if (canonical.isNotBlank() && category.isNotBlank() && aliases.isNotEmpty()) {
                            add(Entry(canonical, category, aliases, row.optString("regionCode", "RU").ifBlank { "RU" }))
                        }
                    }
                }
            }.getOrNull()?.takeIf { it.isNotEmpty() }?.also { cachedEntries = it }
                ?: bundledEntries.also { cachedEntries = it }
        }
    }

    fun findMatch(
        description: String,
        merchant: String? = null,
        entries: List<Entry> = cachedEntries ?: bundledEntries
    ): Entry? {
        val normalizedText = normalize(listOfNotNull(merchant, description).joinToString(" "))
        if (normalizedText.isBlank()) return null
        return entries.asSequence()
            .flatMap { entry -> entry.aliases.asSequence().map { alias -> entry to alias } }
            .filter { (_, alias) -> containsPhrase(normalizedText, normalize(alias)) }
            .maxByOrNull { (_, alias) -> normalize(alias).length }
            ?.first
    }

    internal fun normalize(value: String): String =
        Normalizer.normalize(value.lowercase(Locale.ROOT).replace('ё', 'е'), Normalizer.Form.NFKC)
            .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
            .trim()
            .replace(Regex("\\s+"), " ")

    private fun containsPhrase(text: String, phrase: String): Boolean =
        phrase.isNotBlank() && " $text ".contains(" $phrase ")
}
