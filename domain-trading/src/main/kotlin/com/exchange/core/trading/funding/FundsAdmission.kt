package com.exchange.core.trading.funding

import com.exchange.core.common.Amount
import com.exchange.core.common.UserId
import com.exchange.core.ledger.balance.Balance
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.trading.admission.AdmissionTransitionResult
import com.exchange.core.trading.admission.OrderAdmissionInput
import com.exchange.core.trading.admission.OrderAdmissionResult
import com.exchange.core.trading.funding.state.BoundedLiveOrder
import com.exchange.core.trading.funding.state.BoundedMarketProgress
import com.exchange.core.trading.funding.state.BoundedTradingData
import com.exchange.core.trading.funding.state.FundingSession
import com.exchange.core.trading.protocol.dispatch.FundsDispatchCharge
import com.exchange.core.trading.request.AdmissionCode
import com.exchange.core.trading.request.AdmissionReceipt
import com.exchange.core.trading.request.AdmissionReply
import com.exchange.core.trading.request.LiveOrderPhase
import com.exchange.core.trading.request.OrderIntent
import com.exchange.core.trading.request.RequestToken
import com.exchange.core.trading.request.TradingBalanceKey
import com.exchange.core.trading.request.TradingIdentifiers
import com.exchange.core.trading.request.inbox.InboxLookup
import com.exchange.core.trading.request.topology.TradingMarketContext
import java.time.Instant

internal fun FundingSession.admit(
    token: RequestToken,
    intent: OrderIntent,
    at: Instant,
    atLogPosition: Long = 0L,
    allowLimitIoc: Boolean = false,
    allowLimitFok: Boolean = false,
): AdmissionReply {
    val current = runningBounded()
    when (val lookup = current.inbox.lookup(token, intent)) {
        is InboxLookup.Repeated -> return AdmissionReply.Recorded(lookup.receipt, newlyRecorded = false)
        is InboxLookup.Rejected -> return AdmissionReply.Refused(lookup.reason.name)
        InboxLookup.Ready -> Unit
    }
    val context = current.contexts[intent.marketId]
    if (context == null || intent.expectedConfigurationVersion != current.manifest.configurationVersion) {
        return AdmissionReply.Refused("EXECUTION_CONTEXT_MISMATCH")
    }
    val expiration = intent.expiresAtEpochMillis
    if (expiration != null && dispatchConfiguration?.inputContractVersion == 2 && at.toEpochMilli() >= expiration) {
        val receipt = AdmissionReceipt(AdmissionCode.REJECTED, reason = OrderAdmissionResult.Reason.EXPIRED_AT_ADMISSION)
        boundedMutation { current.inbox.remember(token, intent, receipt) }
        return AdmissionReply.Recorded(receipt, newlyRecorded = true)
    }
    val progress = current.markets.getValue(intent.marketId)
    if (!current.hasOrderCapacity(progress)) return AdmissionReply.Refused("RETRYABLE_CAPACITY")
    val baseKey = TradingBalanceKey(token.userId, context.market.baseAssetId)
    val quoteKey = TradingBalanceKey(token.userId, context.market.quoteAssetId)
    val baseBalance = current.balances[baseKey]
    val quoteBalance = current.balances[quoteKey]
    val baseExists = baseBalance != null
    val quoteExists = quoteBalance != null
    val requiredKeys = (if (baseExists) 0 else 1) + (if (quoteExists) 0 else 1)
    if (!current.hasAccountCapacity(token.userId, requiredKeys)) return AdmissionReply.Refused("RETRYABLE_CAPACITY")
    val sequence = Math.addExact(current.lastAdmissionSequence, 1L)
    val marketSequence = Math.addExact(progress.lastAssigned, 1L)
    val lineage = current.manifest.lineage
    val ledgerIdentifiers =
        if (ledger != null || archiveFacts != null) TradingIdentifiers.admission(lineage, sequence) else null
    val orderId = ledgerIdentifiers?.orderId ?: TradingIdentifiers.order(lineage, sequence)
    val input = intent.toAdmission(orderId, token.userId)
    if (queryAdmissions?.canRecord(input.marketId, FundsDispatchCharge.dispatch(input, context)) == false) {
        return AdmissionReply.Refused("RETRYABLE_CAPACITY")
    }
    val dispatchAdmission = dispatch?.admission(input)
    if (dispatch != null && dispatchAdmission == null) return AdmissionReply.Refused("RETRYABLE_CAPACITY")
    val isBuy = intent.side == Side.BUY
    val reservedKey = if (isBuy) quoteKey else baseKey
    val currentBalance = if (isBuy) quoteBalance else baseBalance
    val balance = currentBalance ?: Balance(token.userId, reservedKey.assetId, Amount.ZERO, Amount.ZERO)
    val calculation = calculateAdmission(input, context, balance, allowLimitIoc, allowLimitFok)
    if (calculation is AdmissionTransitionResult.Rejected) {
        val receipt =
            AdmissionReceipt(AdmissionCode.REJECTED, reason = calculation.reason, insufficientBalance = calculation.insufficientBalance)
        boundedMutation { current.inbox.remember(token, intent, receipt) }
        return AdmissionReply.Recorded(receipt, newlyRecorded = true)
    }
    val candidate = calculation as AdmissionTransitionResult.Calculated
    check(candidate.hasPreviousBalance(balance))
    val transaction =
        ledgerIdentifiers?.let {
            admissionCalculator.reserveTransaction(input, candidate.reservation, it.reserveTransactionId, at)
        }
    val ledgerBatch =
        ledger?.let { journal ->
            journal.prepare(atLogPosition, listOf(checkNotNull(transaction)), leaveRoomForResult = true)
                ?: return AdmissionReply.Refused("RETRYABLE_CAPACITY")
        }
    val live =
        BoundedLiveOrder(
            sequence,
            marketSequence,
            input,
            candidate.reservation,
            LiveOrderPhase.PENDING,
            activeDispatchBytes = dispatchAdmission?.activeBytes ?: 0L,
        )
    val receipt = AdmissionReceipt(AdmissionCode.ACCEPTED, input.orderId, sequence, marketSequence)
    val delivery = dispatch?.prepare(live.snapshot(), dispatchAdmission)
    boundedMutation {
        current.accounts.add(token.userId)
        if (!baseExists) current.balances[baseKey] = Balance(baseKey.userId, baseKey.assetId, Amount.ZERO, Amount.ZERO)
        if (!quoteExists) current.balances[quoteKey] = Balance(quoteKey.userId, quoteKey.assetId, Amount.ZERO, Amount.ZERO)
        current.balances[reservedKey] = candidate.nextBalance
        current.accept(progress, live)
        current.inbox.remember(token, intent, receipt)
        delivery?.let {
            checkNotNull(dispatch).record(it, dispatchAdmission)
            queryAdmissions?.record(it)
            recordApproval(it)
        }
        ledgerBatch?.let { checkNotNull(ledger).record(it) }
    }
    if (archiveFacts != null) {
        archiveFacts.admission(checkNotNull(delivery))
        archiveFacts.ledger(atLogPosition, listOf(checkNotNull(transaction)))
    }
    return AdmissionReply.Recorded(receipt, newlyRecorded = true)
}

