package com.exchange.core.trading

import com.exchange.core.common.UserId
import com.exchange.core.trading.policy.PolicyAction
import com.exchange.core.trading.policy.PolicyCodec
import com.exchange.core.trading.policy.PolicyFrame
import com.exchange.core.trading.policy.PolicyMemberChange
import com.exchange.core.trading.policy.PolicyOutcome
import com.exchange.core.trading.policy.PolicyTopology
import com.exchange.core.trading.policy.PolicyTransfer
import com.exchange.core.trading.policy.PolicyValidation
import com.exchange.core.trading.policy.TradingPolicyChange
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TradingPolicyDeliveryTest {
    private val f = FundsResultTestFixture(300, 500, inputContractVersion = 2, quoteAssetScale = 0)
    private var funds = f.owner()
    private var nextPosition = 80L
    private val seed = PolicyTopology.seed(f.manifest, f.configuration.assignments)
    private val p1 = PolicyValidation.revise(seed, seed.copy(version = 1))
    private val change = TradingPolicyChange("1:2", 1, "new-rules", "", 7, 0, p1)
    private val frames = PolicyTransfer.transfer(change)
    private val abort = PolicyTransfer.transfer(change, true).last()

    private fun submit(frame: PolicyFrame) = funds.policy(frame, nextPosition++)

    private fun restore() {
        val saved = funds.fundsRecoveryState()
        funds = f.owner(false).also { it.restoreFundsRecoveryState(saved, f.calculator) }
    }

    @Test
    fun `조각이 누락되면 이전 정책을 유지하고 복원 후 뒤섞인 조각과 재전송을 한번만 반영한다`() {
        val large = change.copy(members = List(175) { PolicyMemberChange(UserId("u${it.toString().padStart(44, '0')}"), 0, "NORMAL") })
        val parts = PolicyTransfer.transfer(large)
        val chunks = parts.filter { it.action == PolicyAction.PART }
        assertTrue(chunks.size > 1)
        assertEquals("MISSING_BEGIN", submit(chunks.last()).status)
        assertEquals("READY", submit(parts.first()).status)
        assertEquals("CONFLICT", submit(frames.first()).status)
        assertEquals("READY", submit(chunks.last()).status)
        assertEquals("INCOMPLETE", submit(parts[parts.lastIndex - 1]).status)
        assertEquals("NOT_SEALED", submit(parts.last()).status)
        restore()
        assertNull(
            funds
                .fundsRecoveryState()
                .financial.policySnapshot
                ?.release,
        )
        assertEquals("READY", submit(chunks.last()).status)
        val forged = chunks.last().also { it.payload[0] = (it.payload[0].toInt() xor 1).toByte() }
        assertEquals("INVALID_PART", submit(forged).status)
        chunks.dropLast(1).reversed().forEach { assertEquals("READY", submit(it).status) }
        assertEquals("READY", submit(parts[parts.lastIndex - 1]).status)
        restore()
        val result = submit(parts.last())
        assertEquals(PolicyOutcome.APPLIED, result.decision?.outcome)
        restore()
        assertEquals(result, submit(PolicyTransfer.transfer(large, true).last()))
        val snapshot = requireNotNull(funds.fundsRecoveryState().financial.policySnapshot)
        assertEquals(175, snapshot.members.size)
        assertEquals(1L, snapshot.release?.version)
        assertNull(snapshot.pending)
        val bytes = PolicyCodec.encodeSnapshot(snapshot)
        bytes[bytes.lastIndex] = 0
        bytes[bytes.lastIndex - 1] = (bytes[bytes.lastIndex - 1].toInt() xor 1).toByte()
        assertFailsWith<IllegalArgumentException> { PolicyCodec.decodeSnapshot(bytes) }
    }

    @Test
    fun `폐기와 확정은 서로 뒤집을 수 없고 누락된 변경을 건너뛰지 않는다`() {
        frames.dropLast(1).forEach { submit(it) }
        val cancelled = submit(abort)
        assertEquals(PolicyOutcome.ABORTED, cancelled.decision?.outcome)
        restore()
        assertEquals(cancelled, submit(frames.last()))
        assertNull(
            funds
                .fundsRecoveryState()
                .financial.policySnapshot
                ?.release,
        )
        val next = change.copy(changeSeq = 2, changeId = "next", previousHash = frames.first().commandHash)
        assertEquals("SEQUENCE_MISMATCH", submit(PolicyTransfer.transfer(next.copy(changeSeq = 3)).first()).status)
        assertEquals("SEQUENCE_MISMATCH", submit(PolicyTransfer.transfer(next.copy(previousHash = "0".repeat(64))).first()).status)
        val success = PolicyTransfer.transfer(next).map(::submit).last()
        assertEquals(PolicyOutcome.APPLIED, success.decision?.outcome)
        val stale = next.copy(changeSeq = 3, changeId = "stale", previousHash = requireNotNull(success.decision).commandHash)
        val denied = PolicyTransfer.transfer(stale).map(::submit).last()
        assertEquals(PolicyOutcome.REJECTED, denied.decision?.outcome)
        restore()
        assertEquals(
            1L,
            funds
                .fundsRecoveryState()
                .financial.policySnapshot
                ?.release
                ?.version,
        )
        assertEquals(denied, submit(PolicyTransfer.transfer(stale).first()))
    }

    @Test
    fun `회원 하나라도 예상 버전이 다르면 등급과 호가표를 모두 거절한다`() {
        val bad = change.copy(members = listOf(PolicyMemberChange(f.buyer, 0, "NORMAL"), PolicyMemberChange(f.seller, 1, null)))
        val denied = PolicyTransfer.transfer(bad).map(::submit).last()
        assertEquals(PolicyOutcome.REJECTED, denied.decision?.outcome)
        restore()
        val checkpoint = requireNotNull(funds.fundsRecoveryState().financial.policySnapshot)
        assertNull(checkpoint.release)
        assertTrue(checkpoint.members.isEmpty())
    }
}
