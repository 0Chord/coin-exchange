package com.exchange.core.market

import com.exchange.core.common.Price
import com.exchange.core.common.Quantity

internal class AdmissiblePriceFinder(
    private val bands: List<PriceTickBand>,
    private val amountRange: LongRange,
) {
    /** 금액 범위를 만족하는 지정가가 있는지 각 구간의 양 끝부터 검사한다. 좁은 범위의 약수 탐색은 구간 전체에 한도를 둔다. */
    fun admissiblePrice(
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
}
