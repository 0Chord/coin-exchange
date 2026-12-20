package com.exchange.core.api.trading.infrastructure.aeron.delivery

import com.exchange.core.api.trading.infrastructure.aeron.configuration.SplitTradingConfiguration
import com.exchange.core.trading.protocol.dispatch.FundsDispatchRead
import com.exchange.core.trading.protocol.dispatch.FundsDispatchStream
import java.util.concurrent.CompletableFuture

/** 가변 업무 상태를 노출하지 않는 서비스 소유 스레드의 제한 조회 입구다. */
interface FundsDispatchSource : DeliveryConfigurationSource {
    val preparedConfiguration: SplitTradingConfiguration? get() = null

    fun activeGeneration(): Long?

    fun readDispatch(
        generation: Long,
        stream: FundsDispatchStream,
        fromSequence: Long,
        maxEntries: Int,
        maxBytes: Long,
    ): CompletableFuture<FundsDispatchRead>
}
