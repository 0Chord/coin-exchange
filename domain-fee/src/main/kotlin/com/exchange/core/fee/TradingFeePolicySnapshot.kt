package com.exchange.core.fee

/** 주문을 접수할 때 고정한 수수료 정책. 이후 체결에도 이 정책의 요율을 사용한다. */
data class TradingFeePolicySnapshot(
    val productType: FeeProductType,
    val feeTier: FeeTier,
    val scheduleVersion: Long,
    val feeRates: MakerTakerFeeRates,
) {
    init {
        require(scheduleVersion > 0) {
            "trading fee schedule version must be positive"
        }
    }

    fun rateFor(liquidityRole: LiquidityRole): FeeRate = feeRates.rateFor(liquidityRole)

    fun maximumRate(): FeeRate = feeRates.maximumRate()
}
