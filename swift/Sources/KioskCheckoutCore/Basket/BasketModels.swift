import Foundation

public enum TaxRoundingMode: String, Sendable, Codable, Equatable {
    case halfUp
    case halfEven
}

public struct TaxConfiguration: Sendable, Codable, Equatable {
    public static let maxBasisPoints: Int = 100_000

    /// Tax rate expressed in basis points (10_000 = 100%, 825 = 8.25%).
    public let taxRateBasisPoints: Int
    public let roundingMode: TaxRoundingMode
    /// Cash-only rounding increment in minor units (e.g., 1 for US, 5 for Canada Swedish rounding).
    public let cashRoundingIncrementMinor: Int64

    public init(
        taxRateBasisPoints: Int,
        roundingMode: TaxRoundingMode = .halfUp,
        cashRoundingIncrementMinor: Int64 = 1
    ) {
        self.taxRateBasisPoints = min(max(0, taxRateBasisPoints), Self.maxBasisPoints)
        self.roundingMode = roundingMode
        self.cashRoundingIncrementMinor = max(1, cashRoundingIncrementMinor)
    }
}

public struct BasketLineItem: Sendable, Codable, Equatable {
    public let sku: String
    public let name: String
    public let unitPriceMinor: Int64
    public let quantity: Int
    public let discountMinor: Int64
    public let taxable: Bool

    public init(
        sku: String,
        name: String,
        unitPriceMinor: Int64,
        quantity: Int = 1,
        discountMinor: Int64 = 0,
        taxable: Bool = true
    ) {
        self.sku = sku
        self.name = name
        self.unitPriceMinor = max(0, unitPriceMinor)
        self.quantity = max(0, quantity)
        self.discountMinor = max(0, discountMinor)
        self.taxable = taxable
    }
}

public struct BasketTotals: Sendable, Codable, Equatable {
    public let subtotalMinor: Int64
    public let discountTotalMinor: Int64
    public let taxableSubtotalMinor: Int64
    public let taxTotalMinor: Int64
    public let grandTotalMinor: Int64
    public let cashTotalMinor: Int64

    public init(
        subtotalMinor: Int64,
        discountTotalMinor: Int64,
        taxableSubtotalMinor: Int64,
        taxTotalMinor: Int64,
        grandTotalMinor: Int64,
        cashTotalMinor: Int64
    ) {
        self.subtotalMinor = subtotalMinor
        self.discountTotalMinor = discountTotalMinor
        self.taxableSubtotalMinor = taxableSubtotalMinor
        self.taxTotalMinor = taxTotalMinor
        self.grandTotalMinor = grandTotalMinor
        self.cashTotalMinor = cashTotalMinor
    }

    public static let zero = BasketTotals(
        subtotalMinor: 0,
        discountTotalMinor: 0,
        taxableSubtotalMinor: 0,
        taxTotalMinor: 0,
        grandTotalMinor: 0,
        cashTotalMinor: 0
    )
}

/// Deterministic integer-only basket, tax, and cash-rounding engine.
/// Uses 64-bit minor units with overflow-safe intermediate arithmetic.
public enum BasketCalculator {
    private static let basisPointsScale: Int64 = 10_000

    public static func calculate(
        items: [BasketLineItem],
        taxConfig: TaxConfiguration
    ) -> BasketTotals {
        var subtotal: Int64 = 0
        var discountTotal: Int64 = 0
        var taxableSubtotal: Int64 = 0

        for item in items {
            let lineGross = saturatingMultiply(item.unitPriceMinor, Int64(item.quantity))
            let cappedDiscount = min(item.discountMinor, lineGross)
            let lineNet = lineGross - cappedDiscount

            subtotal = saturatingAdd(subtotal, lineGross)
            discountTotal = saturatingAdd(discountTotal, cappedDiscount)
            if item.taxable {
                taxableSubtotal = saturatingAdd(taxableSubtotal, lineNet)
            }
        }

        let taxTotal = computeTaxMinor(
            taxableMinor: taxableSubtotal,
            rateBasisPoints: Int64(taxConfig.taxRateBasisPoints),
            roundingMode: taxConfig.roundingMode
        )

        let grandTotal = saturatingAdd(subtotal - discountTotal, taxTotal)
        let cashTotal = roundForCash(
            amountMinor: grandTotal,
            incrementMinor: taxConfig.cashRoundingIncrementMinor
        )

        return BasketTotals(
            subtotalMinor: subtotal,
            discountTotalMinor: discountTotal,
            taxableSubtotalMinor: taxableSubtotal,
            taxTotalMinor: taxTotal,
            grandTotalMinor: grandTotal,
            cashTotalMinor: cashTotal
        )
    }

    /// Computes tax in minor units using full-width 128-bit intermediate multiplication
    /// so large basket subtotals never overflow `Int64`.
    public static func computeTaxMinor(
        taxableMinor: Int64,
        rateBasisPoints: Int64,
        roundingMode: TaxRoundingMode
    ) -> Int64 {
        guard taxableMinor > 0, rateBasisPoints > 0 else { return 0 }
        let fullProduct = taxableMinor.multipliedFullWidth(by: rateBasisPoints)
        let (quotient, remainder) = basisPointsScale.dividingFullWidth(fullProduct)
        let half = basisPointsScale / 2

        switch roundingMode {
        case .halfUp:
            return remainder >= half ? saturatingAdd(quotient, 1) : quotient
        case .halfEven:
            if remainder > half {
                return saturatingAdd(quotient, 1)
            } else if remainder < half {
                return quotient
            } else {
                return (quotient % 2 == 0) ? quotient : saturatingAdd(quotient, 1)
            }
        }
    }

    public static func roundForCash(amountMinor: Int64, incrementMinor: Int64) -> Int64 {
        guard incrementMinor > 1, amountMinor > 0 else { return amountMinor }
        let remainder = amountMinor % incrementMinor
        let distanceToNext = incrementMinor - remainder
        if remainder >= distanceToNext {
            return saturatingAdd(amountMinor, distanceToNext)
        } else {
            return amountMinor - remainder
        }
    }

    private static func saturatingAdd(_ lhs: Int64, _ rhs: Int64) -> Int64 {
        let (result, overflow) = lhs.addingReportingOverflow(rhs)
        return overflow ? Int64.max : result
    }

    private static func saturatingMultiply(_ lhs: Int64, _ rhs: Int64) -> Int64 {
        let (result, overflow) = lhs.multipliedReportingOverflow(by: rhs)
        return overflow ? Int64.max : result
    }
}
