package com.exchange.core.trading.funding

import com.exchange.core.ledger.account.LedgerAccounts
import com.exchange.core.ledger.transaction.LedgerPosting
import com.exchange.core.ledger.transaction.LedgerPostingSide
import com.exchange.core.ledger.transaction.LedgerTransaction
import com.exchange.core.ledger.transaction.LedgerTransactionType
import com.exchange.core.matching.event.LimitFokTerminated
import com.exchange.core.matching.event.LimitIocTerminated
import com.exchange.core.matching.event.LimitOrderTerminated
import com.exchange.core.matching.event.MarketOrderTerminated
import com.exchange.core.matching.event.OrderCancelled
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.trading.protocol.result.MatchingNotExecutedReason
import com.exchange.core.trading.protocol.result.MatchingOutcome
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.request.TradingIdentifiers
import java.time.Instant

/** 종료 뒤 예약 반환을 체결 정산과 구별되는 원장 거래로 기록한다. */
internal fun fundsResultReleaseTransaction(
    result: MatchingResultEnvelope,
    reservation: OrderReservation,
    appliedAt: Instant,
): LedgerTransaction {
    val lastEvent = result.events.lastOrNull()
    require(
        (result.outcome == MatchingOutcome.NOT_EXECUTED && lastEvent == null) ||
            (
                (result.outcome == MatchingOutcome.CANCELLED || result.outcome == MatchingOutcome.EXPIRED) &&
                    result.events.singleOrNull() is OrderCancelled
            ) ||
            (result.outcome == MatchingOutcome.MATCHED && (lastEvent is MarketOrderTerminated || lastEvent is LimitOrderTerminated)),
    )
    val settlementId = TradingIdentifiers.settlement(result.stream.fundsLineage, result.input.context.ordinal, result.resultSequence)
    val (id, source) =
        when {
            result.outcome == MatchingOutcome.EXPIRED || result.reason == MatchingNotExecutedReason.EXPIRED -> {
                "F8" + settlementId.substring(2) to "ORDER_EXPIRED"
            }

            lastEvent is LimitFokTerminated -> {
                "F7" + settlementId.substring(2) to "LIMIT_FOK_TERMINATED"
            }

            lastEvent is LimitIocTerminated -> {
                "F6" + settlementId.substring(2) to "LIMIT_IOC_TERMINATED"
            }

            lastEvent is MarketOrderTerminated -> {
                "F5" + settlementId.substring(2) to "MARKET_ORDER_TERMINATED"
            }

            lastEvent is OrderCancelled -> {
                "F4" + checkNotNull(result.input.cancel).cancelId.substring(2) to "ORDER_CANCELLED"
            }

            else -> {
                "F3" + settlementId.substring(2) to "MATCHING_NOT_EXECUTED"
            }
        }
    return LedgerTransaction(
        id,
        "$source:$id",
        LedgerTransactionType.RELEASE,
        appliedAt,
        listOf(
            LedgerPosting(
                LedgerAccounts.hold(reservation.userId, reservation.assetId),
                reservation.assetId,
                LedgerPostingSide.DEBIT,
                reservation.remainingAmount,
            ),
            LedgerPosting(
                LedgerAccounts.available(reservation.userId, reservation.assetId),
                reservation.assetId,
                LedgerPostingSide.CREDIT,
                reservation.remainingAmount,
            ),
        ),
    )
}
