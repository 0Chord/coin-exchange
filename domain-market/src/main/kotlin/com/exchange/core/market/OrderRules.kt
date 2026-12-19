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
        require(admissiblePrice(scale, entry, first) != null) { "no representable order within amount limits" }
        return java.util.List.copyOf(bands.subList(first, bands.size))
    }

    internal fun admissibleLimitPrice(
        scale: BaseAssetScale,
        quantityStep: Long,
        entryStep: Long,
    ): Price {
        if (isFixed) return Price(bands.single().tick)
        val first = firstExactBand(scale, quantityStep)
        return requireNotNull(admissiblePrice(scale, Quantity(entryStep), first))
    }

    /** 금액 범위를 만족하는 지정가가 있는지 각 구간의 양 끝부터 검사한다. 좁은 범위의 약수 탐색은 구간 전체에 한도를 둔다. */
    private fun admissiblePrice(
        scale: BaseAssetScale,
        entry: Quantity,
        first: Int,
    ): Price? {
        forEachRange(first, scale, entry) { tick, low, high, minimum, maximum ->
            if (Math.ceilDiv(minimum, low) <= maximum / low) return Price(low * tick)
            if (high >= minimum || Math.ceilDiv(minimum, high) <= maximum / high) return Price(high * tick)
        }

        var remaining = 10_000
        forEachRange(first, scale, entry) { tick, low, high, minimum, maximum ->
            var ticks = low + 1
            while (ticks < high) {
                if (remaining-- == 0) throw OrderValidationBudgetExceededException()
                val steps = Math.ceilDiv(minimum, ticks)
                if (steps <= maximum / ticks) return Price(ticks * tick)
                ticks = Math.ceilDiv(minimum, steps - 1)
            }
        }
        return null
    }

    /** 호가 칸 수와 수량 칸 수의 곱이 최소값과 최대값 사이여야 한다. 수량 오버플로가 확실한 가격은 제외한다. */
    private inline fun forEachRange(
        first: Int,
        scale: BaseAssetScale,
        entry: Quantity,
        visit: (tick: Long, low: Long, high: Long, minimum: Long, maximum: Long) -> Unit,
    ) {
        val maxSteps = Long.MAX_VALUE / entry.value
        for (index in first..bands.lastIndex) {
            val band = bands[index]
            val lastPrice = bands.getOrNull(index + 1)?.let { it.fromInclusive - 1 } ?: Long.MAX_VALUE
            if (!scale.quoteInRange(Price(band.tick), entry, 1L..amountRange.last)) break
            val cost = scale.quoteAmount(Price(band.tick), entry).value
            val minimum = Math.ceilDiv(amountRange.first, cost)
            val maximum = amountRange.last / cost
            if (minimum > maximum) continue
            val low = maxOf(band.fromInclusive / band.tick, Math.ceilDiv(minimum, maxSteps))
            val high = minOf(lastPrice / band.tick, maximum)
            if (low <= high) visit(band.tick, low, high, minimum, maximum)
        }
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
