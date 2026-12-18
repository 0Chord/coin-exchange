package com.exchange.core.api.market.api

import com.exchange.core.api.trading.infrastructure.aeron.market.AeronPolicyDelivery
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitOrderDeliveryConnectAttempt
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitOrderDeliveryConnection
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitOrderDeliveryConnectionFactory
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitOrderDeliveryEndpoint
import com.exchange.core.api.trading.infrastructure.codec.order.PolicySignature
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCommand
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryReply
import com.exchange.core.common.UserId
import com.exchange.core.trading.policy.PolicyAction
import com.exchange.core.trading.policy.PolicyCodec
import com.exchange.core.trading.policy.PolicyDecision
import com.exchange.core.trading.policy.PolicyMemberChange
import com.exchange.core.trading.policy.PolicyOutcome
import com.exchange.core.trading.policy.PolicyReply
import com.exchange.core.trading.policy.TradingPolicyChange
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingServiceRole
import java.security.KeyPairGenerator
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AeronPolicyDeliveryTest {
    private val keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    private val secret = Base64.getEncoder().encodeToString(keys.private.encoded)
    private val publicKey = Base64.getEncoder().encodeToString(keys.public.encoded)
    private val codec = SplitOrderDeliveryCodec(2)
    private val endpoint = SplitOrderDeliveryEndpoint("driver", "0=localhost:9000", "localhost:0", 0, 2)
    private val topology = "b".repeat(64)
    private val lineage = ClusterLineage(11, 12)
    private val change =
        TradingPolicyChange(
            "11:12",
            1,
            "new-tier",
            "",
            1,
            3,
            null,
            List(512) { PolicyMemberChange(UserId("user-$it"), 0, "VIP") },
        )
    private val decision =
        PolicyDecision(1, change.changeId, PolicyCodec.hash(PolicyCodec.encodeChange(change)), PolicyOutcome.APPLIED, 9, 1, 3)

    @Test
    fun `서명된 분할 프레임만 전송하고 확정 응답을 잃으면 기존 결정을 먼저 조회한다`() {
        val actions = mutableListOf<PolicyAction>()
        var applied = false
        val delivery =
            delivery { action, response ->
                actions.add(action)
                if (applied) {
                    response.copy(policy = PolicyReply("DECIDED", decision))
                } else if (action == PolicyAction.COMMIT) {
                    applied = true
                    throw IllegalStateException("lost confirmation")
                } else {
                    response
                }
            }
        assertNull(delivery.deliver(change, false))
        assertEquals(PolicyAction.BEGIN, actions.first())
        assertTrue(actions.count { it == PolicyAction.PART } > 1)
        assertEquals(listOf(PolicyAction.SEAL, PolicyAction.COMMIT), actions.takeLast(2))
        actions.clear()
        assertEquals(decision, delivery.deliver(change, false))
        assertEquals(listOf(PolicyAction.BEGIN), actions)
    }

    @Test
    fun `다른 계보와 지문과 처리 번호를 가진 결과는 확정으로 인정하지 않는다`() {
        val decided = PolicyReply("DECIDED", decision)
        assertNull(delivery { _, it -> it.copy(policy = decided, lineage = ClusterLineage(99, 12)) }.deliver(change, false))
        assertNull(delivery { _, it -> it.copy(policy = decided, topologySha256 = "a".repeat(64)) }.deliver(change, false))
        val wrong = listOf(decision.copy(changeSeq = 2), decision.copy(changeId = "other"), decision.copy(commandHash = "0".repeat(64)))
        for (other in wrong) {
            assertNull(delivery { _, it -> it.copy(policy = PolicyReply("DECIDED", other)) }.deliver(change, false))
        }
    }

    private fun delivery(respond: (PolicyAction, SplitOrderDeliveryReply) -> SplitOrderDeliveryReply): AeronPolicyDelivery {
        val factory =
            SplitOrderDeliveryConnectionFactory { _, _, receive ->
                object : SplitOrderDeliveryConnectAttempt {
                    override fun close() = Unit

                    override fun poll() =
                        object : SplitOrderDeliveryConnection {
                            override val isClosed = false

                            override fun poll() = 0

                            override fun keepAlive() = true

                            override fun close() = Unit

                            override fun offer(bytes: ByteArray): Long {
                                val envelope = codec.decode(bytes)
                                val command = envelope.command as SplitOrderDeliveryCommand.ApplyPolicy
                                assertTrue(PolicySignature.verify(command.frame, command.signature, publicKey))
                                val reply =
                                    SplitOrderDeliveryReply(
                                        envelope.correlationId,
                                        "POLICY",
                                        TradingServiceRole.FUNDS,
                                        lineage,
                                        topology,
                                        10,
                                        lifecycle = "RUNNING",
                                        policy = PolicyReply("READY"),
                                    )
                                receive(respond(command.frame.action, reply))
                                return 1L
                            }
                        }
                }
            }
        return AeronPolicyDelivery(listOf(endpoint), lineage, topology, secret, publicKey, factory)
    }
}
