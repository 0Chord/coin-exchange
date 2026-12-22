package com.exchange.core.api.trading.infrastructure.recovery.gate

import com.exchange.core.api.trading.infrastructure.recovery.proof.RemotePrefixProof
import com.exchange.core.api.trading.infrastructure.recovery.proof.RemoteRecoveryFiles
import com.exchange.core.api.trading.infrastructure.recovery.remoteTestProof
import com.exchange.core.trading.request.topology.ClusterLineage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class SplitRecoveryAuthorityTest {
    private val execution = "a".repeat(64)
    private val funds = RecoveryMemberIdentity(ClusterLineage(17, 1), 97, "funds", execution)
    private val matching = RecoveryMemberIdentity(ClusterLineage(17, 2), 98, "matching", execution)
    private val authority = SplitRecoveryAuthority("BTC-USDT", 1, "3".repeat(64), funds, matching)
    private val cut =
        SplitRemoteRecoveryCut(
            authorityEpoch = 1,
            market = "BTC-USDT",
            funds = proof(funds, 640, 512),
            matching = proof(matching, 384, 320),
            fundsRunId = "funds",
            matchingRunId = "matching",
            fundsOrigin = "1".repeat(64),
            matchingOrigin = "2".repeat(64),
            authorityId = "3".repeat(64),
        )

    @Test
    fun `저장 위치보다 자금 적용이 느리면 실제 적용한 구간까지만 증명하고 같은 증명은 재사용한다`() {
        val accepted = authority.certify(cut, null)
        assertEquals(512L, accepted.recoverableThrough)
        assertEquals(funds.lineage, accepted.lineage)
        assertEquals(execution, accepted.executionManifestSha256)
        assertEquals(RemoteRecoveryFiles.sha256(cut.encode()), accepted.recoveryManifestSha256)
        assertEquals(accepted, authority.certify(cut, cut))

        val next = cut.copy(funds = proof(funds, 768, 704), matching = proof(matching, 512, 384))
        assertEquals(704L, authority.certify(next, cut).recoverableThrough)
    }

    @Test
    fun `첫 복구에서도 다른 마켓 권한 실행물과 역할이 뒤바뀐 증명을 거절한다`() {
        val invalid =
            listOf(
                cut.copy(market = "ETH-USDT"),
                cut.copy(authorityId = "4".repeat(64)),
                cut.copy(authorityEpoch = 2, funds = cut.funds.copy(authorityEpoch = 2), matching = cut.matching.copy(authorityEpoch = 2)),
                cut.copy(fundsRunId = "other"),
                cut.copy(matchingRunId = "other"),
                cut.copy(funds = cut.matching, matching = cut.funds),
                cut.copy(funds = cut.funds.copy(clusterId = 99)),
                cut.copy(matching = cut.matching.copy(lineage = ClusterLineage(17, 3))),
                cut.copy(funds = cut.funds.copy(executionManifestSha256 = "b".repeat(64))),
                cut.copy(matching = cut.matching.copy(executionManifestSha256 = "b".repeat(64))),
            )
        for (other in invalid) assertFailsWith<IllegalArgumentException> { authority.certify(other, null) }
    }

    @Test
    fun `두 Archive 중 한쪽만 뒤로 가거나 같은 위치의 증명이 바뀌어도 거절한다`() {
        val invalid =
            listOf(
                cut.copy(funds = proof(funds, 608, 512)),
                cut.copy(matching = proof(matching, 352, 320)),
                cut.copy(funds = proof(funds, 768, 480)),
                cut.copy(matching = proof(matching, 512, 288)),
                cut.copy(fundsOrigin = "9".repeat(64)),
                cut.copy(matchingOrigin = "9".repeat(64)),
                cut.copy(funds = cut.funds.copy(tailChainSha256 = "7".repeat(64))),
                cut.copy(matching = cut.matching.copy(tailChainSha256 = "7".repeat(64))),
            )
        for (other in invalid) assertFailsWith<IllegalArgumentException> { authority.certify(other, cut) }
    }

    private fun proof(
        member: RecoveryMemberIdentity,
        through: Long,
        applied: Long,
    ): RemotePrefixProof =
        RemotePrefixProof
            .decode(remoteTestProof(member.lineage, 1, through, execution))
            .copy(clusterId = member.clusterId, genesisChain = true, appliedThrough = applied)
}
