package com.exchange.core.api.trading.infrastructure.aeron.cluster

import com.exchange.core.api.trading.infrastructure.codec.query.OrderQueryRecovery
import com.exchange.core.api.trading.infrastructure.codec.query.OrderQueryRecoveryOrder
import com.exchange.core.api.trading.infrastructure.codec.query.OrderQuerySourceCodec
import com.exchange.core.api.trading.infrastructure.codec.query.OrderQuerySourceCommand
import com.exchange.core.api.trading.infrastructure.codec.query.OrderQuerySourceProgress
import com.exchange.core.api.trading.infrastructure.codec.query.OrderQuerySourceReply
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec
import com.exchange.core.trading.protocol.result.SettlementFact
import com.exchange.core.trading.request.topology.TradingServiceRole
import io.aeron.cluster.service.ClientSession

internal class SplitQueryHandler(
    private val node: SplitTradingSession,
    private val replies: SplitClusterReplies,
) {
    fun handle(
        session: ClientSession?,
        bytes: ByteArray,
    ) {
        val envelope =
            try {
                replies.queryCodec.decode(bytes)
            } catch (_: IllegalArgumentException) {
                node.malformedMessages++
                return
            }
        val command = envelope.command
        val correlation = envelope.correlationId
        val source = node.configuration.queryRetention
        if (command is OrderQuerySourceCommand.DescribeRecovery || command is OrderQuerySourceCommand.ReadLedger) {
            if (session == null || !replies.canSend()) return
        }
        val reply =
            when {
                source == null -> queryReply(correlation, "DISABLED")
                !node.tradingReady -> queryReply(correlation, "NOT_READY")
                command == OrderQuerySourceCommand.Describe -> queryReply(correlation, "DESCRIBED")
                command is OrderQuerySourceCommand.Settlement -> settlementQueryReply(correlation, command)
                command is OrderQuerySourceCommand.Recovery -> recoveryQueryReply(correlation, command)
                command is OrderQuerySourceCommand.Read -> read(correlation, command, source.consumerId)
                command is OrderQuerySourceCommand.Acknowledge -> acknowledge(correlation, command, source.consumerId)
                else -> error("query command")
            }
        if (session == null || !replies.canSend()) return
        val encoded =
            try {
                replies.queryCodec.encodeReply(reply)
            } catch (invalid: IllegalArgumentException) {
                if (reply.recovery == null) throw invalid
                replies.queryCodec.encodeReply(queryReply(correlation, "RECOVERY_TOO_LARGE"))
            }
        replies.offerReply(session, encoded)
    }

    private fun invalidRequest(
        correlation: Long,
        expected: String,
        consumer: String,
        market: String?,
    ): OrderQuerySourceReply? =
        when {
            consumer != expected -> queryReply(correlation, "INVALID_CONSUMER")
            (market == null) != (node.role == TradingServiceRole.FUNDS) -> queryReply(correlation, "INVALID_STREAM")
            market != null && market !in node.queryStreams -> queryReply(correlation, "INVALID_STREAM")
            else -> null
        }

    private fun acknowledge(
        correlation: Long,
        command: OrderQuerySourceCommand.Acknowledge,
        expected: String,
    ): OrderQuerySourceReply {
        val market = command.market
        val consumer = command.consumerId
        invalidRequest(correlation, expected, consumer, market)?.let { return it }
        val ack =
            if (market == null) {
                checkNotNull(node.funds).acknowledgeQueryAdmissions(consumer, command.through)
            } else {
                checkNotNull(node.matching).acknowledgeQueryResults(consumer, node.queryStreams.getValue(market), command.through)
            }
        return queryReply(correlation, ack.status.name)
    }

    private fun read(
        correlation: Long,
        command: OrderQuerySourceCommand.Read,
        expected: String,
    ): OrderQuerySourceReply {
        val market = command.market
        invalidRequest(correlation, expected, command.consumerId, market)?.let { return it }
        val maxBytes = SplitResultDeliveryCodec.MAX_MESSAGE_BYTES.toLong()
        if (market == null) {
            val read = checkNotNull(node.funds).readQueryAdmissions(command.from, 1, maxBytes)
            return read.entries.firstOrNull()?.let { OrderQuerySourceReply(correlation, "FACT", admission = it) }
                ?: queryReply(correlation, read.status.name)
        }
        val read = checkNotNull(node.matching).readQueryResults(node.queryStreams.getValue(market), command.from, 1, maxBytes)
        return read.entries.firstOrNull()?.let { OrderQuerySourceReply(correlation, "FACT", result = it) }
            ?: queryReply(correlation, read.status.name)
    }

    private fun queryReply(
        correlation: Long,
        code: String,
    ): OrderQuerySourceReply {
        val progress =
            if (!node.tradingReady || node.configuration.queryRetention == null) {
                emptyList()
            } else if (node.role == TradingServiceRole.FUNDS) {
                val owner = checkNotNull(node.funds)
                val admissions = checkNotNull(owner.queryAdmissionsProgress())
                listOf(OrderQuerySourceProgress(null, admissions.issued, admissions.retiredThrough)) +
                    node.queryStreams.map { (market, stream) ->
                        OrderQuerySourceProgress(
                            market = market,
                            issued = 0,
                            retiredThrough = 0,
                            financialThrough = owner.matchingSettlementAck(stream)?.through ?: 0,
                            settlement = owner.querySettlementsProgress(stream),
                        )
                    }
            } else {
                node.queryStreams.map { (market, stream) ->
                    val saved = checkNotNull(node.matching).queryResultsProgress(stream)!!
                    OrderQuerySourceProgress(market, saved.issued, saved.retiredThrough)
                }
            }
        return OrderQuerySourceReply(
            correlation,
            code,
            node.role,
            if (node.role == TradingServiceRole.FUNDS) node.configuration.fundsLineage else node.configuration.matchingLineage,
            node.configuration.topologySha256,
            node.configuration.queryRetention?.consumerId ?: "",
            node.queryStreams,
            node.queryContexts,
            progress,
            inputContractVersion = node.configuration.inputContractVersion,
            capabilityVersion = node.configuration.queryRetention?.capabilityVersion ?: 1,
            ledgerProgress = if (node.tradingReady) node.funds?.ledgerProgress() else null,
        )
    }

    private fun settlementQueryReply(
        correlation: Long,
        command: OrderQuerySourceCommand.Settlement,
    ): OrderQuerySourceReply {
        val source = checkNotNull(node.configuration.queryRetention)
        if (source.capabilityVersion < 2) return queryReply(correlation, "DISABLED")
        if (command.consumerId != source.consumerId) return queryReply(correlation, "INVALID_CONSUMER")
        val owner = node.funds ?: return queryReply(correlation, "INVALID_STREAM")
        val stream = node.queryStreams[command.market] ?: return queryReply(correlation, "INVALID_STREAM")
        return when (command) {
            is OrderQuerySourceCommand.ReadSettlements -> {
                val read = owner.readQuerySettlements(stream, command.fromSequence, 1, SettlementFact.MAX_CANONICAL_BYTES)
                val fact = read.entries.firstOrNull() ?: return queryReply(correlation, read.status.name)
                OrderQuerySourceReply(correlation, "FACT", settlement = fact)
            }

            is OrderQuerySourceCommand.AcknowledgeSettlements -> {
                val ack = owner.acknowledgeQuerySettlements(command.consumerId, stream, command.through)
                queryReply(correlation, ack.status.name)
            }
        }
    }

    private fun recoveryQueryReply(
        correlation: Long,
        command: OrderQuerySourceCommand.Recovery,
    ): OrderQuerySourceReply {
        if (!node.recoveryLedgerEnabled) return queryReply(correlation, "DISABLED")
        if (command.consumerId != checkNotNull(node.configuration.queryRetention).consumerId) {
            return queryReply(correlation, "INVALID_CONSUMER")
        }
        return when (command) {
            is OrderQuerySourceCommand.ReadLedger -> {
                val owner = node.funds ?: return queryReply(correlation, "INVALID_STREAM")
                val progress = checkNotNull(owner.ledgerProgress())
                when {
                    command.sequence <= progress.retiredThrough -> {
                        queryReply(correlation, "PRUNED")
                    }

                    command.sequence > progress.issued -> {
                        queryReply(correlation, "NOT_YET_ISSUED")
                    }

                    else -> {
                        val batch = owner.readLedgerBatch(command.sequence) ?: return queryReply(correlation, "RECOVERY_UNAVAILABLE")
                        OrderQuerySourceReply(correlation, "FACT", ledgerBatch = batch)
                    }
                }
            }

            is OrderQuerySourceCommand.AckLedger -> {
                val owner = node.funds ?: return queryReply(correlation, "INVALID_STREAM")
                val accepted = owner.acknowledgeLedger(command.through)
                queryReply(correlation, if (accepted) "ACKNOWLEDGED" else "INVALID_SEQUENCE")
            }

            is OrderQuerySourceCommand.DescribeRecovery -> {
                val recovery = recoveryState(command.offset) ?: return queryReply(correlation, "RECOVERY_CHANGED")
                queryReply(correlation, "RECOVERY").copy(recovery = recovery)
            }
        }
    }

    fun recoveryState(offset: Int): OrderQueryRecovery? {
        val stream = node.queryStreams.values.single()
        val market = stream.marketId
        val pageSize = OrderQuerySourceCodec.RECOVERY_PAGE_ROWS
        val owner = node.funds
        if (owner != null) {
            val accounts = owner.recoveryAccounts(offset, pageSize) ?: return null
            val dispatchStream = node.configuration.dispatchConfiguration.stream(market)
            val dispatch = owner.pendingDispatch(dispatchStream, fromSequence = 1, maxEntries = 1, maxBytes = 1)
            val settled = checkNotNull(owner.matchingSettlementAck(stream))
            val orders =
                accounts.reservations.map { reservation ->
                    OrderQueryRecoveryOrder(
                        reservation.orderId,
                        reservation.userId,
                        reservation.remainingQuantity,
                        reservation.assetId,
                        reservation.remainingAmount,
                    )
                }
            return OrderQueryRecovery(
                logPosition = node.appliedLogPosition,
                issued = dispatch.issued,
                matchingAppliedThrough = dispatch.matchingAppliedThrough,
                resultThrough = settled.through,
                orders = orders,
                balances = accounts.balances,
                nextOffset = accounts.nextOffset,
            )
        }

        val book = checkNotNull(node.matching).recoveryOrders(market, offset, pageSize) ?: return null
        val orders = book.orders.map { order -> OrderQueryRecoveryOrder(order.orderId, order.userId, order.remainingQuantity) }
        return OrderQueryRecovery(
            logPosition = node.appliedLogPosition,
            issued = book.appliedThrough,
            matchingAppliedThrough = book.appliedThrough,
            resultThrough = book.resultIssued,
            orders = orders,
            nextOffset = book.nextOffset,
        )
    }
}
