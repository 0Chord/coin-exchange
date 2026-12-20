package com.exchange.core.api.trading.infrastructure.aeron.snapshot

import com.exchange.core.api.trading.infrastructure.history.snapshot.BoundedTradingStateCodec
import com.exchange.core.matching.engine.MatchingCheckpoint
import com.exchange.core.trading.history.checkpoint.TradingRecoveryState
import com.exchange.core.trading.request.execution.TradingLifecycle
import com.exchange.core.trading.request.inbox.TradingInboxSnapshot
import com.exchange.core.trading.request.topology.TradingClusterManifest
import com.exchange.core.trading.runtime.TradingState
import io.aeron.ExclusivePublication
import io.aeron.Image
import io.aeron.cluster.service.Cluster

/** 생명주기에서만 I/O를 수행한다. bounded 거래 처리 경로에서는 로컬 이력 인덱스를 열지 않는다. */
class BoundedTradingSnapshotPersistence(
    private val expected: TradingClusterManifest,
) : TradingSnapshotPersistence {
    private val codec = BoundedTradingStateCodec()

    /** 초기화 명령이 재생되기 전에 소유자를 준비 상태로 바꾸지 않는다. */
    override fun save(
        state: TradingState,
        publication: ExclusivePublication,
        cluster: Cluster,
        malformedMessages: Long,
    ) {
        check(state.isBounded && !state.isBlocked) { "cannot snapshot a failed or legacy owner" }
        val candidate =
            if (state.lifecycle == TradingLifecycle.UNINITIALIZED) {
                uninitializedRecoveryState()
            } else {
                state.recoveryState()
            }
        val out = AeronSnapshotOutput(publication, cluster)
        codec.write(candidate, cluster.logPosition(), out)
        out.flush()
    }

    /** 초기화 전 스냅샷에 업무 상태가 있으면 유실을 숨기지 않고 복구를 중단한다. */
    override fun restore(
        state: TradingState,
        image: Image,
        cluster: Cluster,
    ): Long {
        val candidate = codec.read(AeronSnapshotInput(image, cluster), expected, cluster.logPosition())
        if (candidate.lifecycle == TradingLifecycle.UNINITIALIZED) {
            check(state.isBounded && !state.isBlocked && state.lifecycle == TradingLifecycle.UNINITIALIZED) {
                "bounded restore requires an empty owner"
            }
            require(
                candidate.balances.isEmpty() && candidate.feeRevenueByAsset.isEmpty() && candidate.usedBalances.isEmpty() &&
                    candidate.preparations.isEmpty() && candidate.accounts.isEmpty() && candidate.liveOrders.isEmpty() &&
                    candidate.markets.isEmpty() && candidate.matching.markets.isEmpty() && candidate.inbox.channels.isEmpty() &&
                    candidate.lastAdmissionSequence == 0L && candidate.lastPreparationSequence == 0L &&
                    candidate.preparationCanonicalBytes == 0L && candidate.incident == null,
            ) { "uninitialized snapshot must be empty" }
        } else {
            state.restoreRecoveryState(candidate)
        }
        return 0
    }

    private fun uninitializedRecoveryState() =
        TradingRecoveryState(
            manifest = expected,
            lifecycle = TradingLifecycle.UNINITIALIZED,
            balances = emptyList(),
            feeRevenueByAsset = emptyMap(),
            usedBalances = emptyList(),
            preparations = emptyList(),
            accounts = emptyList(),
            liveOrders = emptyList(),
            markets = emptyList(),
            matching = MatchingCheckpoint(emptyList()),
            inbox = TradingInboxSnapshot(emptyList()),
            lastAdmissionSequence = 0,
            lastPreparationSequence = 0,
            preparationCanonicalBytes = 0,
        )
}
