package com.exchange.core.trading.runtime

import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.UserId
import com.exchange.core.fee.TradingFeePolicySnapshot
import com.exchange.core.ledger.balance.Balance
import com.exchange.core.ledger.opening.OpeningBalance
import com.exchange.core.ledger.opening.OpeningBalanceRequestConflictException
import com.exchange.core.ledger.opening.OpeningBalanceResult
import com.exchange.core.ledger.transaction.LedgerTransaction
import com.exchange.core.matching.engine.MatchingCheckpoint
import com.exchange.core.order.market.MarketDefinition
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.trading.admission.OrderAdmissionCalculator
import com.exchange.core.trading.admission.OrderAdmissionInput
import com.exchange.core.trading.history.AdmissionDecision
import com.exchange.core.trading.history.AdmissionRecord
import com.exchange.core.trading.history.BalancePreparationRecord
import com.exchange.core.trading.history.TradingCompletion
import com.exchange.core.trading.history.TradingHistoryBatch
import com.exchange.core.trading.history.TradingHistoryRetention
import com.exchange.core.trading.history.TradingHistoryStore
import com.exchange.core.trading.history.checkpoint.TradingCheckpoint
import com.exchange.core.trading.request.TradingBalanceKey
import com.exchange.core.trading.settlement.OrderSettlementCandidate
import java.time.Instant

/**
 * 한 실행자가 순서대로 호출하는 접수 상태. 여러 마켓이 사용자·자산별 최신 잔고를 공유한다.
 * 저장 매체와 동시 호출은 소유하지 않는다. 공통 거래 소유자가 복구를 조율하며,
 * 반영 중 오류 뒤에는 재전송과 정상 조회도 차단한다.
 */
