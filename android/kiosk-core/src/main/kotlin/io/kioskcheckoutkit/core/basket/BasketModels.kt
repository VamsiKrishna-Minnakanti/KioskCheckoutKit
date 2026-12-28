package io.kioskcheckoutkit.core.basket

import kotlinx.serialization.Serializable

@Serializable
enum class TaxRoundingMode {
    HALF_UP,
    HALF_EVEN
}

@Serializable
data class TaxConfiguration(
    /** Tax rate expressed in basis points (10_000 = 100%, 825 = 8.25%). */
    val taxRateBasisPoints: Int,
    val roundingMode: TaxRoundingMode = TaxRoundingMode.HALF_UP,
    /** Cash-only rounding increment in minor units (e.g., 1 for US, 5 for Canada Swedish rounding). */
    val cashRoundingIncrementMinor: Long = 1L
) {
    init {
        require(taxRateBasisPoints >= 0) { "taxRateBasisPoints must be non-negative" }
        require(cashRoundingIncrementMinor >= 1L) { "cashRoundingIncrementMinor must be >= 1" }
    }
}

@Serializable
data class BasketLineItem(
    val sku: String,
    val name: String,
    val unitPriceMinor: Long,
    val quantity: Int = 1,
    val discountMinor: Long = 0L,
    val taxable: Boolean = true
) {
    init {
        require(unitPriceMinor >= 0L) { "unitPriceMinor must be non-negative" }
        require(quantity >= 0) { "quantity must be non-negative" }
        require(discountMinor >= 0L) { "discountMinor must be non-negative" }
    }
}

@Serializable
data class BasketTotals(
    val subtotalMinor: Long,
    val discountTotalMinor: Long,
    val taxableSubtotalMinor: Long,
    val taxTotalMinor: Long,
    val grandTotalMinor: Long,
    val cashTotalMinor: Long
) {
    companion object {
        val ZERO = BasketTotals(
            subtotalMinor = 0L,
            discountTotalMinor = 0L,
            taxableSubtotalMinor = 0L,
            taxTotalMinor = 0L,
            grandTotalMinor = 0L,
            cashTotalMinor = 0L
        )
    }
}

/**
 * Deterministic integer-only basket, tax, and cash-rounding engine.
 * Uses 64-bit minor units to eliminate IEEE-754 floating-point drift across platforms.
 */
object BasketCalculator {
    private const val BASIS_POINTS_SCALE = 10_000L

    fun calculate(items: List<BasketLineItem>, taxConfig: TaxConfiguration): BasketTotals {
        var subtotal = 0L
        var discountTotal = 0L
        var taxableSubtotal = 0L

        for (item in items) {
            val lineGross = item.unitPriceMinor * item.quantity.toLong()
            val cappedDiscount = minOf(item.discountMinor, lineGross)
            val lineNet = lineGross - cappedDiscount

            subtotal += lineGross
            discountTotal += cappedDiscount
            if (item.taxable) {
                taxableSubtotal += lineNet
            }
        }

        val taxTotal = computeTaxMinor(
            taxableMinor = taxableSubtotal,
            rateBasisPoints = taxConfig.taxRateBasisPoints.toLong(),
            roundingMode = taxConfig.roundingMode
        )

        val grandTotal = (subtotal - discountTotal) + taxTotal
        val cashTotal = roundForCash(
            amountMinor = grandTotal,
            incrementMinor = taxConfig.cashRoundingIncrementMinor
        )

        return BasketTotals(
            subtotalMinor = subtotal,
            discountTotalMinor = discountTotal,
            taxableSubtotalMinor = taxableSubtotal,
            taxTotalMinor = taxTotal,
            grandTotalMinor = grandTotal,
            cashTotalMinor = cashTotal
        )
    }

    fun computeTaxMinor(
        taxableMinor: Long,
        rateBasisPoints: Long,
        roundingMode: TaxRoundingMode
    ): Long {
        if (taxableMinor <= 0L || rateBasisPoints <= 0L) return 0L
        val numerator = taxableMinor * rateBasisPoints
        val quotient = numerator / BASIS_POINTS_SCALE
        val remainder = numerator % BASIS_POINTS_SCALE
        val half = BASIS_POINTS_SCALE / 2L

        return when (roundingMode) {
            TaxRoundingMode.HALF_UP -> if (remainder >= half) quotient + 1L else quotient
            TaxRoundingMode.HALF_EVEN -> when {
                remainder > half -> quotient + 1L
                remainder < half -> quotient
                else -> if (quotient % 2L == 0L) quotient else quotient + 1L
            }
        }
    }

    fun roundForCash(amountMinor: Long, incrementMinor: Long): Long {
        if (incrementMinor <= 1L || amountMinor <= 0L) return amountMinor
        val remainder = amountMinor % incrementMinor
        return if (remainder * 2L >= incrementMinor) {
            amountMinor + (incrementMinor - remainder)
        } else {
            amountMinor - remainder
        }
    }
}
