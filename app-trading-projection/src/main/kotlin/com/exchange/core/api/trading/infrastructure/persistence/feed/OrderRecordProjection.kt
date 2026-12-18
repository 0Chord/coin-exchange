package com.exchange.core.api.trading.infrastructure.persistence.feed

import com.exchange.core.api.trading.application.model.order.OrderPolicyEvidence
import com.exchange.core.api.trading.application.model.order.OrderQueryOrderState
import com.exchange.core.api.trading.application.model.order.OrderQueryRecord
import com.exchange.core.api.trading.application.model.order.OrderRecordTransition
import com.exchange.core.api.trading.application.port.OrderQueryOriginsPendingException
import com.exchange.core.api.trading.infrastructure.persistence.query.OrderQueryDatabase
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.result.MatchingOrderEffect
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope

internal class OrderRecordProjection(
    private val query: OrderQueryDatabase,
) {
    fun admissionRecord(origin: FundsOrderDispatch): OrderQueryRecord =
        OrderQueryRecord(
            fundsLineage = query.namespace.fundsLineage,
            marketId = origin.order.marketId.value,
            userId = origin.order.userId.value,
            side = origin.order.side,
            orderType = origin.order.orderType,
            timeInForce = origin.order.timeInForce,
            price = origin.order.price?.value,
            initialQuantity = origin.order.quantity?.value,
            admissionSequence = origin.admissionSequence,
            marketAdmissionSequence = origin.marketAdmissionSequence,
            filledQuantity = 0,
            remainingQuantity = null,
            cancelledQuantity = 0,
            notExecutedQuantity = 0,
            state = OrderQueryOrderState.MATCHING_PENDING,
            quoteBudget = origin.order.quoteBudget?.value,
            expiresAtEpochMillis = origin.order.expiresAtEpochMillis,
            policy = OrderPolicyEvidence.from(origin.context),
        )

    fun project(
        effect: MatchingOrderEffect,
        result: MatchingResultEnvelope,
        financial: Long,
    ): OrderQueryRecord {
        val origin = admissionRecord(effect.origin)
        val previous =
            query.findRecord(origin.marketId, origin.orderId) ?: throw OrderQueryOriginsPendingException(origin.admissionSequence)
        return OrderRecordTransition(origin, previous, effect, result, financial).project()
    }
}
