package com.exchange.core.api.trading.infrastructure.recovery.gate

import com.exchange.core.api.trading.infrastructure.recovery.proof.RemotePrefixProof
import com.exchange.core.trading.request.topology.ClusterLineage

class RecoveryMemberIdentity(
    val lineage: ClusterLineage,
    val clusterId: Int,
    val runId: String?,
    val executionManifestSha256: String,
) {
    internal fun requireProof(proof: RemotePrefixProof) {
        require(proof.lineage == lineage && proof.clusterId == clusterId && proof.executionManifestSha256 == executionManifestSha256)
    }
}
