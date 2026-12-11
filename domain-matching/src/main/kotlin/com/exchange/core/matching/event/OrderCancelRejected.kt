package com.exchange.core.matching.event

import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.UserId

/**
 * 취소 요청을 처리할 수 없었던 결과.
 *
 * 이 event가 발생해도 book 상태는 바뀌지 않는다.
 *
 * @property marketId 취소를 요청한 마켓
 * @property engineSequence 해당 마켓 안에서 이 event의 순번
 * @property orderId 취소하려던 주문
 * @property userId 취소 요청자
 * @property reason 거절 이유. 예: 주문 없음 또는 소유자 불일치
 */
data class OrderCancelRejected(
    override val marketId: MarketId,
    override val engineSequence: Long,
    val orderId: OrderId,
    val userId: UserId,
    val reason: String,
) : MatchingEvent
