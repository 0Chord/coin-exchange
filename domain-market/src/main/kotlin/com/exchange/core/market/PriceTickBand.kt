package com.exchange.core.market

/** 가격 구간의 시작값과 호가 간격. 두 값 모두 호가 자산의 최소 단위다. */
data class PriceTickBand(
    val fromInclusive: Long,
    val tick: Long,
) {
    init {
        require(fromInclusive > 0 && tick > 0 && fromInclusive % tick == 0L)
    }
}
