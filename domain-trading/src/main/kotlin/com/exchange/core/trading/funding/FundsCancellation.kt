package com.exchange.core.trading.funding

import com.exchange.core.order.TradingOrderKey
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

internal class FundsCancellation(
    private val session: FundingSession,
) {
    fun admit(
        token: RequestToken,
        intent: CancelIntent,
    ): CancelReply {
        val current = session.runningBounded()
        val configuration = checkNotNull(session.dispatchConfiguration) { "cancellation requires a split funds role" }
        val deliveries = checkNotNull(session.dispatch)
        check(configuration.inputContractVersion == 2) { "cancellation requires input contract 2" }
        when (val lookup = current.inbox.lookupCancel(token, intent)) {
            is CancelInboxLookup.Repeated -> return CancelReply.Recorded(lookup.receipt, false)
            is CancelInboxLookup.Rejected -> return CancelReply.Refused(lookup.reason.name)
            CancelInboxLookup.Ready -> Unit
        }
        val context = current.contexts[intent.marketId]
        if (context == null ||
            (
                intent.expectedConfigurationVersion != current.manifest.configurationVersion &&
                    (
                        current.policies?.active == null ||
                            !current.manifest.supportsCommandVersion(intent.marketId, intent.expectedConfigurationVersion)
                    )
            )
        ) {
            return CancelReply.Refused("EXECUTION_CONTEXT_MISMATCH")
        }
        val key = TradingOrderKey(intent.marketId, intent.targetOrderId)

        fun reject(reason: String): CancelReply {
            val receipt = CancelReceipt(CancelCode.REJECTED, targetOrderId = intent.targetOrderId, reason = reason)
            session.boundedMutation { current.inbox.rememberCancel(token, intent, receipt) }
            return CancelReply.Recorded(receipt, true)
        }
        session.cancellations[key]?.let {
            return reject(if (it.input.order.userId == token.userId) "CANCEL_PENDING" else "NOT_ACTIVE")
        }
        val live = current.liveByOrder[key] ?: return reject("NOT_ACTIVE")
        if (live.order.userId != token.userId) return reject("NOT_ACTIVE")
        val original = checkNotNull(session.approvalInputs[live.admissionSequence]) { "active approval input is missing" }
        val sequence =
            try {
                deliveries.nextSequence(intent.marketId)
            } catch (_: ArithmeticException) {
                return CancelReply.Refused("EXHAUSTED")
            }
        val cancelSequence =
            try {
                Math.addExact(session.cancellations.lastSequence, 1L)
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
        if (!deliveries.canCancel(input) || !session.cancellations.hasCapacity(obligation, configuration.limits)) {
            return CancelReply.Refused("RETRYABLE_CAPACITY")
        }
        val receipt = CancelReceipt(CancelCode.ACCEPTED, id, intent.targetOrderId, sequence)
        session.boundedMutation {
            current.inbox.rememberCancel(token, intent, receipt)
            deliveries.recordCancellation(input)
            session.cancellations.record(key, obligation)
        }
        session.archiveFacts?.cancellation(input)
        return CancelReply.Recorded(receipt, true)
    }
}
