package com.exchange.core.matching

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
 * 매칭 엔진에 넣는 입력.
 *
 * 외부 요청을 그대로 처리하지 않고 command로 바꿔 넣으면,
 * 엔진은 API, DB, Kafka를 몰라도 순수하게 주문 처리만 할 수 있다.
 */
sealed interface MatchingCommand {
    /**
     * command가 적용될 마켓.
     */
    val marketId: MarketId
}

/**
 * 새 주문을 넣는 command.
 *
 * 지정가 GTC는 잔량을 book에 넣고, IOC는 체결 가능한 수량만 실행한다.
 * 지정가 FOK는 즉시 전량을 채울 수 있을 때만 체결한다.
 * 시장가 BUY는 수수료를 포함한 예산으로, SELL은 수량으로 입력한다.
 *
 * @property marketId 주문을 처리할 독립 마켓
 * @property orderId 새 주문 식별자. 같은 마켓에서 재사용할 수 없다
 * @property userId 주문 소유자
 * @property side BUY 또는 SELL
 * @property orderType 지정가 또는 시장가 주문 방식
 * @property timeInForce 미체결 잔량 처리 방식
 * @property price base 자산 1단위의 quote 자산 지정가
 * @property quantity 주문할 base 자산의 최소 단위 수량
 * @throws IllegalArgumentException [quantity]가 0인 경우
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

/**
 * 기존 주문을 취소하는 command.
 *
 * 취소는 orderId로 book 안의 주문을 찾고, userId로 요청자를 함께 남긴다.
 *
 * @property marketId 취소할 주문이 들어 있는 마켓
 * @property orderId 취소할 주문 식별자
 * @property userId 취소 요청자. 원래 주문 소유자와 일치해야 한다
 */
data class CancelOrderCommand(
    override val marketId: MarketId,
    val orderId: OrderId,
    val userId: UserId,
) : MatchingCommand
