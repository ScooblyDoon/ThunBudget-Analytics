package ru.scooblydoon.thunbudget

import java.math.BigDecimal
import java.math.RoundingMode

/**
 * Exact monetary amount stored as an integer number of kopecks.
 *
 * Conversion to/from Double is intentionally kept at legacy boundaries only.
 * New financial calculations should use [Money] values directly.
 */
@JvmInline
value class Money(val minorUnits: Long) {

    operator fun plus(other: Money): Money =
        Money(Math.addExact(minorUnits, other.minorUnits))

    operator fun minus(other: Money): Money =
        Money(Math.subtractExact(minorUnits, other.minorUnits))

    /** Returns the exact decimal ruble representation with scale 2. */
    fun toBigDecimalRubles(): BigDecimal =
        BigDecimal.valueOf(minorUnits, KOPECKS_SCALE)

    /**
     * Temporary compatibility adapter for existing Double-based APIs.
     * Do not use the returned Double for further monetary arithmetic.
     */
    fun toLegacyRubles(): Double =
        toBigDecimalRubles().toDouble()

    companion object {
        private const val KOPECKS_SCALE = 2

        /**
         * Converts a legacy ruble value to kopecks.
         *
         * BigDecimal.valueOf uses the canonical decimal representation of the
         * Double, avoiding propagation of its binary representation noise.
         * Values are rounded to the nearest kopeck using HALF_UP.
         */
        fun fromLegacyRubles(value: Double): Money {
            require(value.isFinite()) { "Денежная сумма должна быть конечным числом." }
            return fromRublesDecimal(BigDecimal.valueOf(value))
        }

        /**
         * Parses a decimal ruble amount. Both "." and "," are accepted as the
         * fractional separator. Surrounding whitespace is ignored.
         */
        fun parseRubles(value: String): Money {
            val normalized = value.trim().replace(',', '.')
            require(normalized.isNotEmpty()) { "Денежная сумма не может быть пустой." }

            val decimal = try {
                BigDecimal(normalized)
            } catch (error: NumberFormatException) {
                throw IllegalArgumentException("Некорректный формат денежной суммы.", error)
            }

            return fromRublesDecimal(decimal)
        }

        private fun fromRublesDecimal(value: BigDecimal): Money {
            val kopecks = try {
                value
                    .movePointRight(KOPECKS_SCALE)
                    .setScale(0, RoundingMode.HALF_UP)
                    .longValueExact()
            } catch (error: ArithmeticException) {
                throw IllegalArgumentException(
                    "Денежная сумма выходит за допустимый диапазон.",
                    error
                )
            }
            return Money(kopecks)
        }
    }
}
