package com.exchange.core.order.settlement

import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.fee.LiquidityRole
import com.exchange.core.fee.TradingFeeCalculator
import com.exchange.core.fee.TradingFeeReserveCalculator
import com.exchange.core.order.market.MarketDefinition
import com.exchange.core.order.reservation.OrderReservation

/** 체결 한 건의 정산 계획을 계산한다. 잔고 반영과 저장은 호출부가 담당한다. */
class OrderFillSettlementCalculator(
    private val tradingFeeCalculator: TradingFeeCalculator,
    private val tradingFeeReserveCalculator: TradingFeeReserveCalculator,
) {
    /** 활성 예약에 같은 마켓의 체결을 적용할 계획을 만든다. 시장가 주문의 체결 역할은 [LiquidityRole.TAKER]다. */
    fun calculate(
        market: MarketDefinition,
        reservation: OrderReservation,
        executionPrice: Price,
        filledQuantity: Quantity,
        liquidityRole: LiquidityRole,
    ): OrderFillSettlementPlan =
        reservation.settleFill(
            market = market,
            executionPrice = executionPrice,
            filledQuantity = filledQuantity,
            liquidityRole = liquidityRole,
            tradingFeeCalculator = tradingFeeCalculator,
            tradingFeeReserveCalculator = tradingFeeReserveCalculator,
        )
}
