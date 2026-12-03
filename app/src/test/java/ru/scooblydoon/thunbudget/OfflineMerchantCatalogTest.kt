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
    fun unknownTextDoesNotCreateAMerchantMatch() {
        assertEquals(null, OfflineMerchantCatalog.findMatch("Покупка неизвестный магазин 500 ₽"))
    }
}
