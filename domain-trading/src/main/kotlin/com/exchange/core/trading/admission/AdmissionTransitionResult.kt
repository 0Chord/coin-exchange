package com.exchange.core.trading.admission

import com.exchange.core.fee.TradingFeePolicySnapshot
import com.exchange.core.ledger.balance.Balance
import com.exchange.core.market.MarketDefinition
import com.exchange.core.order.OrderAdmissionInput
import com.exchange.core.order.TimeInForce
import com.exchange.core.order.reservation.OrderReservation

/** callback 안에서만 쓰는 예약 결과다. 예약 원장이나 과거 잔고 객체 그래프는 소유하지 않는다. */
internal sealed class AdmissionTransitionResult {
    class Calculated(
        order: OrderAdmissionInput,
        market: MarketDefinition,
        feePolicySnapshot: TradingFeePolicySnapshot,
        previousBalance: Balance,
        val nextBalance: Balance,
        val reservation: OrderReservation,
        allowedImmediateLimit: TimeInForce?,
    ) : AdmissionTransitionResult() {
        private val balanceUserId = previousBalance.userId
        private val balanceAssetId = previousBalance.assetId
        private val previousAvailable = previousBalance.available.value
        private val previousHold = previousBalance.hold.value

        init {
            require(nextBalance.userId == balanceUserId && nextBalance.assetId == balanceAssetId)
            validateAdmissionTransition(
                order,
                market,
                feePolicySnapshot,
                reservation,
                balanceUserId,
                balanceAssetId,
                previousAvailable,
                previousHold,
                nextBalance.available.value,
                nextBalance.hold.value,
                allowedImmediateLimit,
            )
        }

        fun hasPreviousBalance(balance: Balance): Boolean =
            balance.userId == balanceUserId && balance.assetId == balanceAssetId &&
                balance.available.value == previousAvailable && balance.hold.value == previousHold
    }

    data class Rejected(
        val reason: OrderAdmissionResult.Reason,
        val insufficientBalance: OrderAdmissionResult.InsufficientBalance? = null,
    ) : AdmissionTransitionResult()
}
