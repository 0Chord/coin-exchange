package com.exchange.core.trading.funding

import com.exchange.core.trading.funding.dispatch.FundsCancellationSnapshot
import com.exchange.core.trading.funding.state.FundingSession
import com.exchange.core.trading.protocol.dispatch.FundsCancelDispatch
import com.exchange.core.trading.request.CancelCode
import com.exchange.core.trading.request.CancelIntent
import com.exchange.core.trading.request.CancelReceipt
import com.exchange.core.trading.request.CancelReply
import com.exchange.core.trading.request.RequestToken
import com.exchange.core.trading.request.TradingIdentifiers
import com.exchange.core.trading.request.inbox.CancelInboxLookup

/** 취소 의무만 기록한다. 매칭 종료 결과를 받기 전에는 예약을 반환하지 않는다. */
internal fun FundingSession.admitCancel(
    token: RequestToken,
    intent: CancelIntent,
): CancelReply {
    val current = runningBounded()
    val configuration = checkNotNull(dispatchConfiguration) { "cancellation requires a split funds role" }
    val deliveries = checkNotNull(dispatch)
    check(configuration.inputContractVersion == 2) { "cancellation requires input contract 2" }
    when (val lookup = current.inbox.lookupCancel(token, intent)) {
        is CancelInboxLookup.Repeated -> return CancelReply.Recorded(lookup.receipt, false)
        is CancelInboxLookup.Rejected -> return CancelReply.Refused(lookup.reason.name)
        CancelInboxLookup.Ready -> Unit
    }
    val context = current.contexts[intent.marketId]
    if (context == null || intent.expectedConfigurationVersion != current.manifest.configurationVersion) {
        return CancelReply.Refused("EXECUTION_CONTEXT_MISMATCH")
    }
    val key = intent.marketId to intent.targetOrderId

    fun reject(reason: String): CancelReply {
        val receipt = CancelReceipt(CancelCode.REJECTED, targetOrderId = intent.targetOrderId, reason = reason)
        boundedMutation { current.inbox.rememberCancel(token, intent, receipt) }
        return CancelReply.Recorded(receipt, true)
    }
    cancellations[key]?.let {
        return reject(if (it.input.order.userId == token.userId) "CANCEL_PENDING" else "NOT_ACTIVE")
    }
    val live = current.liveByOrder[key] ?: return reject("NOT_ACTIVE")
    if (live.order.userId != token.userId) return reject("NOT_ACTIVE")
    val original = checkNotNull(approvalInputs[live.admissionSequence]) { "active approval input is missing" }
    val sequence =
        try {
            deliveries.nextSequence(intent.marketId)
        } catch (_: ArithmeticException) {
            return CancelReply.Refused("EXHAUSTED")
        }
    val cancelSequence =
        try {
            Math.addExact(lastCancellationSequence, 1L)
        } catch (_: ArithmeticException) {
            return CancelReply.Refused("EXHAUSTED")
        }
    val id = TradingIdentifiers.cancel(configuration.manifest.lineage, cancelSequence)
    val input =
        original.copy(
            dispatchSequence = sequence,
            cancel = FundsCancelDispatch(id, token, cancelSequence, original.dispatchSequence),
        )
    val obligation = FundsCancellationSnapshot(input)
    val limits = configuration.limits
    val local = limits.marketLimits.getValue(intent.marketId)
    if (!deliveries.canCancel(input) || cancellations.size >= limits.maxDispatchEntries ||
        cancellations.values.count { it.input.stream.marketId == intent.marketId } >= local.maxDispatchEntries ||
        obligation.canonicalBytes > limits.maxDispatchBytes - cancellationBytes ||
        obligation.canonicalBytes > local.maxDispatchBytes -
        cancellations.values
            .filter { it.input.stream.marketId == intent.marketId }
            .sumOf { it.canonicalBytes }
    ) {
        return CancelReply.Refused("RETRYABLE_CAPACITY")
    }
    val receipt = CancelReceipt(CancelCode.ACCEPTED, id, intent.targetOrderId, sequence)
    boundedMutation {
        current.inbox.rememberCancel(token, intent, receipt)
        deliveries.recordCancellation(input)
        recordCancellation(key, obligation)
    }
    archiveFacts?.cancellation(input)
    return CancelReply.Recorded(receipt, true)
}
