package com.exchange.core.api.trading.infrastructure.codec.dispatch

import com.exchange.core.api.trading.infrastructure.codec.generated.SplitAppliedAck
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitCancelCode
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitCancelReceipt
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitCancellation
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitDirection
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitDispatch
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitDispatchStream
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitInputKind
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitLineage
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitRequestToken
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitRole
import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.UserId
import com.exchange.core.trading.policy.PolicyOrigin
import com.exchange.core.trading.protocol.dispatch.FundsCancelDispatch
import com.exchange.core.trading.protocol.dispatch.FundsDispatchStream
import com.exchange.core.trading.protocol.dispatch.FundsMatchingAppliedAck
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.request.CancelCode
import com.exchange.core.trading.request.CancelReceipt
import com.exchange.core.trading.request.RequestToken
import com.exchange.core.trading.request.TradingIdentifiers
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingServiceRole

internal class DispatchMapper(
    private val inputContractVersion: Int,
) {
    private val reservations = OrderReservationMapper(inputContractVersion)

    fun dispatch(input: FundsOrderDispatch): SplitDispatch {
        require(input.formatVersion == inputContractVersion) { "split input contract differs" }
        require(input.dispatchSequence > 0 && input.admissionSequence > 0 && input.marketAdmissionSequence > 0)
        requireTerms(input)
        val builder =
            SplitDispatch
                .newBuilder()
                .setFormatVersion(input.formatVersion)
                .setStream(stream(input.stream))
                .setDispatchSequence(input.dispatchSequence)
                .setAdmissionSequence(input.admissionSequence)
                .setMarketAdmissionSequence(input.marketAdmissionSequence)
                .setOrder(reservations.order(input.order))
                .setReservation(reservations.reservation(input.reservation))
                .setContext(reservations.context(input.context))
        if (inputContractVersion == 1) {
            require(!input.isCancellation) { "cancellation requires wire contract 2" }
        } else {
            requireCancellation(input)
            builder.inputKind = if (input.isCancellation) SplitInputKind.SPLIT_CANCEL else SplitInputKind.SPLIT_NEW
            input.cancel?.let { cancel ->
                builder.cancellation =
                    SplitCancellation
                        .newBuilder()
                        .setCancelId(OrderWireChecks.text(cancel.cancelId))
                        .setRequestToken(token(cancel.requestToken))
                        .setCancelSequence(cancel.cancelSequence)
                        .setTargetInputSequence(cancel.targetInputSequence)
                        .build()
            }
        }
        return builder.build()
    }

    fun dispatch(wire: SplitDispatch): FundsOrderDispatch {
        require(
            wire.hasFormatVersion() && wire.hasStream() && wire.hasDispatchSequence() && wire.hasAdmissionSequence() &&
                wire.hasMarketAdmissionSequence() && wire.hasOrder() && wire.hasReservation() && wire.hasContext(),
        ) { "missing split SplitDispatch field" }
        require(wire.formatVersion == inputContractVersion) { "split input contract differs" }
        require(wire.dispatchSequence > 0 && wire.admissionSequence > 0 && wire.marketAdmissionSequence > 0)
        if (inputContractVersion == 1) {
            require(wire.inputKindValue == 0 && !wire.hasCancellation()) { "new input fields require wire contract 2" }
        } else {
            require(wire.inputKind == SplitInputKind.SPLIT_NEW || wire.inputKind == SplitInputKind.SPLIT_CANCEL)
            require(wire.hasCancellation() == (wire.inputKind == SplitInputKind.SPLIT_CANCEL)) { "split input kind differs" }
        }
        val cancel =
            if (wire.hasCancellation()) {
                OrderWireChecks.complete(wire.cancellation)
                wire.cancellation.let {
                    FundsCancelDispatch(
                        OrderWireChecks.text(it.cancelId),
                        token(it.requestToken),
                        it.cancelSequence,
                        it.targetInputSequence,
                    )
                }
            } else {
                null
            }
        return FundsOrderDispatch(
            stream(wire.stream),
            wire.dispatchSequence,
            wire.admissionSequence,
            wire.marketAdmissionSequence,
            reservations.order(wire.order),
            reservations.reservation(wire.reservation),
            reservations.context(wire.context),
            cancel,
            inputContractVersion,
        ).also {
            requireTerms(it)
            if (inputContractVersion == 2) requireCancellation(it)
        }
    }

    private fun requireTerms(input: FundsOrderDispatch) {
        require(input.context.feePolicySnapshot == input.reservation.feePolicySnapshot) { "dispatch fee terms differ" }
        if (input.context.stamp != null) {
            PolicyOrigin.requireBound(
                input.context,
                input.order,
                input.stream.fundsLineage,
                input.admissionSequence,
                input.marketAdmissionSequence,
            )
        }
        OrderWireChecks.requireOrderPolicy(input.context.market, input.order)
    }

    private fun requireCancellation(input: FundsOrderDispatch) {
        require(input.marketAdmissionSequence <= input.dispatchSequence && input.marketAdmissionSequence <= input.admissionSequence)
        input.cancel?.let {
            require(it.cancelSequence > 0 && it.cancelId == TradingIdentifiers.cancel(input.stream.fundsLineage, it.cancelSequence)) {
                "split cancellation identity differs"
            }
            require(it.requestToken.userId == input.order.userId) { "split cancellation requester differs" }
            require(it.targetInputSequence >= input.marketAdmissionSequence && it.targetInputSequence < input.dispatchSequence) {
                "split cancellation must follow its target input"
            }
        }
    }

    fun token(value: RequestToken): SplitRequestToken =
        SplitRequestToken
            .newBuilder()
            .setUserId(OrderWireChecks.text(value.userId.value))
            .setChannel(value.channel)
            .setEpoch(value.epoch)
            .setSequence(value.sequence)
            .build()

    fun token(wire: SplitRequestToken): RequestToken {
        OrderWireChecks.complete(wire)
        return RequestToken(UserId(OrderWireChecks.text(wire.userId)), wire.channel, wire.epoch, wire.sequence)
    }

    fun receipt(value: CancelReceipt): SplitCancelReceipt {
        val builder =
            SplitCancelReceipt
                .newBuilder()
                .setCode(
                    if (value.code ==
                        CancelCode.ACCEPTED
                    ) {
                        SplitCancelCode.SPLIT_CANCEL_ACCEPTED
                    } else {
                        SplitCancelCode.SPLIT_CANCEL_REJECTED
                    },
                )
        value.cancelId?.let { builder.cancelId = OrderWireChecks.text(it) }
        value.targetOrderId?.let { builder.targetOrderId = OrderWireChecks.text(it.value) }
        value.inputSequence?.let { builder.inputSequence = it }
        value.reason?.let { builder.reason = OrderWireChecks.text(it) }
        return builder.build()
    }

    fun receipt(wire: SplitCancelReceipt): CancelReceipt {
        require(inputContractVersion == 2)
        OrderWireChecks.complete(wire, setOf("cancel_id", "target_order_id", "input_sequence", "reason"))
        val code =
            when (wire.code) {
                SplitCancelCode.SPLIT_CANCEL_ACCEPTED -> CancelCode.ACCEPTED
                SplitCancelCode.SPLIT_CANCEL_REJECTED -> CancelCode.REJECTED
                else -> throw IllegalArgumentException("unknown cancellation receipt code")
            }
        return CancelReceipt(
            code,
            if (wire.hasCancelId()) OrderWireChecks.text(wire.cancelId) else null,
            if (wire.hasTargetOrderId()) OrderId(OrderWireChecks.text(wire.targetOrderId)) else null,
            if (wire.hasInputSequence()) wire.inputSequence else null,
            if (wire.hasReason()) OrderWireChecks.text(wire.reason) else null,
        )
    }

    private fun stream(value: FundsDispatchStream): SplitDispatchStream =
        SplitDispatchStream
            .newBuilder()
            .setFundsLineage(lineage(value.fundsLineage))
            .setMatchingLineage(lineage(value.matchingLineage))
            .setMarketId(OrderWireChecks.text(value.marketId.value))
            .setDirection(SplitDirection.SPLIT_FUNDS_TO_MATCHING)
            .setOwnershipEpoch(value.ownershipEpoch)
            .setConfigurationVersion(value.configurationVersion)
            .build()

    private fun stream(wire: SplitDispatchStream): FundsDispatchStream {
        require(
            wire.hasFundsLineage() && wire.hasMatchingLineage() && wire.hasMarketId() && wire.hasDirection() &&
                wire.hasOwnershipEpoch() && wire.hasConfigurationVersion(),
        ) { "missing split SplitDispatchStream field" }
        require(wire.direction == SplitDirection.SPLIT_FUNDS_TO_MATCHING)
        return FundsDispatchStream(
            lineage(wire.fundsLineage),
            lineage(wire.matchingLineage),
            MarketId(OrderWireChecks.text(wire.marketId)),
            wire.ownershipEpoch,
            wire.configurationVersion,
        )
    }

    fun ack(value: FundsMatchingAppliedAck): SplitAppliedAck {
        require(value.through >= 0)
        return SplitAppliedAck
            .newBuilder()
            .setStream(stream(value.stream))
            .setThrough(value.through)
            .setContext(reservations.context(value.context))
            .build()
    }

    fun ack(wire: SplitAppliedAck): FundsMatchingAppliedAck {
        OrderWireChecks.complete(wire)
        require(wire.through >= 0)
        return FundsMatchingAppliedAck(stream(wire.stream), wire.through, reservations.context(wire.context))
    }

    fun lineage(value: ClusterLineage): SplitLineage =
        SplitLineage
            .newBuilder()
            .setHigh(value.high)
            .setLow(value.low)
            .build()

    fun lineage(wire: SplitLineage): ClusterLineage {
        require(wire.hasHigh() && wire.hasLow()) { "missing split SplitLineage field" }
        return ClusterLineage(wire.high, wire.low)
    }

    fun role(value: TradingServiceRole): SplitRole =
        when (value) {
            TradingServiceRole.FUNDS -> SplitRole.SPLIT_FUNDS
            TradingServiceRole.MATCHING -> SplitRole.SPLIT_MATCHING
            else -> throw IllegalArgumentException("integrated role cannot enter split wire")
        }

    fun role(wire: SplitRole): TradingServiceRole =
        when (wire) {
            SplitRole.SPLIT_FUNDS -> TradingServiceRole.FUNDS
            SplitRole.SPLIT_MATCHING -> TradingServiceRole.MATCHING
            else -> throw IllegalArgumentException("unknown split role")
        }
}
