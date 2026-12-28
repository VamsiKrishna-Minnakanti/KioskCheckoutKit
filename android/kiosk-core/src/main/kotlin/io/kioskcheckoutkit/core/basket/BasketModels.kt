package io.kioskcheckoutkit.core.basket

import java.math.BigInteger
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class TaxRoundingMode {
    @SerialName("halfUp")
    HALF_UP,

    @SerialName("halfEven")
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
        require(taxRateBasisPoints in 0..MAX_BASIS_POINTS) {
            "taxRateBasisPoints must be in 0..$MAX_BASIS_POINTS"
        }
        require(cashRoundingIncrementMinor >= 1L) { "cashRoundingIncrementMinor must be >= 1" }
    }

    companion object {
        const val MAX_BASIS_POINTS = 100_000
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
 * Uses 64-bit minor units with overflow-safe intermediate arithmetic matching Swift's BasketCalculator.
 */
object BasketCalculator {
    private val BASIS_POINTS_SCALE = BigInteger.valueOf(10_000L)
    private val HALF_SCALE = BigInteger.valueOf(5_000L)

    fun calculate(items: List<BasketLineItem>, taxConfig: TaxConfiguration): BasketTotals {
        var subtotal = 0L
        var discountTotal = 0L
        var taxableSubtotal = 0L

        for (item in items) {
            val lineGross = saturatingMultiply(item.unitPriceMinor, item.quantity.toLong())
            val cappedDiscount = minOf(item.discountMinor, lineGross)
            val lineNet = lineGross - cappedDiscount

            subtotal = saturatingAdd(subtotal, lineGross)
            discountTotal = saturatingAdd(discountTotal, cappedDiscount)
            if (item.taxable) {
                taxableSubtotal = saturatingAdd(taxableSubtotal, lineNet)
            }
        }

        val taxTotal = computeTaxMinor(
            taxableMinor = taxableSubtotal,
            rateBasisPoints = taxConfig.taxRateBasisPoints.toLong(),
            roundingMode = taxConfig.roundingMode
        )

        val grandTotal = saturatingAdd(subtotal - discountTotal, taxTotal)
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

    /**
     * Computes tax in minor units using exact BigInteger intermediate division
     * so large subtotals never overflow Long.
     */
    fun computeTaxMinor(
        taxableMinor: Long,
        rateBasisPoints: Long,
        roundingMode: TaxRoundingMode
    ): Long {
        if (taxableMinor <= 0L || rateBasisPoints <= 0L) return 0L
        val numerator = BigInteger.valueOf(taxableMinor).multiply(BigInteger.valueOf(rateBasisPoints))
        val divAndRem = numerator.divideAndRemainder(BASIS_POINTS_SCALE)
        val quotient = divAndRem[0]
        val remainder = divAndRem[1]

        val rounded = when (roundingMode) {
            TaxRoundingMode.HALF_UP -> if (remainder >= HALF_SCALE) quotient.add(BigInteger.ONE) else quotient
            TaxRoundingMode.HALF_EVEN -> when {
                remainder > HALF_SCALE -> quotient.add(BigInteger.ONE)
                remainder < HALF_SCALE -> quotient
                else -> if (quotient.testBit(0)) quotient.add(BigInteger.ONE) else quotient
            }
        }
        return if (rounded > BigInteger.valueOf(Long.MAX_VALUE)) Long.MAX_VALUE else rounded.longValueExact()
    }

    fun roundForCash(amountMinor: Long, incrementMinor: Long): Long {
        if (incrementMinor <= 1L || amountMinor <= 0L) return amountMinor
        val remainder = amountMinor % incrementMinor
        val distanceToNext = incrementMinor - remainder
        return if (remainder >= distanceToNext) {
            saturatingAdd(amountMinor, distanceToNext)
        } else {
            amountMinor - remainder
        }
    }

    private fun saturatingAdd(lhs: Long, rhs: Long): Long = try {
        Math.addExact(lhs, rhs)
    } catch (_: ArithmeticException) {
        Long.MAX_VALUE
    }

    private fun saturatingMultiply(lhs: Long, rhs: Long): Long = try {
        Math.multiplyExact(lhs, rhs)
    } catch (_: ArithmeticException) {
        Long.MAX_VALUE
    }
}
