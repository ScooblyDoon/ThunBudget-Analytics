package ru.scooblydoon.thunbudget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.math.BigDecimal

class MoneyTest {
    @Test
    fun legacyDoubleIsConvertedToWholeKopecks() {
        assertEquals(0L, Money.fromLegacyRubles(0.0).minorUnits)
        assertEquals(1L, Money.fromLegacyRubles(0.01).minorUnits)
        assertEquals(125050L, Money.fromLegacyRubles(1250.50).minorUnits)
    }

    @Test
    fun legacyBinaryFloatingPointNoiseDoesNotChangeKopeckAmount() {
        assertEquals(30L, Money.fromLegacyRubles(0.1 + 0.2).minorUnits)
    }

    @Test
    fun legacyValuesUseHalfUpRoundingForBothSigns() {
        assertEquals(101L, Money.fromLegacyRubles(1.005).minorUnits)
        assertEquals(100L, Money.fromLegacyRubles(1.004).minorUnits)
        assertEquals(-101L, Money.fromLegacyRubles(-1.005).minorUnits)
        assertEquals(-100L, Money.fromLegacyRubles(-1.004).minorUnits)
    }

    @Test
    fun decimalStringParserAcceptsDotAndRussianComma() {
        assertEquals(123L, Money.parseRubles("1.23").minorUnits)
        assertEquals(123L, Money.parseRubles(" 1,23 ").minorUnits)
        assertEquals(100000L, Money.parseRubles("1000").minorUnits)
        assertEquals(1L, Money.parseRubles("0,005").minorUnits)
        assertEquals(-1L, Money.parseRubles("-0,005").minorUnits)
    }

    @Test
    fun exactDecimalRepresentationKeepsTwoFractionDigits() {
        assertEquals(BigDecimal("1234.56"), Money(123456L).toBigDecimalRubles())
        assertEquals(1234.56, Money(123456L).toLegacyRubles(), 0.0)
    }

    @Test
    fun additionAndSubtractionAreExact() {
        assertEquals(Money(300L), Money(125L) + Money(175L))
        assertEquals(Money(75L), Money(200L) - Money(125L))
        assertEquals(Money(-75L), Money(125L) - Money(200L))
    }

    @Test
    fun rejectsNonFiniteLegacyValues() {
        assertThrows(IllegalArgumentException::class.java) {
            Money.fromLegacyRubles(Double.NaN)
        }
        assertThrows(IllegalArgumentException::class.java) {
            Money.fromLegacyRubles(Double.POSITIVE_INFINITY)
        }
        assertThrows(IllegalArgumentException::class.java) {
            Money.fromLegacyRubles(Double.NEGATIVE_INFINITY)
        }
    }

    @Test
    fun rejectsInvalidDecimalStrings() {
        assertThrows(IllegalArgumentException::class.java) { Money.parseRubles("") }
        assertThrows(IllegalArgumentException::class.java) { Money.parseRubles("   ") }
        assertThrows(IllegalArgumentException::class.java) { Money.parseRubles("рублей") }
        assertThrows(IllegalArgumentException::class.java) { Money.parseRubles("1,2,3") }
        assertThrows(IllegalArgumentException::class.java) { Money.parseRubles("1.234,56") }
    }

    @Test
    fun rejectsAmountsOutsideLongKopeckRange() {
        assertThrows(IllegalArgumentException::class.java) {
            Money.parseRubles("92233720368547758.08")
        }
        assertThrows(IllegalArgumentException::class.java) {
            Money.parseRubles("-92233720368547758.09")
        }
        assertThrows(IllegalArgumentException::class.java) {
            Money.fromLegacyRubles(Double.MAX_VALUE)
        }
    }

    @Test
    fun additionAndSubtractionDetectLongOverflow() {
        assertThrows(ArithmeticException::class.java) {
            Money(Long.MAX_VALUE) + Money(1L)
        }
        assertThrows(ArithmeticException::class.java) {
            Money(Long.MIN_VALUE) - Money(1L)
        }
    }
}
