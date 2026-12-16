package com.exchange.core.api.trading.infrastructure.recovery.gate

import com.exchange.core.api.trading.infrastructure.recovery.proof.RemoteRecoveryCertificate
import com.exchange.core.api.trading.infrastructure.recovery.proof.RemoteRecoveryFiles

class SplitRecoveryAuthority(
    private val market: String,
    private val authorityEpoch: Long,
    private val authorityId: String,
    private val funds: RecoveryMemberIdentity,
    private val matching: RecoveryMemberIdentity,
) {
    fun certify(
        next: SplitRemoteRecoveryCut,
        previous: SplitRemoteRecoveryCut?,
    ): RemoteRecoveryCertificate {
        require(next.authorityEpoch == authorityEpoch && next.authorityId == authorityId && next.market == market) {
            "외부 복구 위치의 권한 또는 세대가 다릅니다"
        }
        require(next.fundsRunId == funds.runId && next.matchingRunId == matching.runId) {
            "외부 복구 위치의 거래 실행 ID가 다릅니다"
        }
        funds.requireProof(next.funds)
        matching.requireProof(next.matching)
        if (previous != null) requireContinuation(next, previous)
        return RemoteRecoveryCertificate(
            lineage = next.funds.lineage,
            authorityEpoch = next.authorityEpoch,
            recoverableThrough = next.funds.appliedThrough,
            recoveryManifestSha256 = RemoteRecoveryFiles.sha256(next.encode()),
            executionManifestSha256 = funds.executionManifestSha256,
        )
    }

    private fun requireContinuation(
        next: SplitRemoteRecoveryCut,
        previous: SplitRemoteRecoveryCut,
    ) {
        require(next.fundsOrigin == previous.fundsOrigin && next.matchingOrigin == previous.matchingOrigin) {
            "양쪽 외부 Archive의 시작 기록이 바뀌었습니다"
        }
        require(
            next.funds.recoverableThrough >= previous.funds.recoverableThrough &&
                next.matching.recoverableThrough >= previous.matching.recoverableThrough &&
                next.funds.appliedThrough >= previous.funds.appliedThrough &&
                next.matching.appliedThrough >= previous.matching.appliedThrough,
        ) { "외부 복구 위치가 후퇴했습니다" }
        val sameFundsProof = next.funds.recoverableThrough != previous.funds.recoverableThrough || next.funds == previous.funds
        val sameMatchingProof =
            next.matching.recoverableThrough != previous.matching.recoverableThrough || next.matching == previous.matching
        require(sameFundsProof && sameMatchingProof) { "같은 외부 복구 위치의 증명이 달라졌습니다" }
    }
}
