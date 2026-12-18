package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.trading.infrastructure.aeron.configuration.PolicyExpansion
import com.exchange.core.api.trading.infrastructure.aeron.configuration.SplitTradingConfiguration
import com.exchange.core.trading.policy.PolicyAction
import com.exchange.core.trading.policy.PolicyOutcome
import com.exchange.core.trading.policy.PolicyTransfer
import com.exchange.core.trading.protocol.MatchingIntakeLimits
import com.exchange.core.trading.protocol.dispatch.FundsDispatchLimits
import com.exchange.core.trading.request.topology.TradingServiceRole
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals

class PolicyExpansionTest {
    @TempDir lateinit var directory: Path

    @Test
    fun `정책 원문과 취소를 함께 보관할 공간이 부족하면 주문을 열기 전에 거부한다`() {
        val base = PolicyExpansionFixture(directory).original

        fun withLimits(
            readBytes: Long = base.deliveryLimits.maxReadBytes,
            matching: MatchingIntakeLimits = base.matchingLimits,
            dispatch: FundsDispatchLimits = base.dispatchLimits,
            key: String? = base.policyPublicKey,
        ) = SplitTradingConfiguration(
            base.topology,
            base.fundsDeclaration,
            base.matchingDeclaration,
            dispatchLimits = dispatch,
            matchingLimits = matching,
            deliveryLimits = base.deliveryLimits.copy(maxReadBytes = readBytes),
            inputContractVersion = 2,
            policyPublicKey = key,
        )
        val smallResult = MatchingIntakeLimits(base.matchingLimits.marketLimits, maxSingleResultBytes = 4_096)
        val smallDispatch = FundsDispatchLimits(base.dispatchLimits.marketLimits, maxDispatchBytes = 1_500)
        withLimits(4_000, smallResult, smallDispatch, key = null)
        withLimits()
        assertFailsWith<IllegalArgumentException> { withLimits(readBytes = 4_000) }
        assertFailsWith<IllegalArgumentException> { withLimits(matching = smallResult) }
        assertFailsWith<IllegalArgumentException> { withLimits(dispatch = smallDispatch) }
    }

    @Test
    fun `매칭 준비 전에는 확정할 수 없고 확장 예약 뒤에는 다른 계획으로 바꾸거나 폐기할 수 없다`() {
        val f = PolicyExpansionFixture(directory)
        val start = f.original
        val next = PolicyExpansion.next(start, f.second)
        val orders =
            start.topology.fundsManifest.markets
                .single()
                .market.marketId
        assertEquals(start.dispatchConfiguration.stream(orders), next.dispatchConfiguration.stream(orders))
        assertEquals(2L, next.dispatchConfiguration.stream(f.added.marketId).configurationVersion)
        assertEquals(next.topologySha256, PolicyExpansion.next(f.node(TradingServiceRole.MATCHING).configuration, f.second).topologySha256)
        assertNotEquals(start.topologySha256, next.topologySha256)
        val owner = start.funds()
        owner.initialize(start.topology.fundsManifest)
        var offset = 100L
        for (frame in PolicyTransfer.transfer(f.first)) owner.policy(frame, offset++)
        val expansion = PolicyTransfer.transfer(f.second)
        for (frame in expansion.dropLast(1)) assertEquals("READY", owner.policy(frame, offset++).status)
        assertEquals("INVALID_PHASE", owner.policy(expansion.last(), offset++).status)
        val lock = PolicyExpansion.lock(f.second)
        assertEquals("READY", owner.policy(lock, offset++, next.topology).status)
        val saved = owner.fundsRecoveryState()
        val restored = start.funds()
        restored.restoreFundsRecoveryState(saved, start.settlementCalculator())
        assertEquals(f.second.changeId, restored.sealedPolicyChange()?.changeId)
        assertEquals("LOCKED", restored.policy(PolicyTransfer.transfer(f.second, true).last(), offset++).status)
        val commit = PolicyExpansion.commit(start, f.second, mapOf(start.matchingLineage to 1L))
        assertEquals(PolicyAction.COMMIT_MARKETS, commit.action)
        val snapshot = restored.expandedPolicy(commit, offset++, next.topology)
        assertEquals(PolicyOutcome.APPLIED, snapshot.decision?.outcome)
        assertEquals(2L, snapshot.release?.configurationVersion)
        assertEquals(
            1L,
            restored
                .fundsRecoveryState()
                .financial.policySnapshot
                ?.release
                ?.configurationVersion,
        )
    }

    @Test
    fun `승인되지 않은 담당 변경과 누락된 매칭 증명은 거절한다`() {
        val f = PolicyExpansionFixture(directory)
        val forged = f.second.copy(addedMarkets = listOf(f.added.copy(matchingLineage = "8:9")))
        assertFailsWith<IllegalArgumentException> { PolicyExpansion.next(f.original, forged) }
        assertFailsWith<IllegalArgumentException> { PolicyExpansion.commit(f.original, f.second, emptyMap()) }
        assertFailsWith<IllegalArgumentException> { PolicyExpansion.commit(f.original, f.second, mapOf(f.original.matchingLineage to 0L)) }
    }
}
