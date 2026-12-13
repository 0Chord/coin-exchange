package com.exchange.core.matching.command

import com.exchange.core.common.Amount
import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.order.market.MarketDefinition

/**
 * 매칭 시 주문 유형에 맞는 입력 조합을 검증한다.
 * 지정가는 기준 자산 1단위당 결제 자산 가격인 [price]와 기준 자산 최소 단위의 [quantity]를 받는다.
 * 시장가는 [price]를 null로 두고 IOC를 지정한다. [marketDefinition]과 백만분율 수수료율인 [takerFeePartsPerMillion]이 필요하다.
 * 시장가 매수는 결제 자산 최소 단위의 수수료 포함 [quoteBudget]만, 시장가 매도는 [quantity]만 받는다.
 */
data class SubmitOrderCommand(
    override val marketId: MarketId,
    val orderId: OrderId,
    val userId: UserId,
    val side: Side,
    val orderType: OrderType,
    val timeInForce: TimeInForce,
    val price: Price?,
    val quantity: Quantity?,
    val quoteBudget: Amount? = null,
    val marketDefinition: MarketDefinition? = null,
    val takerFeePartsPerMillion: Long? = null,
) : MatchingCommand {
    init {
        require(quantity == null || quantity.value > 0) {
            "quantity must be positive"
        }
    }
}
