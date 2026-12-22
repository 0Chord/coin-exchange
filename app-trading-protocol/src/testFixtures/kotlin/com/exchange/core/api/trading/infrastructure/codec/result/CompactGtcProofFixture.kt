package com.exchange.core.api.trading.infrastructure.codec.result

import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.protocol.result.MatchingResultStream

/** 압축 GTC 행의 복원 규칙만으로 검증하는 비교 실험. 그 외 형식은 일반 계약을 그대로 검사한다. */
class CompactGtcProofFixture {
    private val contract = ResultContract(2)
    var provenRows: Long = 0
        private set

    private val validation =
        object : CompactResultValidation {
            override fun forBatch(
                format: CompactResultFormat,
                stream: MatchingResultStream,
                anchor: FundsOrderDispatch,
            ): CompactResultValidation {
                if (format != CompactResultFormat.LIMIT_GTC && format != CompactResultFormat.LIMIT_GTC_32) return contract
                contract.requireContext(stream, anchor.context)
                require(anchor.stream == contract.dispatchStream(stream)) { "result original stream or context differs" }
                return this
            }

            override fun requireResult(value: MatchingResultEnvelope) = Unit

            override fun complete(count: Int) {
                provenRows += count
            }
        }

    val codec = SplitResultDeliveryCodec(2, batchCompressionEnabled = false, compactValidation = validation)
}
