package ru.scooblydoon.thunbudget

import org.junit.Assert.assertEquals
import org.junit.Test

class OfflineMerchantCatalogTest {
    @Test
    fun canonicalizesNationalAndKrasnoyarskRegionalNames() {
        val pyaterochka = OfflineMerchantCatalog.findMatch("Покупка PYATEROCHKA KRASNOYARSK 125")
        val komandor = OfflineMerchantCatalog.findMatch("Оплата KOMANDOR KRASNOYARSK")

        assertEquals("Пятёрочка", pyaterochka?.canonicalName)
        assertEquals("Продукты", pyaterochka?.categoryName)
        assertEquals("Командор", komandor?.canonicalName)
        assertEquals("RU-KYA", komandor?.regionCode)
    }

    @Test
    fun pharmacyAndTransportAliasesAreMapped() {
        assertEquals("Здоровье", OfflineMerchantCatalog.findMatch("ПОКУПКА ГУБЕРНСКИЕ АПТЕКИ")?.categoryName)
        assertEquals("Транспорт", OfflineMerchantCatalog.findMatch("Оплата YANDEX GO")?.categoryName)
    }


    @Test
    fun expandedRegionalAndCityMerchantAliasesUseExistingBudgetCategories() {
        val fasol = OfflineMerchantCatalog.findMatch("Покупка ФАСОЛЬ Красноярск 740 ₽")
        val pharmacy = OfflineMerchantCatalog.findMatch("Оплата ФАРМЭКОНОМ")
        val fuel = OfflineMerchantCatalog.findMatch("Оплата КНП АЗС")
        val coffee = OfflineMerchantCatalog.findMatch("Оплата GREEN HOUSE")
        val cafe = OfflineMerchantCatalog.findMatch("Покупка ХОЧУ ПУРИ")

        assertEquals("Фасоль", fasol?.canonicalName)
        assertEquals("RU-KYA", fasol?.regionCode)
        assertEquals("Продукты", fasol?.categoryName)
        assertEquals("Здоровье", pharmacy?.categoryName)
        assertEquals("Транспорт", fuel?.categoryName)
        assertEquals("Кафе и развлечения", coffee?.categoryName)
        assertEquals("Кафе и развлечения", cafe?.categoryName)
    }

    @Test
    fun unknownTextAndInactiveMerchantDoNotCreateAMatch() {
        assertEquals(null, OfflineMerchantCatalog.findMatch("Покупка неизвестный магазин 500 ₽"))
        assertEquals(null, OfflineMerchantCatalog.findMatch("Покупка Красноярский хлеб"))
    }

    @Test
    fun aliasesAreUniqueAfterNormalization() {
        val normalized = OfflineMerchantCatalog.bundledEntries.flatMap { it.aliases }
            .map(OfflineMerchantCatalog::normalize)
        assertEquals(normalized.size, normalized.distinct().size)
    }
}
