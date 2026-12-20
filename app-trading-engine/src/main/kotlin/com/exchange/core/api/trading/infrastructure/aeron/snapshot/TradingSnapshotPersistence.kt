package com.exchange.core.api.trading.infrastructure.aeron.snapshot

import com.exchange.core.trading.runtime.TradingState
import io.aeron.ExclusivePublication
import io.aeron.Image
import io.aeron.cluster.service.Cluster

/** Snapshot I/O는 일반 주문 처리 밖의 생명주기 callback에서만 수행한다. */
interface TradingSnapshotPersistence {
    fun save(
        state: TradingState,
        publication: ExclusivePublication,
        cluster: Cluster,
        malformedMessages: Long,
    )

    fun restore(
        state: TradingState,
        image: Image,
        cluster: Cluster,
    ): Long
}
