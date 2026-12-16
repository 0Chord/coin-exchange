package com.exchange.core.api.trading.api

import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.PositiveOrZero
import jakarta.validation.constraints.Size

data class BoundedEpochRequest(
    @field:NotBlank @field:Size(max = 256) val userId: String,
    @field:PositiveOrZero val expectedEpoch: Long,
)
