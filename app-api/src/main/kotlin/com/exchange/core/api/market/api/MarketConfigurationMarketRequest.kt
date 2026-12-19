package com.exchange.core.api.market.api

import com.fasterxml.jackson.annotation.JsonInclude
import jakarta.validation.Valid
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Positive

data class MarketConfigurationMarketRequest(
    @field:NotBlank val marketId: String,
    @field:NotBlank val baseAssetId: String,
    @field:NotBlank val quoteAssetId: String,
    @field:Min(0) @field:Max(18) val baseQuantityScale: Int,
    @field:Min(0) @field:Max(18) @get:JsonInclude(JsonInclude.Include.NON_NULL) val quoteAssetScale: Int? = null,
    @field:Valid val feePolicy: MarketConfigurationFeePolicyRequest,
    @field:Positive @get:JsonInclude(JsonInclude.Include.NON_NULL) val priceTick: Long? = null,
    @field:Positive @get:JsonInclude(JsonInclude.Include.NON_NULL) val quantityStep: Long? = null,
    @field:Min(0) @field:Max(9_999) @get:JsonInclude(JsonInclude.Include.NON_NULL) val marketOrderProtectionBps: Int? = null,
    @field:Valid @get:JsonInclude(JsonInclude.Include.NON_NULL) val orderRules: MarketOrderRulesRequest? = null,
) {
    init {
        require((priceTick == null) == (quantityStep == null)) { "가격·수량 단위는 함께 지정해야 합니다" }
    }
}
