package com.exchange.core.market

import com.exchange.core.common.AssetId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity

/** 한 주문 유형과 방향에 적용할 호가표 전체와 최초 주문 금액의 포함 범위. */
class OrderRules private constructor(
    bands: List<PriceTickBand>,
    val minimumAmount: Long?,
    val maximumAmount: Long?,
    val initial: InitialQuoteUnit?,
    val isFixed: Boolean = false,
) {
    constructor(bands: List<PriceTickBand>, minimumAmount: Long?, maximumAmount: Long?) :
        this(bands, minimumAmount, maximumAmount, null)

    val isConfigured: Boolean get() = initial != null
    val isPublished: Boolean get() = !isFixed && initial == null

    val bands: List<PriceTickBand> = java.util.List.copyOf(bands)
    internal val amountRange = (minimumAmount ?: 1L)..(maximumAmount ?: Long.MAX_VALUE)

    init {
        require(this.bands.size in 1..MAX_BANDS)
        require(initial == null || minimumAmount != null)
        require(!isFixed || (initial == null && minimumAmount == null && this.bands.size == 1))
        for (index in 1 until this.bands.size) {
            val lower = this.bands[index - 1]
            val upper = this.bands[index]
            require(lower.fromInclusive < upper.fromInclusive && upper.tick % lower.tick == 0L)
        }
        require((minimumAmount == null) == (maximumAmount == null))
        require(amountRange.first > 0 && !amountRange.isEmpty())
    }

    private val priceFinder = AdmissiblePriceFinder(this.bands, amountRange)

    fun firstTick(
        baseScale: Int,
        quantityStep: Long,
    ): Long = bands[firstExactBand(BaseAssetScale.fromDecimalPlaces(baseScale), quantityStep)].tick

    private fun firstExactBand(
        scale: BaseAssetScale,
        quantityStep: Long,
    ): Int {
        require(quantityStep > 0)
        val first = bands.indexOfFirst { scale.canRepresentQuote(it.tick, quantityStep) }
        require(first >= 0) { "no price band can settle one quantity step exactly" }
        return first
    }

    internal fun exactBands(
        scale: BaseAssetScale,
        quantityStep: Long,
        entryStep: Long,
    ): List<PriceTickBand> {
        if (isFixed) return emptyList()
        val first = firstExactBand(scale, quantityStep)
        val entry = Quantity(entryStep)
        require(scale.quoteInRange(Price(bands[first].fromInclusive), entry, 1L..amountRange.last)) {
            "one entry step at the lowest price exceeds the maximum order amount"
        }
        require(priceFinder.admissiblePrice(scale, entry, first) != null) { "no representable order within amount limits" }
        return java.util.List.copyOf(bands.subList(first, bands.size))
    }

    internal fun admissibleLimitPrice(
        scale: BaseAssetScale,
        quantityStep: Long,
        entryStep: Long,
    ): Price {
        if (isFixed) return Price(bands.single().tick)
        val first = firstExactBand(scale, quantityStep)
        return requireNotNull(priceFinder.admissiblePrice(scale, Quantity(entryStep), first))
    }

    override fun equals(other: Any?): Boolean =
        this === other ||
            (
                other is OrderRules && isFixed == other.isFixed && initial == other.initial &&
                    minimumAmount == other.minimumAmount && maximumAmount == other.maximumAmount && bands == other.bands
            )

    override fun hashCode(): Int {
        val amounts = 31 * minimumAmount.hashCode() + maximumAmount.hashCode()
        return 31 * (31 * (31 * bands.hashCode() + amounts) + initial.hashCode()) + isFixed.hashCode()
    }

    companion object {
        const val MAX_BANDS = 32

        fun fixed(priceTick: Long): OrderRules = OrderRules(listOf(PriceTickBand(priceTick, priceTick)), null, null, null, isFixed = true)

        fun initial(
            quoteAssetId: AssetId,
            quoteAssetScale: Int,
            bands: List<PriceTickBand>,
            minimumAmount: Long,
            maximumAmount: Long,
        ): OrderRules = OrderRules(bands, minimumAmount, maximumAmount, InitialQuoteUnit(quoteAssetId, quoteAssetScale))
    }
}
