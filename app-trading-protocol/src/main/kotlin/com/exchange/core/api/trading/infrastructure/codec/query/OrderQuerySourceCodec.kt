package com.exchange.core.api.trading.infrastructure.codec.query

import com.exchange.core.api.trading.infrastructure.codec.dispatch.OrderReservationMapper
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitMarketContext
import com.exchange.core.api.trading.infrastructure.codec.ledger.FundsLedgerBatchCodec
import com.exchange.core.api.trading.infrastructure.codec.ledger.SettlementFactCodec
import com.exchange.core.api.trading.infrastructure.codec.order.OrderDeliveryFrame
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCommand
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCommand
import com.exchange.core.common.MarketId
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.protocol.result.MatchingResultStream
import com.exchange.core.trading.request.topology.TradingMarketContext
import com.exchange.core.trading.request.topology.TradingServiceRole
import java.nio.ByteBuffer
import java.nio.ByteOrder

class OrderQuerySourceCodec(
    private val inputVersion: Int = 2,
) {
    private val marketFields = OrderReservationMapper(inputVersion)
    private val contextFrame = OrderDeliveryFrame(inputVersion)
    private val orders = SplitOrderDeliveryCodec(inputVersion)
    private val results = SplitResultDeliveryCodec(inputVersion)

    fun encode(
        correlation: Long,
        command: OrderQuerySourceCommand,
    ): ByteArray = QueryCommandCodec.encode(correlation, command)

    fun decode(bytes: ByteArray): OrderQuerySourceEnvelope = QueryCommandCodec.decode(bytes)

    fun encodeReply(reply: OrderQuerySourceReply): ByteArray {
        reply.admission?.let { admission -> return admissionBytes(reply.correlationId, admission) }
        reply.result?.let { result -> return resultBytes(reply.correlationId, result) }
        reply.settlement?.let { fact ->
            require(reply.correlationId > 0)
            val payload = SettlementFactCodec.encode(fact)
            return QuerySourceFrame.frame(SETTLEMENT_REPLY, SETTLEMENT_VERSION, SplitResultDeliveryCodec.MAX_MESSAGE_BYTES) {
                writeLong(reply.correlationId)
                write(payload)
            }
        }
        reply.ledgerBatch?.let { batch ->
            require(reply.correlationId > 0)
            return QuerySourceFrame.frame(LEDGER_REPLY, RECOVERY_VERSION, SplitResultDeliveryCodec.MAX_MESSAGE_BYTES) {
                writeLong(reply.correlationId)
                FundsLedgerBatchCodec.write(this, batch)
            }
        }
        val version = if (reply.ledgerProgress != null || reply.recovery != null) RECOVERY_VERSION else reply.capabilityVersion
        require(version != RECOVERY_VERSION || reply.capabilityVersion == SETTLEMENT_VERSION)
        val maxBytes = if (reply.recovery != null) SplitResultDeliveryCodec.MAX_MESSAGE_BYTES else MAX_CONTROL_BYTES
        return QuerySourceFrame.frame(REPLY, version, maxBytes) {
            require(reply.correlationId > 0)
            writeLong(reply.correlationId)
            text(reply.code)
            text(requireNotNull(reply.role).name)
            lineage(requireNotNull(reply.lineage))
            text(reply.topologySha256)
            writeBoolean(reply.consumerId.isNotEmpty())
            if (reply.consumerId.isNotEmpty()) text(reply.consumerId)
            require(reply.streams.size <= MAX_MARKETS && reply.streams.keys == reply.contexts.keys)
            writeInt(reply.streams.size)
            for ((market, stream) in reply.streams.toSortedMap()) {
                text(market)
                lineage(stream.matchingLineage)
                lineage(stream.fundsLineage)
                writeLong(stream.ownershipEpoch)
                writeLong(stream.configurationVersion)
                val contextBytes = marketFields.context(reply.contexts.getValue(market)).toByteArray()
                writeInt(contextBytes.size)
                write(contextBytes)
            }
            require(reply.progress.size <= MAX_MARKETS + 1)
            writeInt(reply.progress.size)
            for (progress in reply.progress) {
                require(progress.retiredThrough in 0..progress.issued && progress.financialThrough >= 0)
                market(progress.market)
                writeLong(progress.issued)
                writeLong(progress.retiredThrough)
                writeLong(progress.financialThrough)
                if (version >= SETTLEMENT_VERSION) writeSettlementProgress(progress.settlement)
            }
            require(reply.inputContractVersion in 1..2)
            writeInt(reply.inputContractVersion)
            if (version == RECOVERY_VERSION) {
                writeLedgerProgress(reply.ledgerProgress)
                writeRecovery(reply.recovery)
            }
        }
    }

    fun decodeReply(bytes: ByteArray): OrderQuerySourceReply {
        val controlFrame = bytes.size >= 4 && bytes[0].toInt() == 0 && bytes[1].toInt() == SCHEMA
        val version = if (controlFrame) bytes[2].toInt() else 1
        if (controlFrame && version == SETTLEMENT_VERSION && bytes[3].toInt() == SETTLEMENT_REPLY) {
            return QuerySourceFrame.read(bytes, SETTLEMENT_REPLY, SETTLEMENT_VERSION, SplitResultDeliveryCodec.MAX_MESSAGE_BYTES) {
                val correlation = readLong()
                require(correlation > 0)
                val fact = SettlementFactCodec.read(this)
                OrderQuerySourceReply(correlation, "FACT", settlement = fact, capabilityVersion = SETTLEMENT_VERSION)
            }
        }
        if (controlFrame && version == RECOVERY_VERSION && bytes[3].toInt() == LEDGER_REPLY) {
            return QuerySourceFrame.read(bytes, LEDGER_REPLY, RECOVERY_VERSION, SplitResultDeliveryCodec.MAX_MESSAGE_BYTES) {
                val correlation = readLong()
                require(correlation > 0)
                val batch = FundsLedgerBatchCodec.read(this)
                require((bytes.size - 4 - Long.SIZE_BYTES).toLong() <= batch.canonicalBytes)
                OrderQuerySourceReply(correlation, "FACT", ledgerBatch = batch, capabilityVersion = SETTLEMENT_VERSION)
            }
        }
        if (!controlFrame && bytes.size >= 12) {
            val peek = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            if (peek.getShort(0).toInt() == 89) {
                val envelope = results.decode(bytes)
                val command = requireNotNull(envelope.command as? SplitResultDeliveryCommand.Apply) { "query reply requires matching fact" }
                return OrderQuerySourceReply(envelope.correlationId, "FACT", result = command.result, inputContractVersion = inputVersion)
            }
            if (peek.getShort(4).toInt() == 88) {
                val envelope = orders.decode(bytes)
                val command = requireNotNull(envelope.command as? SplitOrderDeliveryCommand.Apply) { "query reply requires admission fact" }
                return OrderQuerySourceReply(envelope.correlationId, "FACT", admission = command.input, inputContractVersion = inputVersion)
            }
        }
        return decodeControl(bytes, version)
    }

    private fun decodeControl(
        bytes: ByteArray,
        version: Int,
    ): OrderQuerySourceReply {
        val maxBytes = if (version == RECOVERY_VERSION) SplitResultDeliveryCodec.MAX_MESSAGE_BYTES else MAX_CONTROL_BYTES
        return QuerySourceFrame.read(bytes, REPLY, version, maxBytes) {
            val correlation = readLong()
            require(correlation > 0)
            val code = text()
            val role = TradingServiceRole.valueOf(text())
            val lineage = lineage()
            val topology = text()
            require(topology.matches(Regex("[a-f0-9]{64}")))
            val consumerId = if (readBoolean()) text() else ""
            val streams = linkedMapOf<String, MatchingResultStream>()
            val contexts = linkedMapOf<String, TradingMarketContext>()
            repeat(count(MAX_MARKETS)) {
                val market = text()
                val stream =
                    MatchingResultStream(
                        matchingLineage = lineage(),
                        fundsLineage = lineage(),
                        marketId = MarketId(market),
                        ownershipEpoch = readLong(),
                        configurationVersion = readLong(),
                    )
                val previousStream = streams.put(market, stream)
                require(previousStream == null)
                val contextBytes = blob()
                contextFrame.scanContractFields(contextBytes, 0, contextBytes.size, SplitMarketContext.getDescriptor())
                val wireContext = SplitMarketContext.parseFrom(contextBytes)
                val context = marketFields.context(wireContext)
                require(context.market.marketId.value == market)
                contexts[market] = context
            }
            val progress = readProgress(version >= SETTLEMENT_VERSION)
            val inputContractVersion = readInt()
            require(inputContractVersion in 1..2)
            val ledgerProgress = if (version == RECOVERY_VERSION) readLedgerProgress() else null
            val recovery = if (version == RECOVERY_VERSION) readRecovery() else null
            require(ledgerProgress == null || role == TradingServiceRole.FUNDS)
            if (recovery != null) {
                require(code == "RECOVERY" && role != TradingServiceRole.INTEGRATED && streams.size == 1)
                require(recovery.orders.all { (it.assetId != null) == (role == TradingServiceRole.FUNDS) })
                require(if (role == TradingServiceRole.FUNDS) ledgerProgress != null else recovery.balances.isEmpty())
            }
            OrderQuerySourceReply(
                correlationId = correlation,
                code = code,
                role = role,
                lineage = lineage,
                topologySha256 = topology,
                consumerId = consumerId,
                streams = streams,
                contexts = contexts,
                progress = progress,
                inputContractVersion = inputContractVersion,
                capabilityVersion = minOf(version, SETTLEMENT_VERSION),
                ledgerProgress = ledgerProgress,
                recovery = recovery,
            )
        }
    }

    fun admissionBytes(
        correlation: Long,
        input: FundsOrderDispatch,
    ) = orders.encode(correlation, SplitOrderDeliveryCommand.Apply(input))

    fun resultBytes(
        correlation: Long,
        result: MatchingResultEnvelope,
    ) = results.encode(correlation, SplitResultDeliveryCommand.Apply(result))

    companion object {
        const val SCHEMA = 90
        const val MAX_CONTROL_BYTES = 512 * 1_024
        const val MAX_MARKETS = 128

        const val RECOVERY_PAGE_ROWS = 512
        internal const val COMMAND = 1
        private const val REPLY = 2
        private const val SETTLEMENT_REPLY = 3
        private const val LEDGER_REPLY = 4
        private const val SETTLEMENT_VERSION = 2
        internal const val RECOVERY_VERSION = 3

        fun isQueryFrame(
            buffer: org.agrona.DirectBuffer,
            offset: Int,
            length: Int,
        ): Boolean =
            length >= 4 && (buffer.getShort(offset, ByteOrder.BIG_ENDIAN).toInt() and 65535) == SCHEMA &&
                (buffer.getByte(offset + 2).toInt() == 1 || buffer.getByte(offset + 2).toInt() == RECOVERY_VERSION) &&
                buffer.getByte(offset + 3).toInt() == COMMAND
    }
}
