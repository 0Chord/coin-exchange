package com.exchange.core.api.trading.infrastructure.codec

import com.exchange.core.api.trading.infrastructure.codec.order.PolicySignature
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCommand
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryReply
import com.exchange.core.trading.policy.PolicyAction
import com.exchange.core.trading.policy.PolicyCodec
import com.exchange.core.trading.policy.PolicyFrame
import com.exchange.core.trading.policy.PolicyReply
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingServiceRole
import org.junit.jupiter.api.Test
import java.security.KeyPairGenerator
import java.util.Base64
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class PolicyTransferCodecTest {
    private val keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    private val publicKey = Base64.getEncoder().encodeToString(keys.public.encoded)
    private val privateKey = Base64.getEncoder().encodeToString(keys.private.encoded)
    private val codec = SplitOrderDeliveryCodec(2)
    private val hash = "a".repeat(64)

    @Test
    fun `최대 정책 조각은 서명을 보존하고 한 바이트 손상과 다른 키는 검증하지 못한다`() {
        val payload = ByteArray(PolicyFrame.PART_BYTES) { it.toByte() }
        val frame = PolicyFrame(PolicyAction.PART, "1:2", 3, "promotion", hash, hash, payload.size, payload = payload)
        val signature = PolicySignature.sign(frame, privateKey)
        val command = SplitOrderDeliveryCommand.ApplyPolicy(frame, signature)
        val bytes = codec.encode(47, command)
        val decoded = assertIs<SplitOrderDeliveryCommand.ApplyPolicy>(codec.decode(bytes).command)
        assertContentEquals(PolicyCodec.encodeFrame(frame), PolicyCodec.encodeFrame(decoded.frame))
        assertContentEquals(signature, decoded.signature)
        assertTrue(PolicySignature.verify(decoded.frame, decoded.signature, publicKey))
        val wrongKey = KeyPairGenerator.getInstance("Ed25519").generateKeyPair().public
        assertFalse(PolicySignature.verify(frame, signature, Base64.getEncoder().encodeToString(wrongKey.encoded)))
        assertFalse(PolicySignature.verify(frame, ByteArray(64) { -1 }, publicKey))
        assertFalse(PolicySignature.verify(frame, signature, "not-a-key"))
        decoded.frame.payload[0] = 1
        assertFalse(PolicySignature.verify(decoded.frame, decoded.signature, publicKey))
        assertFailsWith<IllegalArgumentException> { codec.encode(47, SplitOrderDeliveryCommand.ApplyPolicy(frame, ByteArray(63))) }
        assertFailsWith<IllegalArgumentException> { SplitOrderDeliveryCodec(1).encode(47, command) }
    }

    @Test
    fun `정책 응답은 명시적 버전과 결과가 모두 필요하다`() {
        val reply =
            SplitOrderDeliveryReply(47, "POLICY", TradingServiceRole.FUNDS, ClusterLineage(1, 2), hash, 128, policy = PolicyReply("READY"))
        assertEquals(reply, codec.decodeReply(codec.encodeReply(reply)))
        assertFailsWith<IllegalArgumentException> { codec.encodeReply(reply.copy(policy = null)) }
        assertFailsWith<IllegalArgumentException> { codec.encodeReply(reply.copy(code = "ACCEPTED")) }
        assertFailsWith<IllegalArgumentException> { SplitOrderDeliveryCodec(1).encodeReply(reply) }
    }
}
