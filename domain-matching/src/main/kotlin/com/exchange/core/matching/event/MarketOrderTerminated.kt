package com.exchange.core.matching.event

import com.exchange.core.common.Amount
import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.order.Side

/** 체결 목록 뒤에 한 번 기록하는 시장가 종료 사실. 예약 반환 완료를 뜻하지 않는다. */
data class MarketOrderTerminated(
    override val marketId: MarketId,
    override val engineSequence: Long,
    val orderId: OrderId,
    val userId: UserId,
    val side: Side,
    val reason: MarketOrderTerminationReason,
    val executedQuantity: Quantity,
    val executedQuoteAmount: Amount,
    val actualFee: Amount,
    val remainingQuantity: Quantity?,
    val unusedQuoteBudget: Amount?,
    val referencePrice: Price?,
) : MatchingEvent