class OrderAdmissionState(
    initialBalances: List<Balance>,
    private val calculator: OrderAdmissionCalculator,
    historyStore: TradingHistoryStore? = null,
    historyBatchLimit: Int = 1_024,
    onHistoryEvicted: (TradingHistoryBatch) -> Unit = {},
) {
    private val book = AdmissionBook(initialBalances, historyStore, historyBatchLimit, onHistoryEvicted)
    private val history = AdmissionHistory(book)
    private val submission = AdmissionSubmission(book, calculator, history)
    private val settlement = AdmissionSettlement(book)
    private val checkpointValidation = AdmissionCheckpoint(book)

    /** 차단 여부만 진단할 수 있다. 부분 반영 가능성이 있는 잔고를 정상 조회로 내보내지 않는다. */
    val isBlocked: Boolean get() = book.isBlocked

    /** 같은 준비는 최초 결과를 돌려주며, 신규 지급만 주문과 같은 잔고·원장 ID 이력에 반영한다. */
    fun prepareDevelopmentBalance(
        opening: OpeningBalance,
        ledgerTransactionId: String,
        occurredAt: Instant,
    ): OpeningBalanceResult {
        book.checkUsable()
        val previous = book.previousPreparation(opening.preparationId)
        if (previous != null) {
            if (previous.result.opening != opening) {
                throw OpeningBalanceRequestConflictException("같은 준비 ID의 사용자·자산·금액이 다릅니다")
            }
            return previous.result.copy(alreadyPrepared = true)
        }

        history.prepareCapacity()
        val key = TradingBalanceKey(opening.userId, opening.assetId)
        val current = book.unusedOpeningBalance(key, opening)
        require(calculator.validIdentifier(ledgerTransactionId)) { "원장 거래 식별자가 잘못됐습니다" }
        val next = current.credit(opening.amount)
        val transaction = opening.transaction(ledgerTransactionId, occurredAt)
        book.checkUnusedTransaction(transaction)
        val result = OpeningBalanceResult(opening, ledgerTransactionId, occurredAt, alreadyPrepared = false)
        val record = BalancePreparationRecord(result, transaction)

        book.mutate {
            book.recordOpening(key, next, record)
            history.appendOpening(record)
        }
        return result
    }

    /** 차단 여부를 먼저 확인하고 요청 키의 존재만 조회한다. 원본 비교와 결과 판단은 admit에서 수행한다. */
    fun hasRequest(
        userId: UserId,
        requestId: String,
    ): Boolean = book.hasRequest(userId, requestId)

    /**
     * 유효한 사용자·요청 ID의 첫 결과를 보존한다. 같은 원본의 재전송은 현재 서버 문맥을 쓰지 않는다.
     * 입구 식별자 오류·내용 충돌·반영 전 내부 오류는 새 최초 결과로 저장하지 않는다.
     */
    fun admit(
        requestId: String,
        order: OrderAdmissionInput,
        market: MarketDefinition,
        feePolicySnapshot: TradingFeePolicySnapshot,
        ledgerTransactionId: String,
        occurredAt: Instant,
    ): AdmissionDecision = submission.admit(requestId, order, market, feePolicySnapshot, ledgerTransactionId, occurredAt)

    /**
     * 한 소유 호출 안에서 최초 요청을 한 번 조회하고 외부 문맥 검사 뒤에 같은 원본으로 판단한다.
     * 문맥 거절의 null은 요청 이력에 남지 않는다. 문맥 검사에서 상태에 재진입할 수 없으며,
     * 그 결과나 조회한 원본을 외부에 넘겨 다음 호출의 검증을 생략하지 않는다.
     */
    fun admitWithContextCheck(
        requestId: String,
        order: OrderAdmissionInput,
        market: MarketDefinition,
        feePolicySnapshot: TradingFeePolicySnapshot,
        ledgerTransactionId: String,
        occurredAt: Instant,
        checkContext: (knownRequest: Boolean) -> Boolean,
    ): AdmissionDecision? =
        submission.admitWithContextCheck(requestId, order, market, feePolicySnapshot, ledgerTransactionId, occurredAt, checkContext)

    /**
     * 요청 ID 없는 기존 내부 호출의 계약을 유지한다. 이 입구 자체는 최초 요청 결과를 보존하지 않는다.
     * 외부 잔고나 후보를 받지 않고 소유한 최신 잔고로 계산하며, 반영 중 오류는 SQL식 롤백을 보장하지 않는다.
     */
    fun admit(
        order: OrderAdmissionInput,
        market: MarketDefinition,
        feePolicySnapshot: TradingFeePolicySnapshot,
        ledgerTransactionId: String,
        occurredAt: Instant,
    ): AdmissionDecision = submission.admit(order, market, feePolicySnapshot, ledgerTransactionId, occurredAt)

    /** 반환 목록은 내부 자료와 분리되며 이후 접수로 이미 반환한 값이 바뀌지 않는다. */
    fun snapshot(): AdmissionSnapshot = book.snapshot()

    internal fun checkpoint(
        matching: MatchingCheckpoint,
        completions: List<TradingCompletion>,
    ): TradingCheckpoint = book.checkpoint(matching, completions)

    /** 현재 상태의 컬렉션을 바꾸기 전에 모든 검사를 마친다. 호출자는 매칭 관계도 검증한다. */
    internal fun validateCheckpointForRestore(checkpoint: TradingCheckpoint) = checkpointValidation.validate(checkpoint)

    /** 공통 소유자가 전체 체크포인트를 검사한 뒤에만 호출한다. */
    internal fun applyCheckpoint(checkpoint: TradingCheckpoint) = book.applyCheckpoint(checkpoint)

    fun pendingOrders(marketId: MarketId): List<AdmissionRecord> = book.pendingOrders(marketId)

    internal fun accepted(sequence: Long): AdmissionRecord? = book.accepted(sequence)

    internal fun accepted(
        marketId: MarketId,
        orderId: OrderId,
    ): AdmissionRecord = book.accepted(marketId, orderId)

    internal fun firstPending(marketId: MarketId): AdmissionRecord? = book.firstPending(marketId)

    internal fun currentReservation(
        marketId: MarketId,
        orderId: OrderId,
    ): OrderReservation = book.currentReservation(marketId, orderId)

    internal fun currentBalance(
        userId: UserId,
        assetId: AssetId,
    ): Balance = book.currentBalance(userId, assetId)

    internal fun reservations(): List<OrderReservation> = book.reservations()

    internal fun transactions(): List<LedgerTransaction> = book.transactions()

    /** 자금 검증 뒤 정상 입구를 잠가 반영 시점까지 기준 잔고·예약·원장 이력을 보존한다. */
    internal fun prepareSettlement(candidate: OrderSettlementCandidate): PreparedSettlement = settlement.prepare(candidate)

    /** 이 소유자가 발급해 아직 사용하지 않은 검증 결과만 한 번 반영한다. 실패하면 차단을 유지한다. */
    internal fun applySettlement(
        preparation: PreparedSettlement,
        beforeApply: () -> Unit,
    ) = book.applySettlement(preparation, beforeApply)

    internal fun completePending(record: AdmissionRecord) = book.completePending(record)

    internal fun block() = book.block()

    internal fun completion(sequence: Long): TradingCompletion? = book.completion(sequence)

    internal fun completionHistory(): List<TradingCompletion>? = book.completionHistory()

    internal fun retainedAdmission(
        marketId: MarketId,
        orderId: OrderId,
    ): AdmissionRecord? = book.retainedAdmission(marketId, orderId)

    internal fun recordCompletion(completion: TradingCompletion) = history.recordCompletion(completion)

    internal fun prepareHistoryCapacity() = history.prepareCapacity()

    /** 추가 명령이 오지 않아도 영속 저장을 명시적으로 기다리는 장벽이다. */
    fun flushHistory() = history.flush()

    fun historyRetention(): TradingHistoryRetention = book.historyRetention()
}
