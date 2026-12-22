package com.exchange.core.api.trading.api.query

data class OrderQueryResultStreamResponse(
    val matchingLineageHigh: Long,
    val matchingLineageLow: Long,
    val fundsLineageHigh: Long,
    val fundsLineageLow: Long,
    val marketId: String,
    val ownershipEpoch: Long,
    val configurationVersion: Long,
    val direction: String,
)