private fun BoundedTradingData.hasOrderCapacity(progress: BoundedMarketProgress): Boolean {
    val limits = manifest.limits
    return liveBySequence.size < limits.maxActiveOrders && progress.activeCount < limits.maxMarketActiveOrders &&
        pendingCount < limits.maxPendingOrders && progress.pending.size < limits.maxMarketPendingOrders
}

private fun BoundedTradingData.hasAccountCapacity(
    userId: UserId,
    requiredKeys: Int,
): Boolean =
    requiredKeys <= manifest.limits.maxBalanceKeys - balances.size && (userId in accounts || accounts.size < manifest.limits.maxAccounts)

private fun FundingSession.calculateAdmission(
    input: OrderAdmissionInput,
    context: TradingMarketContext,
    balance: Balance,
    allowLimitIoc: Boolean,
    allowLimitFok: Boolean,
): AdmissionTransitionResult {
    if (input.orderType == OrderType.MARKET && dispatchConfiguration == null) {
        return AdmissionTransitionResult.Rejected(OrderAdmissionResult.Reason.UNSUPPORTED_ORDER_CONDITION)
    }
    val allowedImmediateLimit =
        if (dispatchConfiguration?.inputContractVersion == 2) {
            when (input.timeInForce) {
                TimeInForce.GTC -> null
                TimeInForce.IOC -> if (allowLimitIoc) TimeInForce.IOC else null
                TimeInForce.FOK -> if (allowLimitFok) TimeInForce.FOK else null
                TimeInForce.GTD -> TimeInForce.GTD
            }
        } else {
            null
        }
    return admissionCalculator.calculateTransition(input, context.market, context.feePolicySnapshot, balance, allowedImmediateLimit)
}

private fun BoundedTradingData.accept(
    progress: BoundedMarketProgress,
    live: BoundedLiveOrder,
) {
    liveBySequence[live.admissionSequence] = live
    liveByOrder[live.order.marketId to live.order.orderId] = live
    progress.pending.addLast(live)
    progress.activeCount++
    pendingCount++
    progress.lastAssigned = live.marketAdmissionSequence
    lastAdmissionSequence = live.admissionSequence
}
