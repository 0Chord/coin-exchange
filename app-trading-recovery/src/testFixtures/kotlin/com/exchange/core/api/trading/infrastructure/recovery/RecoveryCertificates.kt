package com.exchange.core.api.trading.infrastructure.recovery

import com.exchange.core.api.trading.infrastructure.recovery.proof.RemoteRecoveryCertificate
import com.exchange.core.trading.request.topology.ClusterLineage

fun testRecoveryCertificate(
    lineage: ClusterLineage,
    authorityEpoch: Long,
    through: Long,
    manifest: String,
    execution: String,
) = RemoteRecoveryCertificate(lineage, authorityEpoch, through, manifest, execution)
