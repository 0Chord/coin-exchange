package com.exchange.core.trading

import com.exchange.core.common.Amount
import com.exchange.core.fee.FeeProductType
import com.exchange.core.fee.TradingFeePolicySnapshot
import com.exchange.core.ledger.Balance
import com.exchange.core.ledger.InsufficientBalanceException
import com.exchange.core.ledger.LedgerPosting
import com.exchange.core.ledger.LedgerPostingSide
import com.exchange.core.ledger.LedgerTransaction
import com.exchange.core.ledger.LedgerTransactionType
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.order.market.MarketDefinition
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.order.reservation.OrderReservationCalculator
import com.exchange.core.trading.OrderAdmissionResult.Reason
import java.time.Instant
import java.util.HexFormat

/** 기존 주문·자금 규칙으로 후보를 조합한다. 외부 상태는 변경하지 않는다. */
class OrderAdmissionCalculator(
    private val reservationCalculator: OrderReservationCalculator,
) {
    /**
     * 예상 거절은 결과로, 잘못된 서버 문맥이나 계산 오류는 예외로 전달한다.
     * 기록 ID·시각은 호출자가 정하며, 계산 완료가 접수·저장 완료를 뜻하지 않는다.
     */
    fun calculate(
        order: OrderAdmissionInput,
        market: MarketDefinition,
        feePolicySnapshot: TradingFeePolicySnapshot,
        balance: Balance,
        ledgerTransactionId: String,
        occurredAt: Instant,
    ): OrderAdmissionResult {
        staticRejectionReason(order)?.let { return OrderAdmissionResult.Rejected(it) }

        validateContext(order, market, feePolicySnapshot, balance)
        require(validIdentifier(ledgerTransactionId)) { "원장 거래 식별자가 잘못됐습니다" }
        val transition = calculatePreparedTransition(order, market, feePolicySnapshot, balance)
        if (transition is AdmissionTransitionResult.Rejected) {
            return OrderAdmissionResult.Rejected(transition.reason, transition.insufficientBalance)
        }
        transition as AdmissionTransitionResult.Calculated
        val reservation = transition.reservation
        val nextBalance = transition.nextBalance
        val transaction = reserveTransaction(order, reservation, ledgerTransactionId, occurredAt)
        return OrderAdmissionResult.Calculated(
            OrderAdmissionCandidate(order, market, feePolicySnapshot, balance, nextBalance, reservation, transaction),
        )
    }

    internal fun reserveTransaction(
        order: OrderAdmissionInput,
        reservation: OrderReservation,
        ledgerTransactionId: String,
        occurredAt: Instant,
    ): LedgerTransaction {
        val requirementAsset = reservation.assetId
        val requirementAmount = reservation.reservedAmount
        val account = "USER:${order.userId.value}:${requirementAsset.value}"
        return LedgerTransaction(
            ledgerTransactionId = ledgerTransactionId,
            sourceEventId = reserveSourceId(order),
            transactionType = LedgerTransactionType.RESERVE,
            occurredAt = occurredAt,
            postings =
                listOf(
                    LedgerPosting("$account:AVAILABLE", requirementAsset, LedgerPostingSide.DEBIT, requirementAmount),
                    LedgerPosting("$account:HOLD", requirementAsset, LedgerPostingSide.CREDIT, requirementAmount),
                ),
        )
    }

    internal fun calculateTransition(
        order: OrderAdmissionInput,
        market: MarketDefinition,
        feePolicySnapshot: TradingFeePolicySnapshot,
        balance: Balance,
        allowedImmediateLimit: TimeInForce? = null,
    ): AdmissionTransitionResult {
        staticRejectionReason(order, allowedImmediateLimit)?.let { return AdmissionTransitionResult.Rejected(it) }
        validateContext(order, market, feePolicySnapshot, balance)
        return calculatePreparedTransition(order, market, feePolicySnapshot, balance, allowedImmediateLimit)
    }

    private fun validateContext(
        order: OrderAdmissionInput,
        market: MarketDefinition,
        feePolicySnapshot: TradingFeePolicySnapshot,
        balance: Balance,
    ) {
        require(order.marketId == market.marketId) { "주문과 마켓 정의가 다릅니다" }
        require(order.userId == balance.userId) { "주문과 잔고 소유자가 다릅니다" }
        val expectedAssetId =
            when (order.side) {
                Side.BUY -> market.quoteAssetId
                Side.SELL -> market.baseAssetId
            }
        require(expectedAssetId == balance.assetId) { "주문 방향에 맞는 예약 자산의 잔고가 아닙니다" }
        require(validIdentifier(market.baseAssetId.value, accountPart = true)) { "base 자산 식별자가 잘못됐습니다" }
        require(validIdentifier(market.quoteAssetId.value, accountPart = true)) { "quote 자산 식별자가 잘못됐습니다" }
        require(feePolicySnapshot.productType == FeeProductType.SPOT) { "현물 수수료 정책이 필요합니다" }
    }

    private fun calculatePreparedTransition(
        order: OrderAdmissionInput,
        market: MarketDefinition,
        feePolicySnapshot: TradingFeePolicySnapshot,
        balance: Balance,
        allowedImmediateLimit: TimeInForce? = null,
    ): AdmissionTransitionResult {
        if (order.orderType == OrderType.MARKET && market.marketOrderProtectionBps == null) {
            return AdmissionTransitionResult.Rejected(Reason.UNSUPPORTED_ORDER_CONDITION)
        }
        // 수량·정책 문맥을 먼저 확인했으므로 이 단계의 알려진 실패는 금액 표현 거절이다.
        // 뒤의 잔고·예약·원장 오류까지 같은 거절로 바꾸지 않는다.
        val requirement =
            try {
                reservationCalculator.calculate(
                    market,
                    order.side,
                    order.price,
                    order.quantity,
                    feePolicySnapshot,
                    order.orderType,
                    order.quoteBudget,
                )
            } catch (_: IllegalArgumentException) {
                return AdmissionTransitionResult.Rejected(Reason.UNREPRESENTABLE_RESERVATION)
            }

        val nextBalance =
            try {
                balance.reserve(requirement.totalReserveAmount)
            } catch (error: InsufficientBalanceException) {
                return AdmissionTransitionResult.Rejected(
                    Reason.INSUFFICIENT_BALANCE,
                    OrderAdmissionResult.InsufficientBalance(
                        assetId = error.assetId,
                        available = error.available,
                        required = error.requested,
                        shortfall = Amount(error.requested.value - error.available.value),
                    ),
                )
            }
        val reservation =
            OrderReservation.create(
                marketId = order.marketId,
                orderId = order.orderId,
                userId = order.userId,
                side = order.side,
                limitPrice = order.price,
                quantity = order.quantity,
                requirement = requirement,
                feePolicySnapshot = feePolicySnapshot,
                orderType = order.orderType,
                quoteBudget = order.quoteBudget,
            )
        return AdmissionTransitionResult.Calculated(
            order,
            market,
            feePolicySnapshot,
            balance,
            nextBalance,
            reservation,
            allowedImmediateLimit,
        )
    }

    internal fun supports(
        orderType: OrderType,
        timeInForce: TimeInForce,
        allowedImmediateLimit: TimeInForce? = null,
    ): Boolean =
        (orderType == OrderType.LIMIT && (timeInForce == TimeInForce.GTC || timeInForce == allowedImmediateLimit)) ||
            (orderType == OrderType.MARKET && timeInForce == TimeInForce.IOC)

    /**
     * 과거 승인 원문의 정적 조건만 대조한다. 현재 잔고로 재승인하거나 예약/원장을 만들지 않는다.
     * 신규 접수와 같은 식별자/주문 조건 및 기존 예약 계산기의 단위·표현 범위 규칙을 사용한다.
     */
    internal fun validateAcceptedOrder(
        order: OrderAdmissionInput,
        market: MarketDefinition,
        feePolicySnapshot: TradingFeePolicySnapshot,
        allowedImmediateLimit: TimeInForce? = null,
    ) {
        require(staticRejectionReason(order, allowedImmediateLimit) == null) { "accepted receipt contains a statically rejected order" }
        require(order.marketId == market.marketId) { "accepted receipt market differs" }
        require(validIdentifier(market.baseAssetId.value, accountPart = true))
        require(validIdentifier(market.quoteAssetId.value, accountPart = true))
        require(feePolicySnapshot.productType == FeeProductType.SPOT)
        reservationCalculator.calculate(
            market,
            order.side,
            order.price,
            order.quantity,
            feePolicySnapshot,
            order.orderType,
            order.quoteBudget,
        )
    }

    private fun staticRejectionReason(
        order: OrderAdmissionInput,
        allowedImmediateLimit: TimeInForce? = null,
    ): Reason? =
        when {
            !validOrderIdentifiers(order) -> {
                Reason.INVALID_ORDER_IDENTIFIER
            }

            !supports(order.orderType, order.timeInForce, allowedImmediateLimit) -> {
                Reason.UNSUPPORTED_ORDER_CONDITION
            }

            order.orderType == OrderType.LIMIT && (order.price == null || order.quantity == null || order.quoteBudget != null) -> {
                Reason.UNSUPPORTED_ORDER_CONDITION
            }

            order.orderType == OrderType.MARKET &&
                (
                    order.price != null ||
                        (order.side == Side.BUY && (order.quantity != null || order.quoteBudget == null)) ||
                        (order.side == Side.SELL && (order.quantity == null || order.quoteBudget != null))
                ) -> {
                Reason.UNSUPPORTED_ORDER_CONDITION
            }

            order.quantity?.value == 0L || order.quoteBudget?.value == 0L -> {
                Reason.INVALID_QUANTITY
            }

            else -> {
                null
            }
        }

    internal fun validOrderIdentifiers(order: OrderAdmissionInput): Boolean =
        validIdentifier(order.marketId.value) &&
            validIdentifier(order.orderId.value) &&
            validIdentifier(order.userId.value, accountPart = true)

    /** UTF-8 변환 전에 잘못된 서로게이트를 거절하고, 길이는 UTF-16 칸 수가 아닌 code point로 센다. */
    internal fun validIdentifier(
        value: String,
        accountPart: Boolean = false,
    ): Boolean {
        if (value.isBlank() || '\u0000' in value || (accountPart && ':' in value)) return false
        var index = 0
        var count = 0
        while (index < value.length) {
            val character = value[index]
            when {
                Character.isHighSurrogate(character) -> {
                    if (index + 1 >= value.length || !Character.isLowSurrogate(value[index + 1])) return false
                    index += 2
                }

                Character.isLowSurrogate(character) -> {
                    return false
                }

                else -> {
                    index++
                }
            }
            if (++count > 64) return false
        }
        return true
    }

    /** 기존 RESERVE와 같은 원본 바이트 계약. market/order의 콜론이나 다국어를 그대로 구분한다. */
    private fun reserveSourceId(order: OrderAdmissionInput): String {
        val marketBytes = order.marketId.value.toByteArray(Charsets.UTF_8)
        val orderBytes = order.orderId.value.toByteArray(Charsets.UTF_8)
        val source = ByteArray(Int.SIZE_BYTES * 2 + marketBytes.size + orderBytes.size)
        writeTradingIdentifierInt(source, 0, marketBytes.size)
        marketBytes.copyInto(source, Int.SIZE_BYTES)
        val orderOffset = Int.SIZE_BYTES + marketBytes.size
        writeTradingIdentifierInt(source, orderOffset, orderBytes.size)
        orderBytes.copyInto(source, orderOffset + Int.SIZE_BYTES)
        val digest = tradingIdentifierSha256(source)
        return "RESERVE:v1:${HexFormat.of().formatHex(digest)}"
    }
}
