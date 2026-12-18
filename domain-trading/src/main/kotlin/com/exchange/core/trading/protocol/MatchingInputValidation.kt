package com.exchange.core.trading.protocol

import com.exchange.core.fee.LiquidityRole
import com.exchange.core.fee.TradingFeeReserveCalculator
import com.exchange.core.matching.command.CancelOrderCommand
import com.exchange.core.matching.command.SubmitOrderCommand
import com.exchange.core.order.OrderType
import com.exchange.core.order.TimeInForce
import com.exchange.core.order.reservation.OrderReservationCalculator
import com.exchange.core.trading.policy.PolicyOrigin
import com.exchange.core.trading.protocol.dispatch.FundsDispatchStream
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.request.TradingIdentifiers
import com.exchange.core.trading.request.topology.TradingClusterManifest
import com.exchange.core.trading.request.topology.TradingMarketContext
import com.exchange.core.trading.request.tradingTextBytes

/** 자금 잔고를 읽지 않고 승인 원본의 수학적 관계만 검사한다. 실제 발신자 인증은 relay의 책임이다. */
internal object MatchingInputValidation {
    private val reservationCalculator: OrderReservationCalculator =
        OrderReservationCalculator(TradingFeeReserveCalculator())

    fun requireValid(
        configuration: MatchingIntakeConfiguration,
        input: FundsOrderDispatch,
    ) {
        require(configuration.matches(input.stream)) { "matching input stream differs" }
        requireValid(
            configuration.manifest,
            configuration.context(input.stream.marketId),
            input.stream,
            input,
            configuration.inputContractVersion,
        )
    }

    fun requireValid(
        manifest: TradingClusterManifest,
        context: TradingMarketContext,
        expectedStream: FundsDispatchStream,
        input: FundsOrderDispatch,
        inputContractVersion: Int = 1,
    ) {
        require(inputContractVersion in 1..2 && input.formatVersion == inputContractVersion && input.stream == expectedStream) {
            "matching input stream differs"
        }
        require(
            input.dispatchSequence > 0 && input.admissionSequence > 0 &&
                input.marketAdmissionSequence in 1..input.dispatchSequence && input.marketAdmissionSequence <= input.admissionSequence,
        )
        if (inputContractVersion == 1) {
            require(!input.isCancellation && input.admissionSequence >= input.dispatchSequence)
            require(input.marketAdmissionSequence == input.dispatchSequence)
        }
        val order = input.order
        require(context.accepts(input.context) && order.marketId == input.stream.marketId)
        if (input.context.stamp != null) {
            require(inputContractVersion == 2 && manifest.supportsCommandVersion(order.marketId, input.context.stamp.configurationVersion))
            PolicyOrigin.requireBound(input.context, order, manifest.lineage, input.admissionSequence, input.marketAdmissionSequence)
        }
        require(TradingIdentifiers.matchesOrder(order.orderId, manifest.lineage, input.admissionSequence)) {
            "matching approval identity differs"
        }
        val maxIdentifierBytes = manifest.limits.maxIdentifierBytes
        require(
            tradingTextBytes(order.marketId.value) <= maxIdentifierBytes &&
                order.orderId.value.length <= maxIdentifierBytes &&
                tradingTextBytes(order.userId.value) <= maxIdentifierBytes,
        ) { "matching identifier exceeds limit" }
        require(':' !in order.userId.value) { "matching user identifier differs from admission contract" }
        input.cancel?.let { cancel ->
            require(cancel.requestToken.userId == order.userId) { "matching cancellation requester differs" }
            require(inputContractVersion == 2 && cancel.cancelSequence > 0)
            require(cancel.cancelId == TradingIdentifiers.cancel(manifest.lineage, cancel.cancelSequence)) {
                "matching cancellation identity differs"
            }
            require(cancel.targetInputSequence in input.marketAdmissionSequence until input.dispatchSequence) {
                "matching cancellation must follow its target input"
            }
        }
        val deadline = order.expiresAtEpochMillis
        if (order.timeInForce == TimeInForce.GTD) {
            require(inputContractVersion == 2 && order.orderType == OrderType.LIMIT && deadline != null && deadline > 0L)
        } else {
            require(deadline == null)
        }
        when (order.orderType) {
            OrderType.LIMIT -> {
                require(order.timeInForce == TimeInForce.GTC || inputContractVersion == 2)
            }

            OrderType.MARKET -> {
                require(order.timeInForce == TimeInForce.IOC)
            }
        }
        val requirement =
            reservationCalculator.calculate(
                input.context.market,
                order.side,
                order.price,
                order.quantity,
                input.context.feePolicySnapshot,
                order.orderType,
                order.quoteBudget,
            )
        require(
            input.reservation.matchesInitial(
                marketId = order.marketId,
                orderId = order.orderId,
                userId = order.userId,
                side = order.side,
                limitPrice = order.price,
                quantity = order.quantity,
                requirement = requirement,
                feePolicySnapshot = input.context.feePolicySnapshot,
                orderType = order.orderType,
                quoteBudget = order.quoteBudget,
            ),
        ) { "matching initial reservation differs" }
    }

    fun command(input: FundsOrderDispatch): SubmitOrderCommand {
        require(!input.isCancellation) { "cancellation is not a submit command" }
        val order = input.order
        val isMarket = order.orderType == OrderType.MARKET
        val takerFeeRate =
            if (isMarket) {
                input.context.feePolicySnapshot
                    .rateFor(LiquidityRole.TAKER)
                    .partsPerMillion
            } else {
                null
            }
        return SubmitOrderCommand(
            marketId = order.marketId,
            orderId = order.orderId,
            userId = order.userId,
            side = order.side,
            orderType = order.orderType,
            timeInForce = if (order.timeInForce == TimeInForce.GTD) TimeInForce.GTC else order.timeInForce,
            price = order.price,
            quantity = order.quantity,
            quoteBudget = order.quoteBudget,
            marketDefinition = input.context.market.takeIf { isMarket || it.orderPolicy != null || it.rules != null },
            takerFeePartsPerMillion = takerFeeRate,
        )
    }

    fun cancelCommand(input: FundsOrderDispatch): CancelOrderCommand {
        require(input.isCancellation)
        return CancelOrderCommand(input.order.marketId, input.order.orderId, requireNotNull(input.cancel).requestToken.userId)
    }

    fun expirationCommand(input: FundsOrderDispatch): CancelOrderCommand {
        require(!input.isCancellation && input.order.timeInForce == TimeInForce.GTD)
        return CancelOrderCommand(input.order.marketId, input.order.orderId, input.order.userId)
    }

    fun requireCancellationOrigin(
        input: FundsOrderDispatch,
        origin: FundsOrderDispatch,
    ) {
        require(input.isCancellation && !origin.isCancellation && origin.dispatchSequence < input.dispatchSequence)
        require(requireNotNull(input.cancel).targetInputSequence == origin.dispatchSequence)
        require(input.inputContractVersion == origin.inputContractVersion)
        require(
            input.stream == origin.stream && input.admissionSequence == origin.admissionSequence &&
                input.marketAdmissionSequence == origin.marketAdmissionSequence && input.order == origin.order &&
                input.reservation == origin.reservation && input.context == origin.context,
        ) { "matching cancellation target origin differs" }
    }
}
