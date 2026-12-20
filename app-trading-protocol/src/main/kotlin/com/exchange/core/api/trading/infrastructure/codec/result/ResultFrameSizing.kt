package com.exchange.core.api.trading.infrastructure.codec.result

import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec.Companion.MAX_RESULT_EVENTS
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec.Companion.maximumResultFrameBytes

internal object ResultFrameSizing {
    private val sizingContracts =
        arrayOf(
            lazy { ResultSizingContract(1).verify() },
            lazy { ResultSizingContract(2).verify() },
        )

    /**
     * 원본 문자열 길이는 이미 논리 크기에 포함된다. 전송 상한에는 원본당 256바이트,
     * 주문 변경과 매칭 이벤트마다 32바이트, 메시지와 헤더에 1,024바이트를 더한다.
     */
    fun maximumResultFrameBytes(
        maxLogicalBytes: Long,
        maxEvents: Int,
        inputContractVersion: Int = 1,
    ): Long {
        require(maxLogicalBytes > 0 && maxEvents in 1..MAX_RESULT_EVENTS)
        verifySizingContract(inputContractVersion)
        val effects = Math.addExact(maxEvents.toLong(), 1)
        var bytes = Math.addExact(maxLogicalBytes, Math.multiplyExact(256L, Math.addExact(1, effects)))
        bytes = Math.addExact(bytes, Math.multiplyExact(32L, effects))
        bytes = Math.addExact(bytes, Math.multiplyExact(32L, maxEvents.toLong()))
        return Math.addExact(bytes, 1_024L)
    }

    fun upperBound(
        maxLogicalBytes: Long,
        maxEvents: Int,
        inputContractVersion: Int = 1,
    ): Long = maximumResultFrameBytes(maxLogicalBytes, maxEvents, inputContractVersion)

    /** descriptor가 바뀌면 기존 charge와의 상계 증명을 조용히 재사용하지 않는다. */
    fun verifySizingContract(inputContractVersion: Int = 1) {
        require(inputContractVersion in 1..2)
        sizingContracts[inputContractVersion - 1].value
    }
}
