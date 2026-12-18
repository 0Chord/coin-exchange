package com.exchange.core.market

import com.exchange.core.common.Price
import com.exchange.core.common.Quantity

/** 한 주문 유형과 방향에 적용할 호가표 전체와 최초 주문 금액의 포함 범위. */
class OrderRules(
    bands: List<PriceTickBand>,
    val minimumAmount: Long?,
    val maximumAmount: Long?,
) {
    val bands: List<PriceTickBand> = java.util.List.copyOf(bands)
    internal val amountRange = (minimumAmount ?: 1L)..(maximumAmount ?: Long.MAX_VALUE)

    init {
        require(this.bands.isNotEmpty())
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
        val first = firstExactBand(scale, quantityStep)
        val entry = Quantity(entryStep)
        require(scale.quoteInRange(Price(bands[first].fromInclusive), entry, 1L..amountRange.last)) {
            "one entry step at the lowest price exceeds the maximum order amount"
        }
        require(canPlaceOrder(first, scale, entry)) { "no representable order within amount limits" }
        return java.util.List.copyOf(bands.subList(first, bands.size))
    }

    private fun canPlaceOrder(
        first: Int,
        scale: BaseAssetScale,
        entry: Quantity,
    ): Boolean {
        // 가격 양 끝과 수량 한 칸으로 가능한 주문은 모든 구간에서 먼저 확인한다.
        forEachRange(first, scale, entry) { low, high, minimum, maximum ->
            if (
                high >= minimum || Math.ceilDiv(minimum, low) <= maximum / low ||
                Math.ceilDiv(minimum, high) <= maximum / high
            ) {
                return true
            }
        }

        // 단일 금액은 구간 내 약수 탐색이 된다. 발행 및 승인 내역 복원 시 한도 하나에 같은 예산을 적용한다.
        var remaining = 10_000
        forEachRange(first, scale, entry) { low, high, minimum, maximum ->
            var ticks = low + 1
            while (ticks < high) {
                if (remaining-- == 0) throw OrderValidationBudgetExceededException()
                val steps = Math.ceilDiv(minimum, ticks)
                if (steps <= maximum / ticks) return true
                ticks = Math.ceilDiv(minimum, steps - 1)
            }
        }
        return false
    }

    /** 호가 칸 수와 수량 칸 수의 곱이 최소값과 최대값 사이여야 한다. 수량 오버플로가 확실한 가격은 제외한다. */
    private inline fun forEachRange(
        first: Int,
        scale: BaseAssetScale,
        entry: Quantity,
        visit: (low: Long, high: Long, minimum: Long, maximum: Long) -> Unit,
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
            if (low <= high) visit(low, high, minimum, maximum)
        }
    }

    override fun equals(other: Any?): Boolean =
        this === other ||
            (other is OrderRules && minimumAmount == other.minimumAmount && maximumAmount == other.maximumAmount && bands == other.bands)

    override fun hashCode(): Int = 31 * (31 * bands.hashCode() + minimumAmount.hashCode()) + maximumAmount.hashCode()
}
