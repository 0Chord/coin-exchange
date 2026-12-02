package com.exchange.core.api.trading.api

import com.exchange.core.api.trading.application.BoundedTradingCancellation
import com.exchange.core.api.trading.application.BoundedTradingOrderSubmission
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Positive
import jakarta.validation.constraints.PositiveOrZero
import jakarta.validation.constraints.Size
import java.time.Instant

data class BoundedTradingOrderRequest(
    @field:NotBlank @field:Size(max = 256) val userId: String,
    @field:PositiveOrZero val channel: Int,
    @field:Positive val epoch: Long,
    @field:Positive val sequence: Long,
    @field:Positive val expectedConfigurationVersion: Long,
    val side: Side,
    val orderType: OrderType,
    val timeInForce: TimeInForce,
    @field:Positive val price: Long? = null,
    @field:Positive val quantity: Long? = null,
    @field:Positive val quoteBudget: Long? = null,
    val expiresAt: String? = null,
) {
    private val expiresAtEpochMillis =
        expiresAt?.let {
            val expiration = Instant.parse(it)
            require(expiration.nano % 1_000_000 == 0) { "만료 시각은 밀리초 단위입니다" }
            expiration.toEpochMilli()
        }

    init {
        val validFields =
            when (orderType) {
                OrderType.LIMIT -> {
                    price != null && quantity != null && quoteBudget == null
                }

                OrderType.MARKET -> {
                    price == null &&
                        when (side) {
                            Side.BUY -> quantity == null && quoteBudget != null
                            Side.SELL -> quantity != null && quoteBudget == null
                        }
                }
            }
        require(timeInForce != TimeInForce.FOK || orderType == OrderType.LIMIT) { "지정가 주문에만 FOK를 사용할 수 있습니다" }
        require((timeInForce == TimeInForce.GTD) == (expiresAtEpochMillis != null)) { "GTD 주문에만 만료 시각이 필요합니다" }
        require(expiresAtEpochMillis == null || orderType == OrderType.LIMIT) { "지정가 주문에만 GTD를 사용할 수 있습니다" }
        require(validFields) { "주문 방식과 방향에 맞는 가격·수량·예산이 필요합니다" }
    }

    fun toSubmission(marketId: String) =
        BoundedTradingOrderSubmission(
            userId,
            channel,
            epoch,
            sequence,
            expectedConfigurationVersion,
            marketId,
            side,
            orderType,
            timeInForce,
            price,
            quantity,
            quoteBudget,
            expiresAtEpochMillis,
        )
}

data class BoundedReceiptAcknowledgementRequest(
    @field:NotBlank @field:Size(max = 256) val userId: String,
    @field:Positive val epoch: Long,
    @field:PositiveOrZero val through: Long,
)

data class BoundedTradingCancellationRequest(
    @field:NotBlank @field:Size(max = 256) val userId: String,
    @field:NotNull @field:PositiveOrZero val channel: Int?,
    @field:Positive val epoch: Long,
    @field:Positive val sequence: Long,
    @field:Positive val expectedConfigurationVersion: Long,
) {
    fun toCancellation(
        marketId: String,
        orderId: String,
    ) = BoundedTradingCancellation(
        userId = userId,
        channel = requireNotNull(channel),
        epoch = epoch,
        sequence = sequence,
        expectedConfigurationVersion = expectedConfigurationVersion,
        marketId = marketId,
        orderId = orderId,
    )
}

data class BoundedTradingCancellationResponse(
    val status: String,
    val userId: String,
    val channel: Int,
    val epoch: Long,
    val sequence: Long,
    val marketId: String,
    val orderId: String,
    val cancelId: String?,
    val reason: String?,
    val appliedLogPosition: Long?,
    val protection: String,
)

data class BoundedEpochRequest(
    @field:NotBlank @field:Size(max = 256) val userId: String,
    @field:PositiveOrZero val expectedEpoch: Long,
)

/** 전달 결과를 알 수 없어도 token은 그대로 반환한다. */
data class BoundedTradingOrderResponse(
    val status: String,
    val userId: String,
    val channel: Int,
    val epoch: Long?,
    val sequence: Long? = null,
    val marketId: String? = null,
    val orderId: String? = null,
    val admissionSequence: Long? = null,
    val marketAdmissionSequence: Long? = null,
    val reason: String? = null,
    val retiredThrough: Long? = null,
    val appliedLogPosition: Long? = null,
    val protection: String = "LOCAL_QUORUM",
)
