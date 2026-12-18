package com.exchange.core.market

import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity

/** 보관된 승인과 매칭 결과를 재생할 때도 같은 코드에는 같은 호가표와 주문 한도를 적용한다. */
enum class OrderPolicy(
    val code: Int,
    val quoteAssetId: AssetId,
    val quoteAssetScale: Int,
    val minimumAmount: Amount,
    val maximumAmount: Amount,
    bands: List<PriceTickBand>,
) {
    KRW_V1(
        code = 1,
        quoteAssetId = AssetId("KRW"),
        quoteAssetScale = 8,
        minimumAmount = Amount(500_000_000_000),
        maximumAmount = Amount(100_000_000_000_000_000),
        bands =
            listOf(
                PriceTickBand(1, 1),
                PriceTickBand(1_000, 10),
                PriceTickBand(10_000, 100),
                PriceTickBand(100_000, 1_000),
                PriceTickBand(1_000_000, 10_000),
                PriceTickBand(10_000_000, 100_000),
                PriceTickBand(100_000_000, 1_000_000),
                PriceTickBand(1_000_000_000, 10_000_000),
                PriceTickBand(10_000_000_000, 100_000_000),
                PriceTickBand(500_000_000_000, 500_000_000),
                PriceTickBand(1_000_000_000_000, 1_000_000_000),
                PriceTickBand(5_000_000_000_000, 5_000_000_000),
                PriceTickBand(10_000_000_000_000, 10_000_000_000),
                PriceTickBand(50_000_000_000_000, 50_000_000_000),
                PriceTickBand(100_000_000_000_000, 100_000_000_000),
            ),
    ),
    ;

    private val bands: List<PriceTickBand> = java.util.List.copyOf(bands)

    fun rawBands(): List<PriceTickBand> = bands

    init {
        require(code > 0 && minimumAmount.value > 0 && minimumAmount <= maximumAmount)
        require(bands.isNotEmpty())
        require(
            bands.zipWithNext().all { (lower, upper) ->
                lower.fromInclusive < upper.fromInclusive && upper.tick % lower.tick == 0L
            },
        )
    }

    fun requireQuoteScale(scale: Int?) {
        require(scale == quoteAssetScale) { "$name requires $quoteAssetScale decimal places for ${quoteAssetId.value}" }
    }

    internal fun exactBands(
        scale: BaseAssetScale,
        quantityStep: Long,
    ): List<PriceTickBand> {
        val first = bands.indexOfFirst { scale.canRepresentQuote(it.tick, quantityStep) }
        require(first >= 0) { "no price band can settle one quantity step exactly" }
        require(scale.quoteInRange(Price(bands[first].fromInclusive), Quantity(quantityStep), 1L..maximumAmount.value)) {
            "one quantity step at the lowest price exceeds the maximum order amount"
        }
        return java.util.List.copyOf(bands.subList(first, bands.size))
    }

    internal val amountRange: LongRange = minimumAmount.value..maximumAmount.value

    companion object {
        fun fromCode(code: Int): OrderPolicy = requireNotNull(entries.find { it.code == code }) { "unknown order policy code: $code" }
    }
}
