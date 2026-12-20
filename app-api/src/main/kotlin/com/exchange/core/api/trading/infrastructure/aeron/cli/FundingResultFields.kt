package com.exchange.core.api.trading.infrastructure.aeron.cli

import com.exchange.core.api.trading.infrastructure.codec.admission.AdmissionResultPayload
import com.exchange.core.api.trading.infrastructure.codec.admission.DevelopmentBalanceResultPayload

internal object FundingResultFields {
    fun funding(payload: DevelopmentBalanceResultPayload): Map<String, Any?> =
        when (payload) {
            is DevelopmentBalanceResultPayload.Prepared -> {
                payload.result.let { result ->
                    mapOf(
                        "preparationId" to result.opening.preparationId,
                        "userId" to result.opening.userId.value,
                        "assetId" to result.opening.assetId.value,
                        "amount" to result.opening.amount.value,
                        "ledgerTransactionId" to result.ledgerTransactionId,
                        "occurredAt" to result.occurredAt.toString(),
                        "alreadyPrepared" to result.alreadyPrepared,
                    )
                }
            }

            is DevelopmentBalanceResultPayload.Rejected -> {
                mapOf(
                    "preparationId" to payload.opening.preparationId,
                    "userId" to payload.opening.userId.value,
                    "assetId" to payload.opening.assetId.value,
                    "amount" to payload.opening.amount.value,
                    "reason" to payload.reason.name,
                )
            }
        }

    /** wire 접수 응답과 같은 작은 결과만 내보낸다. 내부 후보는 state에만 있다. */
    fun admission(payload: AdmissionResultPayload): Map<String, Any?> =
        mapOf(
            "userId" to payload.userId,
            "requestId" to payload.requestId,
            "marketId" to payload.marketId,
            "orderId" to payload.orderId,
        ) +
            when (payload) {
                is AdmissionResultPayload.Accepted -> {
                    mapOf("outcome" to "ACCEPTED", "sequence" to payload.sequence)
                }

                is AdmissionResultPayload.Rejected -> {
                    mapOf(
                        "outcome" to "REJECTED",
                        "reason" to payload.reason.name,
                        "insufficientBalance" to payload.insufficientBalance?.let(TradingValueFields::insufficientBalance),
                    )
                }
            }
}
