package com.exchange.core.api.trading.infrastructure.recovery.gate

import com.exchange.core.trading.request.topology.ClusterLineage
import java.util.concurrent.CompletionStage

interface RecoveryDurabilityGate {
    fun awaitProtected(
        lineage: ClusterLineage,
        position: Long,
    ): CompletionStage<Unit>
}
