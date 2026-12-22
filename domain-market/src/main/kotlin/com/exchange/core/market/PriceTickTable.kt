package com.exchange.core.market

import com.exchange.core.common.Price

internal class PriceTickTable(
    private val baseTick: Long,
    val bands: List<PriceTickBand>,
) {
    init {
        require(bands.isEmpty() || baseTick == bands.first().tick) { "priceTick must equal the first exact price increment" }
    }

    fun tickAt(price: Price): Long {
        if (bands.isEmpty()) return baseTick

        val index = bands.binarySearch { it.fromInclusive.compareTo(price.value) }
        if (index >= 0) return bands[index].tick

        val insertionPoint = -index - 1
        require(insertionPoint > 0) { "price is below the first exact price band" }
        return bands[insertionPoint - 1].tick
    }
}
