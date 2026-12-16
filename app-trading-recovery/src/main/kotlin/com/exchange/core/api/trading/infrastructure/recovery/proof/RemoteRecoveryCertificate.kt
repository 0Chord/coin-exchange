package com.exchange.core.api.trading.infrastructure.recovery.proof

import com.exchange.core.trading.request.topology.ClusterLineage

/** 백업 파일과 실행 번들의 검증·강제 동기화를 마친 뒤에만 발행한다. */
@ConsistentCopyVisibility
data class RemoteRecoveryCertificate internal constructor(
    val lineage: ClusterLineage,
    val authorityEpoch: Long,
    val recoverableThrough: Long,
    val recoveryManifestSha256: String,
    val executionManifestSha256: String,
) {
    init {
        require(authorityEpoch > 0 && recoverableThrough >= 0)
        require(recoveryManifestSha256.matches(Regex("[0-9a-f]{64}")))
        require(executionManifestSha256.matches(Regex("[0-9a-f]{64}")))
    }
}
