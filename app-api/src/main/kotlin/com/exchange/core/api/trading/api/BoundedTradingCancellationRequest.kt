package com.exchange.core.api.trading.api

import com.exchange.core.api.order.application.model.BoundedTradingCancellation
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Positive
import jakarta.validation.constraints.PositiveOrZero
import jakarta.validation.constraints.Size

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
