package com.exchange.core.fee

data class MakerTakerFeeRates(
    val makerFeeRate: FeeRate,
    val takerFeeRate: FeeRate,
) {
    fun rateFor(liquidityRole: LiquidityRole): FeeRate =
        when (liquidityRole) {
            LiquidityRole.MAKER -> makerFeeRate
            LiquidityRole.TAKER -> takerFeeRate
        }

    /** 주문 접수 시 역할이 정해지기 전이므로 높은 쪽 요율로 수수료를 확보한다. */
    fun maximumRate(): FeeRate = maxOf(makerFeeRate, takerFeeRate)
}
