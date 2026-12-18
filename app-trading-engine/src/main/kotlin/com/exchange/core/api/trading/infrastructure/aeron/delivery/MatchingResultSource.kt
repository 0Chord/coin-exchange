package com.exchange.core.api.trading.infrastructure.aeron.delivery

import com.exchange.core.trading.protocol.result.MatchingResultRead
import com.exchange.core.trading.protocol.result.MatchingResultStream
import java.util.concurrent.CompletableFuture

/** 매칭 서비스 소유 스레드가 복원과 tail replay를 마친 세대의 불변 결과만 게시한다. */
interface MatchingResultSource : DeliveryConfigurationSource {
    fun activeResultGeneration(): Long?

    fun expirationDeadline(generation: Long): Long? = null

    fun hasResultAt(
        generation: Long,
        stream: MatchingResultStream,
        fromSequence: Long,
    ): Boolean = false

    fun readResults(
        generation: Long,
        stream: MatchingResultStream,
        fromSequence: Long,
        maxEntries: Int,
        maxBytes: Long,
    ): CompletableFuture<MatchingResultRead>
}
