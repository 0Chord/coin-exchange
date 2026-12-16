package com.exchange.core.api.trading.application.model.market

import com.exchange.core.api.trading.application.model.OrderQueryCode
import com.fasterxml.jackson.annotation.JsonInclude
import java.time.Instant

data class CandleQueryResult(
    val code: OrderQueryCode,
    val marketId: String? = null,
    val interval: String? = null,
    val asOfSettlementResultSequence: Long? = null,
    val sourceSettlementResultSequence: Long? = null,
    val candles: List<Candle>? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val from: Instant? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val to: Instant? = null,
)
