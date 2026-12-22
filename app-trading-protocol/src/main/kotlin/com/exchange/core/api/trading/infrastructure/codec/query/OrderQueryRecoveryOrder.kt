package com.exchange.core.api.trading.infrastructure.codec.query

import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId

data class OrderQueryRecoveryOrder(
    val orderId: OrderId,
    val userId: UserId,
    val remainingQuantity: Quantity?,
    val assetId: AssetId? = null,
    val hold: Amount? = null,
) {
    init {
        require((assetId == null) == (hold == null))
        require(remainingQuantity == null || remainingQuantity.value > 0)
        require(hold == null || hold.value > 0)
        require(remainingQuantity != null || (assetId != null && hold != null)) {
            "a budget order requires its reserved asset and remaining hold"
        }
    }
}
