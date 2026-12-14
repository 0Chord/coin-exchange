package com.exchange.core.trading.funding.recovery

import com.exchange.core.common.Amount
import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.matching.event.LimitOrderTerminated
import com.exchange.core.matching.event.MarketOrderTerminated
import com.exchange.core.order.OrderReservationStatus
import com.exchange.core.trading.funding.dispatch.FundsCancellationSnapshot
import com.exchange.core.trading.funding.state.FundsResultData
import com.exchange.core.trading.funding.state.requireFundsOriginal
import com.exchange.core.trading.protocol.MatchingInputValidation
import com.exchange.core.trading.protocol.dispatch.FundsCancelDispatch
import com.exchange.core.trading.protocol.dispatch.FundsDispatchConfiguration
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.result.MatchingOrderDisposition
import com.exchange.core.trading.request.AdmissionCode
import com.exchange.core.trading.request.CancelCode
import com.exchange.core.trading.request.CancelReceipt
import com.exchange.core.trading.request.LiveOrderPhase
import com.exchange.core.trading.request.RequestToken
import com.exchange.core.trading.request.TradingIdentifiers
import java.math.BigInteger

/** 복원할 취소 요청, 미정산 의무와 결과 기록을 대조한다. 검사 중인 인덱스는 게시하지 않는다. */
internal class CancellationRecovery(
    private val configuration: FundsDispatchConfiguration,
    private val saved: FundsRoleRecoveryState,
    private val restoredResults: FundsResultData,
) {
    private val originals = saved.approvalInputs.associateBy { it.order.marketId to it.order.orderId }
    private val live = saved.financial.liveOrders.associateBy { it.order.marketId to it.order.orderId }

    private val issued = saved.dispatch.streams.associateBy { it.stream.marketId }

    private val cancellationByRequest = linkedMapOf<RequestToken, FundsOrderDispatch>()
    private val cancellationById = linkedMapOf<String, FundsOrderDispatch>()
    private val cancellationByInput = linkedMapOf<Pair<MarketId, Long>, FundsOrderDispatch>()
    private val channels =
        saved.financial.inbox.channels
            .associateBy { it.userId to it.channel }

    private val seen = hashSetOf<Pair<MarketId, OrderId>>()
    private val sequences = hashSetOf<Pair<MarketId, Long>>()
    private val retainedAdmissions =
        saved.financial.inbox.channels
            .flatMap { channel ->
                channel.entries.filter { it.receipt.code == AdmissionCode.ACCEPTED }.map { entry -> channel to entry }
            }.associateBy { it.second.receipt.admissionSequence }
    private val retainedResultsByMarket =
        saved.results?.receipts.orEmpty().groupBy { it.result.stream.marketId }.mapValues { (_, receipts) ->
            receipts.associate { receipt -> receipt.result.resultSequence to receipt.result }
        }
    private val retainedOrigins = linkedMapOf<Long, FundsOrderDispatch>()
    private val retainedTerminals = linkedMapOf<Long, OrderReservationStatus>()

    fun validate() {
        validateApprovals()
        indexRetainedResults()
        validatePendingCancellations()
        validateUnsettledInputs()
        validateReceipts()
    }

    private fun validateApprovals() {
        require(originals.size == saved.approvalInputs.size && originals.keys == live.keys) { "active approval inputs differ" }
        require(
            saved.approvalInputs
                .map { it.stream.marketId to it.dispatchSequence }
                .distinct()
                .size == saved.approvalInputs.size,
        )
        for ((key, input) in originals) {
            require(!input.isCancellation && input.stream == configuration.stream(key.first))
            require(input.context == configuration.context(key.first))
            require(input.dispatchSequence in 1..issued.getValue(key.first).issued)
            requireFundsOriginal(input, live.getValue(key))
            if (live.getValue(key).phase == LiveOrderPhase.RESTING) {
                require(input.dispatchSequence <= restoredResults.dispatchedThrough(key.first))
            } else {
                require(input.dispatchSequence > restoredResults.dispatchedThrough(key.first))
            }
            MatchingInputValidation.requireValid(
                configuration.manifest,
                input.context,
                input.stream,
                input,
                configuration.inputContractVersion,
            )
        }
        require(saved.cancellations.size <= configuration.limits.maxDispatchEntries)
        require(saved.lastCancellationSequence >= 0)
        val totalInputs = saved.dispatch.streams.fold(BigInteger.ZERO) { sum, stream -> sum + stream.issued.toBigInteger() }
        require(totalInputs == saved.financial.lastAdmissionSequence.toBigInteger() + saved.lastCancellationSequence.toBigInteger()) {
            "source input issuance differs from order and cancellation counters"
        }
    }

    // 보관 중인 완료 결과와 미완료 의무에 같은 발급 규칙을 적용한다. 전체 완료 이력을 따로 만들지 않는다.
    private fun cancellationWitness(input: FundsOrderDispatch): FundsCancelDispatch {
        val identity = requireNotNull(input.cancel)
        require(identity.cancelSequence in 1..saved.lastCancellationSequence)
        require(identity.cancelId == TradingIdentifiers.cancel(configuration.manifest.lineage, identity.cancelSequence))
        val request = identity.requestToken
        val channel = requireNotNull(channels[request.userId to request.channel]) { "cancellation has no issued channel" }
        require(request.epoch <= channel.epoch)
        if (request.epoch == channel.epoch && request.sequence > channel.retiredThrough) {
            // 처리 경계 뒤의 비연속 요청도 실제 최초 응답이 보관되어 있으면 유효하다.
            val entry = requireNotNull(channel.cancelEntries.singleOrNull { it.sequence == request.sequence })
            require(
                entry.intent.marketId == input.order.marketId && entry.intent.targetOrderId == input.order.orderId &&
                    configuration.manifest.supportsCommandVersion(entry.intent.marketId, entry.intent.expectedConfigurationVersion),
            )
            require(entry.receipt == CancelReceipt(CancelCode.ACCEPTED, identity.cancelId, input.order.orderId, input.dispatchSequence))
        }
        cancellationByRequest.put(identity.requestToken, input)?.let { require(it == input) }
        cancellationById.put(identity.cancelId, input)?.let { require(it == input) }
        cancellationByInput.put(input.order.marketId to input.dispatchSequence, input)?.let { require(it == input) }
        return identity
    }

    private fun witness(origin: FundsOrderDispatch) {
        require(!origin.isCancellation)
        retainedOrigins.put(origin.admissionSequence, origin)?.let { require(it == origin) }
    }

    private fun indexRetainedResults() {
        for (receipt in saved.results?.receipts.orEmpty()) {
            val result = receipt.result
            if (result.input.isCancellation) cancellationWitness(result.input) else witness(result.input)
            for (effect in result.effects) {
                witness(effect.origin)
                when (effect.disposition) {
                    MatchingOrderDisposition.TERMINAL -> {
                        retainedTerminals[effect.origin.admissionSequence] = OrderReservationStatus.SETTLED
                    }

                    MatchingOrderDisposition.NOT_EXECUTED, MatchingOrderDisposition.CANCELLED, MatchingOrderDisposition.EXPIRED -> {
                        retainedTerminals[effect.origin.admissionSequence] = OrderReservationStatus.RELEASED
                    }

                    MatchingOrderDisposition.MARKET_TERMINATED -> {
                        val terminal = result.events.last() as MarketOrderTerminated
                        val unused = terminal.unusedQuoteBudget?.value ?: terminal.remainingQuantity?.value ?: 0L
                        retainedTerminals[effect.origin.admissionSequence] =
                            if (unused == 0L) OrderReservationStatus.SETTLED else OrderReservationStatus.RELEASED
                    }

                    MatchingOrderDisposition.IOC_TERMINATED, MatchingOrderDisposition.FOK_TERMINATED -> {
                        val terminal = result.events.last() as LimitOrderTerminated
                        retainedTerminals[effect.origin.admissionSequence] =
                            if (terminal.cancelledQuantity.isZero()) OrderReservationStatus.SETTLED else OrderReservationStatus.RELEASED
                    }

                    MatchingOrderDisposition.RESTING -> {
                        Unit
                    }
                }
            }
        }
    }

    private fun validatePendingCancellations() {
        var bytes = 0L
        for (cancel in saved.cancellations) {
            validatePending(cancel)
            bytes = Math.addExact(bytes, cancel.canonicalBytes)
        }
        require(bytes <= configuration.limits.maxDispatchBytes)
    }

    private fun validatePending(cancel: FundsCancellationSnapshot) {
        val input = cancel.input
        val identity = cancellationWitness(input)
        require(identity.targetInputSequence in 1 until input.dispatchSequence)
        val key = input.order.marketId to input.order.orderId
        require(seen.add(key) && sequences.add(key.first to input.dispatchSequence))
        require(input.stream == configuration.stream(key.first) && input.context == configuration.context(key.first))
        MatchingInputValidation.requireValid(
            configuration.manifest,
            input.context,
            input.stream,
            input,
            configuration.inputContractVersion,
        )
        require(
            input.dispatchSequence > restoredResults.dispatchedThrough(key.first) &&
                input.dispatchSequence <= issued.getValue(key.first).issued,
        )
        val delivery = issued.getValue(key.first)
        if (input.dispatchSequence > delivery.matchingAppliedThrough) {
            require(delivery.outstanding.singleOrNull { it.dispatchSequence == input.dispatchSequence } == input) {
                "unacknowledged cancellation has no matching dispatch"
            }
        }
        require(input.admissionSequence in 1..saved.financial.lastAdmissionSequence)
        // 완료 이력을 새로 만들지 않고 보존 중인 최초 응답·정산 원본에 대조한다.
        retainedAdmissions[input.admissionSequence]?.let { (channel, entry) ->
            require(channel.userId == input.order.userId && entry.receipt.orderId == input.order.orderId)
            require(entry.receipt.marketAdmissionSequence == input.marketAdmissionSequence)
            // 기존 마켓의 전송 버전은 등록 시점에 고정된다. 요청 버전은 인박스 복원에서 설정 이력과 대조한다.
            require(entry.intent.toAdmission(requireNotNull(entry.receipt.orderId), channel.userId) == input.order) {
                "cancellation origin differs from retained admission"
            }
        }
        retainedOrigins[input.admissionSequence]?.let { origin ->
            require(origin.dispatchSequence == identity.targetInputSequence && origin.dispatchSequence < input.dispatchSequence)
            require(origin.copy(dispatchSequence = input.dispatchSequence, cancel = input.cancel) == input) {
                "cancellation origin differs from retained settlement"
            }
        }
        retainedTerminals[input.admissionSequence]?.let { require(cancel.terminalStatus == it) }
        val order = live[key]
        if (cancel.terminalStatus == null) {
            require(
                order != null && originals[key]?.let { origin ->
                    origin.dispatchSequence == identity.targetInputSequence && origin.dispatchSequence < input.dispatchSequence &&
                        origin.copy(dispatchSequence = input.dispatchSequence, cancel = input.cancel) == input
                } == true,
            )
        } else {
            require(order == null)
            require(
                input.marketAdmissionSequence <=
                    saved.financial.markets
                        .single { it.marketId == key.first }
                        .executedThrough,
            )
        }
        val terminal = cancel.terminalReservation
        if (terminal == null) {
            require(cancel.terminalResultSequence == null && cancel.terminalEngineSequence == null)
        } else {
            val initial = input.reservation
            require(terminal.status == OrderReservationStatus.SETTLED || terminal.status == OrderReservationStatus.RELEASED)
            require(terminal.remainingAmount == Amount.ZERO && terminal.remainingFeeReserveAmount == Amount.ZERO)
            require(
                terminal.marketId == initial.marketId && terminal.orderId == initial.orderId && terminal.userId == initial.userId &&
                    terminal.side == initial.side && terminal.assetId == initial.assetId && terminal.limitPrice == initial.limitPrice &&
                    terminal.initialQuantity == initial.initialQuantity && terminal.reservedAmount == initial.reservedAmount &&
                    terminal.feePolicySnapshot == initial.feePolicySnapshot &&
                    terminal.initialFeeReserveAmount == initial.initialFeeReserveAmount,
            ) { "terminal cancellation evidence differs from original reservation" }
            val terminalSequence = checkNotNull(cancel.terminalResultSequence)
            val terminalEngineSequence = checkNotNull(cancel.terminalEngineSequence)
            require(terminalSequence in identity.targetInputSequence..restoredResults.through(key.first))
            require(terminalEngineSequence in 0..restoredResults.engine(key.first))
            retainedResultsByMarket[key.first]?.get(terminalSequence)?.let { result ->
                require(result.engineSequenceAfter == terminalEngineSequence)
                require(
                    result.effects.any { effect ->
                        effect.orderId == input.order.orderId && effect.disposition != MatchingOrderDisposition.RESTING
                    },
                )
            }
        }
    }

    private fun validateUnsettledInputs() {
        for (market in configuration.manifest.markets) {
            val entries = saved.cancellations.filter { it.input.stream.marketId == market.market.marketId }
            val limits = configuration.limits.marketLimits.getValue(market.market.marketId)
            require(entries.size <= limits.maxDispatchEntries && entries.sumOf { it.canonicalBytes } <= limits.maxDispatchBytes)
            // receipt와 전달 payload를 모두 회수했어도 미정산 업무 의무의 빈 순번을 허용하지 않는다.
            val marketId = market.market.marketId
            val unsettled = hashSetOf<Long>()
            for ((key, input) in originals) {
                if (key.first == marketId && live.getValue(key).phase == LiveOrderPhase.PENDING) {
                    require(unsettled.add(input.dispatchSequence))
                }
            }
            for (entry in entries) require(unsettled.add(entry.input.dispatchSequence))
            require(unsettled.size.toLong() == issued.getValue(marketId).issued - restoredResults.dispatchedThrough(marketId)) {
                "unsettled input suffix contains a missing obligation"
            }
        }
    }

    private fun validateReceipts() {
        val receiptIds = hashSetOf<String>()
        val receiptInputs = hashSetOf<Pair<MarketId, Long>>()
        for (channel in saved.financial.inbox.channels) {
            for (entry in channel.cancelEntries) {
                require(configuration.manifest.supportsCommandVersion(entry.intent.marketId, entry.intent.expectedConfigurationVersion))
                require(entry.intent.marketId in configuration.manifest.markets.map { it.market.marketId })
                if (entry.receipt.code == CancelCode.ACCEPTED) {
                    val sequence = requireNotNull(entry.receipt.inputSequence)
                    require(sequence in 1..issued.getValue(entry.intent.marketId).issued)
                    require(entry.receipt.targetOrderId == entry.intent.targetOrderId)
                    val id = requireNotNull(entry.receipt.cancelId)
                    require(TradingIdentifiers.cancelSequence(configuration.manifest.lineage, id) in 1..saved.lastCancellationSequence)
                    require(receiptIds.add(id) && receiptInputs.add(entry.intent.marketId to sequence)) {
                        "retained cancellation receipts reuse an issued identity"
                    }
                    val token = RequestToken(channel.userId, channel.channel, channel.epoch, entry.sequence)

                    fun requireSameReceipt(input: FundsOrderDispatch) {
                        val identity = requireNotNull(input.cancel)
                        require(identity.requestToken == token && identity.cancelId == id && input.dispatchSequence == sequence)
                        require(input.order.marketId == entry.intent.marketId && input.order.orderId == entry.intent.targetOrderId)
                    }
                    cancellationByRequest[token]?.let(::requireSameReceipt)
                    cancellationById[id]?.let(::requireSameReceipt)
                    cancellationByInput[entry.intent.marketId to sequence]?.let(::requireSameReceipt)
                    if (sequence > restoredResults.dispatchedThrough(entry.intent.marketId)) {
                        val pending =
                            requireNotNull(
                                saved.cancellations.singleOrNull {
                                    it.input.order.marketId == entry.intent.marketId && it.input.order.orderId == entry.intent.targetOrderId
                                },
                            ) { "accepted cancellation receipt has no unfinished obligation" }
                        require(
                            pending.input.dispatchSequence == sequence &&
                                pending.input.cancel?.requestToken ==
                                RequestToken(channel.userId, channel.channel, channel.epoch, entry.sequence),
                        )
                    }
                }
            }
        }
    }
}
