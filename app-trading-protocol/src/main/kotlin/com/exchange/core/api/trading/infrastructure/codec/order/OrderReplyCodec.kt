package com.exchange.core.api.trading.infrastructure.codec.order

import com.exchange.core.api.trading.infrastructure.codec.AdmissionMessageFormat
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedResponseMapper
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingReply
import com.exchange.core.api.trading.infrastructure.codec.dispatch.DispatchMapper
import com.exchange.core.api.trading.infrastructure.codec.dispatch.OrderWireChecks
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitDeliveryReply
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitMarketSettlementProgress
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec.Companion.HEADER_BYTES
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec.Companion.MAX_MARKETS
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec.Companion.REPLY_KIND
import com.exchange.core.trading.policy.PolicyCodec
import com.exchange.core.trading.request.execution.TradingLifecycle
import com.exchange.core.trading.request.topology.TradingServiceRole
import com.google.protobuf.ByteString
import com.exchange.core.api.trading.infrastructure.codec.generated.BoundedTradingReply as WireControlReply

internal class OrderReplyCodec(
    private val inputContractVersion: Int,
    private val frame: OrderDeliveryFrame,
    private val fields: DispatchMapper,
) {
    fun encodeReply(reply: SplitOrderDeliveryReply): ByteArray {
        require(reply.correlationId >= 0 && reply.appliedLogPosition >= 0 && reply.settlementProgress == null)
        val builder =
            SplitDeliveryReply
                .newBuilder()
                .setCorrelationId(reply.correlationId)
                .setCode(OrderWireChecks.text(reply.code))
                .setRole(fields.role(reply.role))
                .setLineage(fields.lineage(reply.lineage))
                .setTopologySha256(OrderWireChecks.fingerprint(reply.topologySha256))
                .setAppliedLogPosition(reply.appliedLogPosition)
        requirePolicyReply(reply)
        reply.policy?.let { builder.policy = ByteString.copyFrom(PolicyCodec.encodeReply(it)) }
        reply.ack?.let { builder.ack = fields.ack(it) }
        reply.expectedSequence?.let {
            require(it > 0)
            builder.expectedSequence = it
        }
        val control = reply.control
        if (control != null) {
            require(control.correlationId == reply.correlationId) { "nested control correlation differs" }
            require(control.admission?.stamp == null || inputContractVersion == 2)
            require(control.markets.size <= MAX_MARKETS)
            val wire = BoundedResponseMapper.toWire(control)
            BoundedResponseMapper.fromWire(wire)
            if (inputContractVersion == 2) {
                val bytes = wire.toByteArray()
                frame.scanContractFields(bytes, 0, bytes.size, WireControlReply.getDescriptor())
            }
            if (inputContractVersion == 1) OrderWireChecks.known(wire)
            builder.control = wire
            if (control.markets.any { it.dispatchIssued != null }) {
                require(inputContractVersion == 2)
                require(reply.role == TradingServiceRole.FUNDS && reply.code == "PROGRESS" && control.code == "PROGRESS")
                for (market in control.markets) {
                    val issued = requireNotNull(market.dispatchIssued)
                    val settledResult = requireNotNull(market.settledResultThrough)
                    val settledDispatch = market.settledDispatchThrough ?: settledResult
                    require(settledDispatch in 0..minOf(issued, settledResult)) { "settled dispatch exceeds its frontier" }
                    val progress =
                        SplitMarketSettlementProgress
                            .newBuilder()
                            .setMarketId(OrderWireChecks.text(market.marketId))
                            .setDispatchIssued(issued)
                            .setSettledResultThrough(settledResult)
                    if (settledResult != settledDispatch) progress.settledDispatchThrough = settledDispatch
                    builder.addSettlementProgress(progress)
                }
            }
        }
        reply.lifecycle?.let { builder.lifecycle = TradingLifecycle.valueOf(it).name }
        reply.preparedActivationSha256?.let {
            require(inputContractVersion == 2 && reply.code == "DESCRIBED")
            builder.preparedActivationSha256 = OrderWireChecks.fingerprint(it)
        }
        reply.cancellation?.let {
            require(inputContractVersion == 2) { "cancellation receipt requires wire contract 2" }
            builder.cancellation = fields.receipt(it)
        }
        return frame.frame(REPLY_KIND, builder.build())
    }

    fun decodeReply(
        bytes: ByteArray,
        offset: Int = 0,
        length: Int = bytes.size - offset,
    ): SplitOrderDeliveryReply =
        AdmissionMessageFormat.readValues {
            frame.validate(bytes, offset, length, REPLY_KIND)
            frame.scanContractFields(bytes, offset + HEADER_BYTES, length - HEADER_BYTES, SplitDeliveryReply.getDescriptor())
            val wire = SplitDeliveryReply.parser().parseFrom(bytes, offset + HEADER_BYTES, length - HEADER_BYTES)
            if (inputContractVersion == 1) OrderWireChecks.known(wire)
            OrderWireChecks.complete(
                wire,
                setOf(
                    "ack",
                    "expected_sequence",
                    "control",
                    "lifecycle",
                    "cancellation",
                    "settlement_progress",
                    "prepared_activation_sha256",
                    "policy",
                ),
            )
            require(!wire.hasPreparedActivationSha256() || (inputContractVersion == 2 && wire.code == "DESCRIBED"))
            require(wire.correlationId >= 0 && wire.appliedLogPosition >= 0)
            val replyRole = fields.role(wire.role)
            SplitOrderDeliveryReply(
                wire.correlationId,
                OrderWireChecks.text(wire.code),
                replyRole,
                fields.lineage(wire.lineage),
                OrderWireChecks.fingerprint(wire.topologySha256),
                wire.appliedLogPosition,
                if (wire.hasAck()) fields.ack(wire.ack) else null,
                if (wire.hasExpectedSequence()) wire.expectedSequence.also { require(it > 0) } else null,
                decodeControlReply(wire, replyRole),
                if (wire.hasLifecycle()) TradingLifecycle.valueOf(wire.lifecycle).name else null,
                if (wire.hasCancellation()) fields.receipt(wire.cancellation) else null,
                preparedActivationSha256 =
                    if (wire.hasPreparedActivationSha256()) {
                        OrderWireChecks.fingerprint(
                            wire.preparedActivationSha256,
                        )
                    } else {
                        null
                    },
                policy = if (wire.hasPolicy()) PolicyCodec.decodeReply(wire.policy.toByteArray()) else null,
            ).also(::requirePolicyReply)
        }

    private fun requirePolicyReply(reply: SplitOrderDeliveryReply) {
        require((reply.code == "POLICY") == (reply.policy != null))
        if (reply.policy == null) return
        require(inputContractVersion == 2 && reply.role != TradingServiceRole.INTEGRATED)
        if (reply.role == TradingServiceRole.MATCHING) {
            require(reply.policy.status in setOf("DECIDED", "READY", "CONFLICT", "INVALID", "UNSUPPORTED"))
        }
        require(reply.ack == null && reply.expectedSequence == null && reply.control == null && reply.cancellation == null)
    }

    private fun decodeControlReply(
        wire: SplitDeliveryReply,
        replyRole: TradingServiceRole,
    ): BoundedTradingReply? {
        if (!wire.hasControl()) {
            require(wire.settlementProgressCount == 0)
            return null
        }
        require(wire.control.marketsCount <= MAX_MARKETS)
        val control = BoundedResponseMapper.fromWire(wire.control)
        require(control.correlationId == wire.correlationId) { "nested control correlation differs" }
        if (wire.settlementProgressCount == 0) return control
        require(replyRole == TradingServiceRole.FUNDS && wire.code == "PROGRESS" && control.code == "PROGRESS")
        require(wire.settlementProgressCount == control.markets.size)
        val markets =
            control.markets.zip(wire.settlementProgressList) { market, settled ->
                OrderWireChecks.complete(settled, setOf("settled_dispatch_through"))
                require(market.marketId == settled.marketId)
                val settledDispatch =
                    if (settled.hasSettledDispatchThrough()) settled.settledDispatchThrough else settled.settledResultThrough
                require(settledDispatch in 0..minOf(settled.dispatchIssued, settled.settledResultThrough)) {
                    "settled dispatch exceeds its frontier"
                }
                market.copy(
                    dispatchIssued = settled.dispatchIssued,
                    settledResultThrough = settled.settledResultThrough,
                    settledDispatchThrough = settledDispatch,
                )
            }
        return control.copy(markets = markets)
    }
}
