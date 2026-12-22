package com.exchange.core.api.trading.infrastructure.aeron.snapshot

import com.exchange.core.api.trading.infrastructure.history.RocksDbTradingHistoryStore
import com.exchange.core.api.trading.infrastructure.history.TradingSnapshotCodec
import com.exchange.core.trading.runtime.TradingState
import io.aeron.ExclusivePublication
import io.aeron.Image
import io.aeron.cluster.service.Cluster

class TradingStateSnapshotPersistence(
    history: RocksDbTradingHistoryStore,
    identitySha256: String,
) : TradingSnapshotPersistence {
    private val codec = TradingSnapshotCodec(history, identitySha256)

    override fun save(
        state: TradingState,
        publication: ExclusivePublication,
        cluster: Cluster,
        malformedMessages: Long,
    ) {
        val output = AeronSnapshotOutput(publication, cluster)
        codec.write(state, malformedMessages, output)
        output.flush()
    }

    override fun restore(
        state: TradingState,
        image: Image,
        cluster: Cluster,
    ): Long = codec.read(state, AeronSnapshotInput(image, cluster))
}
