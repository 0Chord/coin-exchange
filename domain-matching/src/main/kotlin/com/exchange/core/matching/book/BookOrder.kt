package com.exchange.core.matching.book

import com.exchange.core.common.OrderId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.order.Side

/** 주문장이 소유하는 가변 주문. 최초 수량을 보존하고 같은 인스턴스의 잔량만 체결 때 줄인다. */
internal class BookOrder(
    val orderId: OrderId,
    val userId: UserId,
    val side: Side,
    val price: Price,
    val originalQuantity: Quantity,
    remainingQuantity: Quantity,
) {
    var remainingQuantity: Quantity = remainingQuantity
        private set

    init {
        require(originalQuantity.value > 0) {
            "originalQuantity must be positive"
        }
        require(remainingQuantity.value > 0) {
            "remainingQuantity must be positive"
        }
        require(remainingQuantity <= originalQuantity) {
            "remainingQuantity must be less than or equal to originalQuantity"
        }
    }

    /**
     * 양수이며 잔량 이하인 체결량을 같은 주문에서 차감한다.
     * 원수량과 잔량이 10일 때 4를 체결하면 원수량은 10, 잔량은 6이다.
     */
    fun fill(quantity: Quantity) {
        require(quantity.value > 0) {
            "fill quantity must be positive"
        }
        require(quantity <= remainingQuantity) {
            "fill quantity must be less than or equal to remainingQuantity"
        }

        remainingQuantity -= quantity
    }

    fun isFilled(): Boolean = remainingQuantity.isZero()
}
