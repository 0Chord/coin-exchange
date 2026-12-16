package com.exchange.core.api.trading.infrastructure.aeron.cli

import com.exchange.core.api.trading.infrastructure.codec.admission.DevelopmentBalanceResultPayload
import com.exchange.core.trading.history.AdmissionDecision
import com.exchange.core.trading.history.AdmissionRecord
import com.exchange.core.trading.runtime.TradingSnapshot

internal object TradingSnapshotFields {
    /** 대기 순서와 최초 응답을 보존한다. 거절된 요청에 붙은 원장 ID는 전표로 집계하지 않는다. */
    fun snapshot(state: TradingSnapshot): Map<String, Any?> =
        mapOf(
            "balances" to state.balances.map(TradingValueFields::balance),
            "preparationCount" to state.preparations.size,
            "pendingOrderCount" to state.pendingOrders.size,
            "requestRecordCount" to state.requests.size,
            "lastSequence" to state.lastAdmissionSequence,
            "preparations" to state.preparations.map { FundingResultFields.funding(DevelopmentBalanceResultPayload.Prepared(it.result)) },
            "pendingOrders" to state.pendingOrders.map(::record),
            "requests" to
                state.requests.map { request ->
                    mapOf(
                        "requestId" to request.requestId,
                        "order" to TradingValueFields.order(request.order),
                        "market" to TradingValueFields.market(request.market),
                        "feePolicy" to TradingValueFields.feePolicy(request.feePolicySnapshot),
                        "ledgerTransactionId" to request.ledgerTransactionId,
                        "result" to decision(request.result),
                    ) + TradingValueFields.instant(request.occurredAt)
                },
            "transactions" to state.ledgerTransactions.map(TradingValueFields::transaction),
        )

    private fun record(record: AdmissionRecord): Map<String, Any?> =
        mapOf(
            "sequence" to record.sequence,
            "candidate" to
                record.candidate.let { candidate ->
                    mapOf(
                        "order" to TradingValueFields.order(candidate.order),
                        "market" to TradingValueFields.market(candidate.market),
                        "feePolicy" to TradingValueFields.feePolicy(candidate.feePolicySnapshot),
                        "previousBalance" to TradingValueFields.balance(candidate.previousBalance),
                        "nextBalance" to TradingValueFields.balance(candidate.nextBalance),
                        "reservation" to TradingValueFields.reservation(candidate.reservation),
                        "reserveTransaction" to TradingValueFields.transaction(candidate.reserveTransaction),
                    )
                },
        )

    private fun decision(result: AdmissionDecision): Map<String, Any?> =
        when (result) {
            is AdmissionDecision.Accepted -> {
                mapOf("outcome" to "ACCEPTED", "record" to record(result.record))
            }

            is AdmissionDecision.Rejected -> {
                mapOf(
                    "outcome" to "REJECTED",
                    "reason" to result.reason.name,
                    "insufficientBalance" to result.insufficientBalance?.let(TradingValueFields::insufficientBalance),
                )
            }
        }
}
