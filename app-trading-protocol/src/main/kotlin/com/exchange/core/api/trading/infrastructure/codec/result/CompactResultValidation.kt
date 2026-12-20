package com.exchange.core.api.trading.infrastructure.codec.result

import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.protocol.result.MatchingResultStream

internal interface CompactResultValidation {
    fun forBatch(
        format: CompactResultFormat,
        stream: MatchingResultStream,
        anchor: FundsOrderDispatch,
    ): CompactResultValidation = this

    fun requireResult(value: MatchingResultEnvelope)

    fun complete(count: Int) = Unit
}
