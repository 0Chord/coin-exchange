package com.exchange.core.trading.request

import com.exchange.core.common.Amount
import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.order.OrderAdmissionInput
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce

data class OrderIntent(
    val marketId: MarketId,
    val expectedConfigurationVersion: Long,
    val side: Side,
    val orderType: OrderType,
    val timeInForce: TimeInForce,
    val price: Price?,
    val quantity: Quantity?,
    val quoteBudget: Amount? = null,
    val expiresAtEpochMillis: Long? = null,
    val expectedMarketRevision: Long? = null,
    val expectedMemberRevision: Long? = null,
) {
    @get:JvmSynthetic
    internal val marketIdBytes: Int

    init {
        require(expectedConfigurationVersion > 0)
        require((expectedMarketRevision == null) == (expectedMemberRevision == null))
        require(expectedMarketRevision == null || expectedMarketRevision > 0)
        require(expectedMemberRevision == null || expectedMemberRevision >= 0)
        require((timeInForce == TimeInForce.GTD) == (expiresAtEpochMillis != null)) { "GTD expiration differs from order policy" }
        require(expiresAtEpochMillis == null || orderType == OrderType.LIMIT) { "GTD requires a limit order" }
        marketIdBytes = tradingTextBytes(marketId.value)
        require(marketIdBytes in 1..MAX_TRADING_TEXT_BYTES)
    }

    internal fun toAdmission(
        orderId: OrderId,
        userId: UserId,
    ) = OrderAdmissionInput(marketId, orderId, userId, side, orderType, timeInForce, price, quantity, quoteBudget, expiresAtEpochMillis)
}
