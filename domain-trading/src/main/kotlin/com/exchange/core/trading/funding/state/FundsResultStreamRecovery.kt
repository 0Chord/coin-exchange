package com.exchange.core.trading.funding.state

import com.exchange.core.trading.protocol.result.MatchingResultStream

data class FundsResultStreamRecovery(
    val stream: MatchingResultStream,
    val resultThrough: Long,
    val settledEngineSequence: Long,
    val retiredThrough: Long,
    val retiredEngineSequence: Long,
    val receiptEntries: Int,
    val receiptBytes: Long,
    val settledMarketAdmissionSequence: Long = resultThrough,
    val retiredMarketAdmissionSequence: Long = retiredThrough,
    val settledDispatchThrough: Long = resultThrough,
    val retiredDispatchThrough: Long = retiredThrough,
)
