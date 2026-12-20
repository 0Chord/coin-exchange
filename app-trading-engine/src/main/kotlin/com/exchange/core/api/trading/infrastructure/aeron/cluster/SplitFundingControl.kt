package com.exchange.core.api.trading.infrastructure.aeron.cluster

import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedMarketProgress
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingCommand
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingReply
import com.exchange.core.ledger.opening.OpeningBalanceConflictException
import com.exchange.core.ledger.opening.OpeningBalanceRequestConflictException
import com.exchange.core.order.TimeInForce
import com.exchange.core.trading.request.AdmissionReply
import com.exchange.core.trading.request.TradingCapacityException
import com.exchange.core.trading.request.TradingFundingInputException
import java.time.Instant

internal class SplitFundingControl(
    private val node: SplitTradingSession,
) {
    fun execute(
        correlationId: Long,
        command: BoundedTradingCommand,
        timestamp: Long,
    ): BoundedTradingReply {
        val owner = checkNotNull(node.funds)

        fun reply(code: String) =
            BoundedTradingReply(correlationId, code, node.appliedLogPosition, lineage = node.configuration.fundsLineage)
        if (command is BoundedTradingCommand.Initialize || command is BoundedTradingCommand.Execution ||
            command is BoundedTradingCommand.Quarantine
        ) {
            return reply("UNSUPPORTED_COMMAND")
        }
        if (command != BoundedTradingCommand.Progress && !node.tradingReady) return reply("NOT_READY")
        return when (command) {
            is BoundedTradingCommand.Funding -> {
                try {
                    val prepared =
                        owner.prepareDevelopmentBalance(
                            command.command.opening,
                            command.command.occurredAt,
                            atLogPosition = node.appliedLogPosition,
                        )
                    reply("PREPARED").copy(funding = prepared)
                } catch (_: OpeningBalanceRequestConflictException) {
                    reply("PREPARATION_CONTENT_CONFLICT")
                } catch (_: OpeningBalanceConflictException) {
                    reply("ACCOUNT_ALREADY_USED")
                } catch (error: TradingFundingInputException) {
                    reply(error.reason.name)
                } catch (_: TradingCapacityException) {
                    reply("RETRYABLE_CAPACITY")
                }
            }

            is BoundedTradingCommand.Rotate -> {
                val rotation = owner.rotateEpoch(command.userId, command.channel, command.expectedEpoch)
                reply(rotation.status.name).copy(epoch = rotation.epoch)
            }

            is BoundedTradingCommand.Acknowledge -> {
                val recorded = owner.acknowledgeReceipts(command.userId, command.channel, command.epoch, command.through)
                reply(recorded.status.name).copy(epoch = recorded.epoch, retiredThrough = recorded.retiredThrough)
            }

            is BoundedTradingCommand.Admit -> {
                val result = admitOrder(command, Instant.ofEpochMilli(timestamp))
                admissionReply(correlationId, result)
            }

            BoundedTradingCommand.Progress -> {
                val progress = owner.progress()
                val hasSettlementProgress = node.tradingReady && node.resultDeliveryEnabled && node.configuration.inputContractVersion == 2
                val markets =
                    progress.markets.map { market ->
                        BoundedMarketProgress(
                            marketId = market.marketId.value,
                            lastAssigned = market.lastAssigned,
                            executedThrough = market.executedThrough,
                            dispatchIssued = if (hasSettlementProgress) market.dispatchIssued else null,
                            settledResultThrough = if (hasSettlementProgress) market.settledResultThrough else null,
                            settledDispatchThrough = if (hasSettlementProgress) market.settledDispatchThrough else null,
                        )
                    }
                reply("PROGRESS").copy(
                    lifecycle = progress.lifecycle.name,
                    lastAdmissionSequence = progress.lastAdmissionSequence,
                    markets = markets,
                )
            }

            else -> {
                reply("UNSUPPORTED_COMMAND")
            }
        }
    }

    fun admitOrder(
        command: BoundedTradingCommand.Admit,
        admittedAt: Instant,
    ): AdmissionReply {
        if (!node.tradingReady) return AdmissionReply.Refused("NOT_READY")
        if (command.intent.timeInForce == TimeInForce.GTD &&
            !node.resultDeliveryEnabled
        ) {
            return AdmissionReply.Refused("UNSUPPORTED_COMMAND")
        }
        return checkNotNull(node.funds).admit(
            command.token,
            command.intent,
            admittedAt,
            atLogPosition = node.appliedLogPosition,
            allowLimitIoc = command.allowLimitIoc,
            allowLimitFok = command.allowLimitFok,
        )
    }

    fun admissionReply(
        correlationId: Long,
        result: AdmissionReply,
    ): BoundedTradingReply =
        when (result) {
            is AdmissionReply.Refused -> {
                BoundedTradingReply(correlationId, result.reason, node.appliedLogPosition, lineage = node.configuration.fundsLineage)
            }

            is AdmissionReply.Recorded -> {
                BoundedTradingReply(
                    correlationId,
                    result.receipt.code.name,
                    node.appliedLogPosition,
                    lineage = node.configuration.fundsLineage,
                    admission = result.receipt,
                )
            }
        }
}
