package com.exchange.core.api.trading.api.query

import com.exchange.core.api.trading.application.model.balance.BalanceQueryCode
import com.fasterxml.jackson.annotation.JsonInclude

@JsonInclude(JsonInclude.Include.NON_NULL)
internal data class BalanceQueryResponse(
    val code: BalanceQueryCode,
    val userId: String? = null,
    val assetId: String? = null,
    val available: Long? = null,
    val reserved: Long? = null,
    val asOfLedgerSequence: Long? = null,
    val projectedThroughLedgerSequence: Long? = null,
    val observedLedgerSequence: Long? = null,
)
