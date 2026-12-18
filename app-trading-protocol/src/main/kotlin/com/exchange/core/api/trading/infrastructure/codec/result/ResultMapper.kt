package com.exchange.core.api.trading.infrastructure.codec.result

import com.exchange.core.api.trading.infrastructure.codec.dispatch.DispatchMapper
import com.exchange.core.api.trading.infrastructure.codec.dispatch.OrderReservationMapper
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitFundsSettledAck
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitMatchingEffect
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitMatchingOutcome
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitMatchingResult
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitNotExecutedReason
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitOrderDisposition
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitResultDirection
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitResultStream
import com.exchange.core.common.MarketId
import com.exchange.core.common.Quantity
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.result.MatchingFundsSettledAck
import com.exchange.core.trading.protocol.result.MatchingNotExecutedReason
import com.exchange.core.trading.protocol.result.MatchingOrderDisposition
import com.exchange.core.trading.protocol.result.MatchingOrderEffect
import com.exchange.core.trading.protocol.result.MatchingOutcome
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.protocol.result.MatchingResultStream

internal class ResultMapper(
    private val inputContractVersion: Int,
    private val fields: DispatchMapper,
    private val reservations: OrderReservationMapper,
    private val contract: ResultContract,
) {
    private val events = MatchingEventMapper(inputContractVersion)

    fun result(value: MatchingResultEnvelope): SplitMatchingResult {
        contract.requireResult(value)
        val builder =
            SplitMatchingResult
                .newBuilder()
                .setFormatVersion(value.formatVersion)
                .setStream(stream(value.stream))
                .setResultSequence(value.resultSequence)
                .setInput(fields.dispatch(value.input))
                .setOutcome(SplitMatchingOutcome.valueOf("SPLIT_${value.outcome.name}"))
                .setEngineSequenceBefore(value.engineSequenceBefore)
                .setEngineSequenceAfter(value.engineSequenceAfter)
                .setEventCount(value.eventCount)
        value.reason?.let { reason ->
            builder.reason =
                if (reason == MatchingNotExecutedReason.EXPIRED) {
                    SplitNotExecutedReason.SPLIT_EXPIRED_AT_MATCHING
                } else {
                    SplitNotExecutedReason.valueOf("SPLIT_${reason.name}")
                }
        }
        value.expiredAtEpochMillis?.let { builder.expiredAtEpochMillis = it }
        value.events.forEach { builder.addEvents(events.toWire(it)) }
        val shared = sharedOrigin(value.input, value.outcome)
        value.effects.forEachIndexed { index, item ->
            builder.addEffects(effect(item, index == 0 && shared != null && item.origin == shared))
        }
        return builder.build()
    }

    fun result(wire: SplitMatchingResult): MatchingResultEnvelope {
        require(
            wire.hasFormatVersion() && wire.hasStream() && wire.hasResultSequence() && wire.hasInput() &&
                wire.hasOutcome() && wire.hasEngineSequenceBefore() && wire.hasEngineSequenceAfter() && wire.hasEventCount(),
        ) { "missing result SplitMatchingResult field" }
        require(wire.formatVersion == inputContractVersion && wire.eventCount == wire.eventsCount)
        val reason =
            when {
                !wire.hasReason() -> null
                wire.reason == SplitNotExecutedReason.SPLIT_EXPIRED_AT_MATCHING -> MatchingNotExecutedReason.EXPIRED
                else -> MatchingNotExecutedReason.valueOf(wire.reason.name.removePrefix("SPLIT_"))
            }
        val input = fields.dispatch(wire.input)
        val outcome = MatchingOutcome.valueOf(wire.outcome.name.removePrefix("SPLIT_"))
        val shared = sharedOrigin(input, outcome)
        val result =
            MatchingResultEnvelope(
                stream(wire.stream),
                wire.resultSequence,
                input,
                outcome,
                reason,
                wire.engineSequenceBefore,
                wire.engineSequenceAfter,
                wire.eventsList.map(events::fromWire),
                wire.effectsList.mapIndexed { index, item -> effect(item, if (index == 0) shared else null) },
                expiredAtEpochMillis = if (wire.hasExpiredAtEpochMillis()) wire.expiredAtEpochMillis else null,
            )
        contract.requireResult(result)
        return result
    }

    fun stream(value: MatchingResultStream): SplitResultStream =
        SplitResultStream
            .newBuilder()
            .setMatchingLineage(fields.lineage(value.matchingLineage))
            .setFundsLineage(fields.lineage(value.fundsLineage))
            .setMarketId(ResultWireChecks.text(value.marketId.value))
            .setDirection(SplitResultDirection.SPLIT_MATCHING_TO_FUNDS)
            .setOwnershipEpoch(value.ownershipEpoch)
            .setConfigurationVersion(value.configurationVersion)
            .build()

    fun stream(wire: SplitResultStream): MatchingResultStream {
        require(
            wire.hasMatchingLineage() && wire.hasFundsLineage() && wire.hasMarketId() && wire.hasDirection() &&
                wire.hasOwnershipEpoch() && wire.hasConfigurationVersion(),
        ) { "missing result SplitResultStream field" }
        require(wire.direction == SplitResultDirection.SPLIT_MATCHING_TO_FUNDS)
        return MatchingResultStream(
            fields.lineage(wire.matchingLineage),
            fields.lineage(wire.fundsLineage),
            MarketId(ResultWireChecks.text(wire.marketId)),
            wire.ownershipEpoch,
            wire.configurationVersion,
        )
    }

    fun ack(value: MatchingFundsSettledAck): SplitFundsSettledAck {
        require(value.through >= 0)
        contract.requireContext(value.stream, value.context)
        return SplitFundsSettledAck
            .newBuilder()
            .setStream(stream(value.stream))
            .setThrough(value.through)
            .setContext(reservations.context(value.context))
            .build()
    }

    fun ack(wire: SplitFundsSettledAck): MatchingFundsSettledAck {
        ResultWireChecks.complete(wire)
        return MatchingFundsSettledAck(stream(wire.stream), wire.through, reservations.context(wire.context)).also {
            require(it.through >= 0)
            contract.requireContext(it.stream, it.context)
        }
    }

    private fun sharedOrigin(
        input: FundsOrderDispatch,
        outcome: MatchingOutcome,
    ): FundsOrderDispatch? =
        input.takeIf {
            inputContractVersion == 2 && it.context.stamp != null && !it.isCancellation &&
                (outcome == MatchingOutcome.MATCHED || outcome == MatchingOutcome.NOT_EXECUTED)
        }

    private fun effect(
        value: MatchingOrderEffect,
        shareInput: Boolean,
    ): SplitMatchingEffect =
        SplitMatchingEffect
            .newBuilder()
            .apply {
                if (shareInput) inputOrigin = true else origin = fields.dispatch(value.origin)
                value.beforeQuantity?.let { beforeQuantity = it.value }
                value.afterQuantity?.let { afterQuantity = it.value }
            }.setDisposition(
                when (value.disposition) {
                    MatchingOrderDisposition.RESTING -> {
                        SplitOrderDisposition.SPLIT_RESTING
                    }

                    MatchingOrderDisposition.TERMINAL -> {
                        SplitOrderDisposition.SPLIT_TERMINAL
                    }

                    MatchingOrderDisposition.NOT_EXECUTED -> {
                        SplitOrderDisposition.SPLIT_ORDER_NOT_EXECUTED
                    }

                    MatchingOrderDisposition.MARKET_TERMINATED -> {
                        SplitOrderDisposition.SPLIT_MARKET_TERMINATED
                    }

                    MatchingOrderDisposition.IOC_TERMINATED -> {
                        require(inputContractVersion == 2)
                        SplitOrderDisposition.SPLIT_IOC_TERMINATED
                    }

                    MatchingOrderDisposition.FOK_TERMINATED -> {
                        require(inputContractVersion == 2)
                        SplitOrderDisposition.SPLIT_FOK_TERMINATED
                    }

                    MatchingOrderDisposition.CANCELLED -> {
                        require(inputContractVersion == 2)
                        SplitOrderDisposition.SPLIT_ORDER_CANCELLED
                    }

                    MatchingOrderDisposition.EXPIRED -> {
                        require(inputContractVersion == 2)
                        SplitOrderDisposition.SPLIT_ORDER_EXPIRED
                    }
                },
            ).build()

    private fun effect(
        wire: SplitMatchingEffect,
        shared: FundsOrderDispatch?,
    ): MatchingOrderEffect {
        require(wire.hasDisposition() && (wire.hasOrigin() || wire.hasInputOrigin())) { "missing result SplitMatchingEffect field" }
        require(!(wire.hasOrigin() && wire.hasInputOrigin())) { "ambiguous effect origin" }
        val origin =
            if (wire.hasInputOrigin()) {
                require(wire.inputOrigin && shared != null) { "invalid input origin reference" }
                shared
            } else {
                fields.dispatch(wire.origin)
            }
        return MatchingOrderEffect(
            origin,
            if (wire.hasBeforeQuantity()) Quantity(wire.beforeQuantity) else null,
            if (wire.hasAfterQuantity()) Quantity(wire.afterQuantity) else null,
            when (wire.disposition) {
                SplitOrderDisposition.SPLIT_RESTING -> {
                    MatchingOrderDisposition.RESTING
                }

                SplitOrderDisposition.SPLIT_TERMINAL -> {
                    MatchingOrderDisposition.TERMINAL
                }

                SplitOrderDisposition.SPLIT_ORDER_NOT_EXECUTED -> {
                    MatchingOrderDisposition.NOT_EXECUTED
                }

                SplitOrderDisposition.SPLIT_MARKET_TERMINATED -> {
                    MatchingOrderDisposition.MARKET_TERMINATED
                }

                SplitOrderDisposition.SPLIT_IOC_TERMINATED -> {
                    require(inputContractVersion == 2)
                    MatchingOrderDisposition.IOC_TERMINATED
                }

                SplitOrderDisposition.SPLIT_FOK_TERMINATED -> {
                    require(inputContractVersion == 2)
                    MatchingOrderDisposition.FOK_TERMINATED
                }

                SplitOrderDisposition.SPLIT_ORDER_CANCELLED -> {
                    require(inputContractVersion == 2)
                    MatchingOrderDisposition.CANCELLED
                }

                SplitOrderDisposition.SPLIT_ORDER_EXPIRED -> {
                    require(inputContractVersion == 2)
                    MatchingOrderDisposition.EXPIRED
                }

                else -> {
                    throw IllegalArgumentException("unknown result disposition")
                }
            },
        )
    }
}
