package com.exchange.core.trading.funding

import com.exchange.core.ledger.balance.Balance
import com.exchange.core.order.OrderAdmissionInput
import com.exchange.core.order.OrderType
import com.exchange.core.order.TimeInForce
import com.exchange.core.trading.admission.AdmissionTransitionResult
import com.exchange.core.trading.admission.OrderAdmissionResult
import com.exchange.core.trading.funding.state.BoundedTradingData
import com.exchange.core.trading.funding.state.FundingSession
import com.exchange.core.trading.policy.PolicyOrigin
import com.exchange.core.trading.protocol.dispatch.DispatchAdmission
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.request.AdmissionCode
import com.exchange.core.trading.request.AdmissionReceipt
import com.exchange.core.trading.request.AdmissionReply
import com.exchange.core.trading.request.OrderIntent
import com.exchange.core.trading.request.RequestToken
import com.exchange.core.trading.request.TradingIdentifiers
import com.exchange.core.trading.request.inbox.InboxLookup
import com.exchange.core.trading.request.topology.PolicyStamp
import com.exchange.core.trading.request.topology.TradingMarketContext
import java.time.Instant

internal class FundsAdmission(
    private val session: FundingSession,
) {
    fun admit(
        token: RequestToken,
        intent: OrderIntent,
        at: Instant,
        atLogPosition: Long,
        allowLimitIoc: Boolean,
        allowLimitFok: Boolean,
    ): AdmissionReply {
        val current = session.runningBounded()
        when (val lookup = current.inbox.lookup(token, intent)) {
            is InboxLookup.Repeated -> return AdmissionReply.Recorded(lookup.receipt, newlyRecorded = false)
            is InboxLookup.Rejected -> return AdmissionReply.Refused(lookup.reason.name)
            InboxLookup.Ready -> Unit
        }
        val configured = current.contexts[intent.marketId] ?: return AdmissionReply.Refused("EXECUTION_CONTEXT_MISMATCH")
        val active = current.policies?.active
        if (intent.expectedConfigurationVersion != current.manifest.configurationVersion &&
            (active == null || !current.manifest.supportsCommandVersion(intent.marketId, intent.expectedConfigurationVersion))
        ) {
            return AdmissionReply.Refused("EXECUTION_CONTEXT_MISMATCH")
        }
        if (active?.preparing(intent) == true) return AdmissionReply.Refused("MARKET_PREPARING")
        val selected = active?.resolve(token.userId, intent, configured.ordinal)
        if ((active != null && selected == null) || (active == null && intent.expectedMarketRevision != null)) {
            return AdmissionReply.Refused("POLICY_CHANGED")
        }
        if (selected != null && !selected.open) {
            return reject(current, token, intent, OrderAdmissionResult.Reason.MARKET_CLOSED, stamp = selected.stamp)
        }
        if (selected != null && selected.context == null) {
            return reject(current, token, intent, OrderAdmissionResult.Reason.UNSUPPORTED_ORDER_CONDITION, stamp = selected.stamp)
        }
        val expiration = intent.expiresAtEpochMillis
        if (expiration != null && session.dispatchConfiguration?.inputContractVersion == 2 && at.toEpochMilli() >= expiration) {
            return reject(current, token, intent, OrderAdmissionResult.Reason.EXPIRED_AT_ADMISSION, stamp = selected?.stamp)
        }

        val slot =
            current.admissionSlot(token.userId, configured.market, intent.side)
                ?: return AdmissionReply.Refused("RETRYABLE_CAPACITY")
        val lineage = current.manifest.lineage
        val identifiers =
            if (session.ledger != null || session.archiveFacts != null) TradingIdentifiers.admission(lineage, slot.sequence) else null
        val input = intent.toAdmission(identifiers?.orderId ?: TradingIdentifiers.order(lineage, slot.sequence), token.userId)
        val applied = selected?.context?.let { PolicyOrigin.bind(it, input, lineage, slot.sequence, slot.marketSequence) }
        val context = applied ?: configured
        val dispatch = session.dispatch
        val dispatchAdmission = dispatch?.admission(input, context)
        if (dispatch != null && dispatchAdmission == null) return AdmissionReply.Refused("RETRYABLE_CAPACITY")
        if (dispatchAdmission != null && session.queryAdmissions?.canRecord(input.marketId, dispatchAdmission.dispatchBytes) == false) {
            return AdmissionReply.Refused("RETRYABLE_CAPACITY")
        }

        val candidate = calculateAdmission(input, context, slot.balance, allowLimitIoc, allowLimitFok)
        if (candidate is AdmissionTransitionResult.Rejected) {
            return reject(current, token, intent, candidate.reason, candidate.insufficientBalance, selected?.stamp)
        }
        candidate as AdmissionTransitionResult.Calculated
        check(candidate.hasPreviousBalance(slot.balance))
        val transaction =
            identifiers?.let {
                session.admissionCalculator.reserveTransaction(input, candidate.reservation, it.reserveTransactionId, at)
            }
        val journal = session.ledger
        val ledgerBatch =
            journal?.let {
                it.prepare(atLogPosition, listOf(checkNotNull(transaction)), leaveRoomForResult = true)
                    ?: return AdmissionReply.Refused("RETRYABLE_CAPACITY")
            }

        val live = slot.pendingOrder(input, candidate.reservation, dispatchAdmission?.activeBytes ?: 0L, applied)
        val receipt = AdmissionReceipt(AdmissionCode.ACCEPTED, input.orderId, slot.sequence, slot.marketSequence, stamp = applied?.stamp)
        val delivery = dispatch?.prepare(live, dispatchAdmission)
        session.boundedMutation {
            current.recordAdmission(slot, live, candidate.nextBalance)
            current.inbox.remember(token, intent, receipt, applied)
            if (delivery != null) recordDelivery(delivery, checkNotNull(dispatchAdmission))
            if (ledgerBatch != null) journal.record(ledgerBatch)
        }
        session.archiveFacts?.let { archive ->
            archive.admission(checkNotNull(delivery))
            archive.ledger(atLogPosition, listOf(checkNotNull(transaction)))
        }
        return AdmissionReply.Recorded(receipt, newlyRecorded = true)
    }

    private fun calculateAdmission(
        input: OrderAdmissionInput,
        context: TradingMarketContext,
        balance: Balance,
        allowLimitIoc: Boolean,
        allowLimitFok: Boolean,
    ): AdmissionTransitionResult {
        val configuration = session.dispatchConfiguration
        if (input.orderType == OrderType.MARKET && configuration == null) {
            return AdmissionTransitionResult.Rejected(OrderAdmissionResult.Reason.UNSUPPORTED_ORDER_CONDITION)
        }
        val allowedLimit =
            if (configuration?.inputContractVersion == 2) {
                when (input.timeInForce) {
                    TimeInForce.GTC -> null
                    TimeInForce.IOC -> if (allowLimitIoc) TimeInForce.IOC else null
                    TimeInForce.FOK -> if (allowLimitFok) TimeInForce.FOK else null
                    TimeInForce.GTD -> TimeInForce.GTD
                }
            } else {
                null
            }
        return session.admissionCalculator.calculateTransition(input, context.market, context.feePolicySnapshot, balance, allowedLimit)
    }

    private fun recordDelivery(
        delivery: FundsOrderDispatch,
        admission: DispatchAdmission,
    ) {
        checkNotNull(session.dispatch).record(delivery, admission)
        session.queryAdmissions?.record(delivery)
        session.recordApproval(delivery)
    }

    private fun reject(
        current: BoundedTradingData,
        token: RequestToken,
        intent: OrderIntent,
        reason: OrderAdmissionResult.Reason,
        insufficientBalance: OrderAdmissionResult.InsufficientBalance? = null,
        stamp: PolicyStamp? = null,
    ): AdmissionReply.Recorded {
        val receipt = AdmissionReceipt(AdmissionCode.REJECTED, reason = reason, insufficientBalance = insufficientBalance, stamp = stamp)
        session.boundedMutation { current.inbox.remember(token, intent, receipt) }
        return AdmissionReply.Recorded(receipt, newlyRecorded = true)
    }
}
