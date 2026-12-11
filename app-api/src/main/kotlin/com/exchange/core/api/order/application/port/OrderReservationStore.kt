package com.exchange.core.api.order.application.port

import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.order.reservation.OrderReservation

/** 사용자 잔고 가운데 개별 주문에 묶인 금액을 `(marketId, orderId)` 키로 관리한다. */
interface OrderReservationStore {
    /**
     * 활성 주문 예약을 저장한다.
     * @throws OrderReservationAlreadyExistsException 이미 같은 키의 예약이 있을 때
     */
    fun create(reservation: OrderReservation)

    fun find(
        marketId: MarketId,
        orderId: OrderId,
    ): OrderReservation?

    /** 동시 갱신을 막기 위해 예약을 잠근다. 호출자는 같은 트랜잭션 안에서 [update]까지 끝내야 한다. */
    fun findForUpdate(
        marketId: MarketId,
        orderId: OrderId,
    ): OrderReservation?

    /** @throws OrderReservationNotFoundException 갱신할 예약이 없을 때 */
    fun update(reservation: OrderReservation)
}

class OrderReservationAlreadyExistsException(
    val marketId: MarketId,
    val orderId: OrderId,
) : IllegalStateException(
        "order reservation already exists: " +
            "marketId=${marketId.value}, " +
            "orderId=${orderId.value}",
    )

class OrderReservationNotFoundException(
    val marketId: MarketId,
    val orderId: OrderId,
) : IllegalStateException(
        "order reservation not found: " +
            "marketId=${marketId.value}, " +
            "orderId=${orderId.value}",
    )
