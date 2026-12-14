package com.exchange.core.trading.history.checkpoint

import com.exchange.core.ledger.balance.Balance
import com.exchange.core.matching.engine.MatchingCheckpoint
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.trading.history.AdmissionRecord
import com.exchange.core.trading.history.TradingCompletion
import com.exchange.core.trading.request.TradingBalanceKey

/**
 * 하나의 영속 이력 순번에 대응하는 현재 상태다. 과거 요청 ID와 최초 결과는 이 활성 상태
 * 체크포인트가 아니라 별도로 복원하는 이력 저장소에 속한다.
 */
class TradingCheckpoint(
    balances: List<Balance>,
    usedBalances: List<TradingBalanceKey>,
    admissions: List<AdmissionRecord>,
    reservations: List<OrderReservation>,
    pendingAdmissionSequences: List<Long>,
    completions: List<TradingCompletion>,
    val lastAdmissionSequence: Long,
    val historyOrdinal: Long,
    val matching: MatchingCheckpoint,
) {
    val balances: List<Balance> = immutable(balances)
    val usedBalances: List<TradingBalanceKey> = immutable(usedBalances)
    val admissions: List<AdmissionRecord> = immutable(admissions)
    val reservations: List<OrderReservation> = immutable(reservations)
    val pendingAdmissionSequences: List<Long> = immutable(pendingAdmissionSequences)
    val completions: List<TradingCompletion> = immutable(completions)

    private fun <T> immutable(values: List<T>): List<T> = java.util.List.copyOf(values)
}
