package com.exchange.core.api.trading.api

import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Positive
import jakarta.validation.constraints.PositiveOrZero
import jakarta.validation.constraints.Size

data class BoundedReceiptAcknowledgementRequest(
    @field:NotBlank @field:Size(max = 256) val userId: String,
    @field:Positive val epoch: Long,
    @field:PositiveOrZero val through: Long,
)
