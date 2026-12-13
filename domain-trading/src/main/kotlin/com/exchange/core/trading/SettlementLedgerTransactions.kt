package com.exchange.core.trading

import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.ledger.account.LedgerAccounts
import com.exchange.core.ledger.transaction.LedgerPosting
import com.exchange.core.ledger.transaction.LedgerPostingSide
import com.exchange.core.ledger.transaction.LedgerTransaction
import com.exchange.core.ledger.transaction.LedgerTransactionType
import com.exchange.core.order.market.MarketDefinition
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.order.settlement.OrderFillSettlementPlan
import java.time.Instant

/** Already-proved immutable plans from the optional comparison follower. */
class ProvedSingleFillLedger internal constructor(
    private val calculator: SettlementLedgerTransactions,
    private val market: MarketDefinition,
    private val trade: SettlementExecution,
    private val maker: OrderReservation,
    private val makerPlan: OrderFillSettlementPlan,
    private val taker: OrderReservation,
    private val takerPlan: OrderFillSettlementPlan,
) {
    fun materialize(): LedgerTransaction =
        calculator.create(market, trade.engineSequence, maker, makerPlan, taker, takerPlan, trade.ledgerTransactionId, trade.occurredAt)
}

/** 한 체결의 양쪽 정산 계획을 원장으로 바꾼다. 저장이나 잔고 변경은 하지 않는다. */
class SettlementLedgerTransactions(
    reusePostingLists: Boolean = false,
) {
    private val repeatedPostings = if (reusePostingLists) arrayOfNulls<PostingEntry>(128) else null

    /**
     * maker 다음 taker 순서로 분개를 만들고 자산별 균형을 검증한다.
     * ID·시각은 호출자가 공급하며, 가격차와 미사용 수수료 반환도 이 SETTLEMENT에 포함한다.
     */
    fun create(
        market: MarketDefinition,
        engineSequence: Long,
        makerReservation: OrderReservation,
        makerPlan: OrderFillSettlementPlan,
        takerReservation: OrderReservation,
        takerPlan: OrderFillSettlementPlan,
        ledgerTransactionId: String,
        occurredAt: Instant,
    ): LedgerTransaction {
        validateInputs(market, engineSequence, makerReservation, takerReservation, ledgerTransactionId)

        val cache = repeatedPostings
        val slot =
            if (cache == null) {
                0
            } else {
                (31 * makerReservation.userId.hashCode() + takerReservation.userId.hashCode()) and (cache.size - 1)
            }
        val repeated =
            cache?.get(slot)?.takeIf {
                it.maker.matches(makerReservation, makerPlan) && it.taker.matches(takerReservation, takerPlan)
            }
        val postings =
            repeated?.postings ?: ArrayList<LedgerPosting>(10).apply {
                appendPostings(this, makerReservation, makerPlan)
                appendPostings(this, takerReservation, takerPlan)
            }

        val transaction =
            LedgerTransaction(
                ledgerTransactionId = ledgerTransactionId,
                sourceEventId = "MATCHING:${market.marketId.value}:$engineSequence",
                transactionType = LedgerTransactionType.SETTLEMENT,
                occurredAt = occurredAt,
                postings = postings,
            )
        if (cache != null && repeated == null) {
            val maker = PostingInputs(makerReservation, makerPlan)
            val taker = PostingInputs(takerReservation, takerPlan)
            if (maker.hasBoundedText() && taker.hasBoundedText()) {
                cache[slot] = PostingEntry(maker, taker, transaction.postings)
            }
        }
        return transaction
    }

    private class PostingEntry(
        val maker: PostingInputs,
        val taker: PostingInputs,
        val postings: List<LedgerPosting>,
    )

    // These are all inputs of appendPostings, after both settlement plans have already been calculated.
    private class PostingInputs(
        reservation: OrderReservation,
        plan: OrderFillSettlementPlan,
    ) {
        private val userId = reservation.userId
        private val holdAsset = reservation.assetId
        private val creditAsset = plan.creditAssetId
        private val feeAsset = plan.feeAssetId
        private val consumed = plan.holdAmountToConsume
        private val released = plan.holdAmountToRelease
        private val credit = plan.creditAmount
        private val fee = plan.actualFeeAmount

        fun matches(
            reservation: OrderReservation,
            plan: OrderFillSettlementPlan,
        ): Boolean =
            userId == reservation.userId && holdAsset == reservation.assetId &&
                creditAsset == plan.creditAssetId && feeAsset == plan.feeAssetId &&
                consumed == plan.holdAmountToConsume && released == plan.holdAmountToRelease &&
                credit == plan.creditAmount && fee == plan.actualFeeAmount

        fun hasBoundedText(): Boolean =
            userId.value.length <= MAX_TRADING_TEXT_BYTES && holdAsset.value.length <= MAX_TRADING_TEXT_BYTES &&
                creditAsset.value.length <= MAX_TRADING_TEXT_BYTES && feeAsset.value.length <= MAX_TRADING_TEXT_BYTES
    }

    /** 원장이 필요한 경로와 같은 분개 순서에서 두 자산의 균형과 수수료를 검증한다. */
    internal fun proveSingleFillFee(
        market: MarketDefinition,
        engineSequence: Long,
        makerReservation: OrderReservation,
        makerPlan: OrderFillSettlementPlan,
        takerReservation: OrderReservation,
        takerPlan: OrderFillSettlementPlan,
        ledgerTransactionId: String,
    ): Long? {
        validateInputs(market, engineSequence, makerReservation, takerReservation, ledgerTransactionId)
        if (makerPlan.feeAssetId != market.quoteAssetId || takerPlan.feeAssetId != market.quoteAssetId) return null
        var baseDelta = 0L
        var quoteDelta = 0L
        var postedFee = 0L
        var hasPosting = false
        return try {
            for (index in 0..1) {
                val reservation = if (index == 0) makerReservation else takerReservation
                val plan = if (index == 0) makerPlan else takerPlan
                visitPostings(reservation, plan) { account, asset, side, amount ->
                    val delta = if (side == LedgerPostingSide.DEBIT) amount.value else -amount.value
                    when (asset) {
                        market.baseAssetId -> baseDelta = Math.addExact(baseDelta, delta)
                        market.quoteAssetId -> quoteDelta = Math.addExact(quoteDelta, delta)
                        else -> return null
                    }
                    if (account == Account.FEE_REVENUE) {
                        if (asset != market.quoteAssetId || side != LedgerPostingSide.CREDIT) return null
                        postedFee = Math.addExact(postedFee, amount.value)
                    }
                    hasPosting = true
                }
            }
            val plannedFee = Math.addExact(makerPlan.actualFeeAmount.value, takerPlan.actualFeeAmount.value)
            postedFee.takeIf { hasPosting && baseDelta == 0L && quoteDelta == 0L && it == plannedFee }
        } catch (_: ArithmeticException) {
            // 긴 합계나 예상 밖 자산은 기존 원장 검증과 오류 경계를 사용한다.
            null
        }
    }

    private fun validateInputs(
        market: MarketDefinition,
        engineSequence: Long,
        makerReservation: OrderReservation,
        takerReservation: OrderReservation,
        ledgerTransactionId: String,
    ) {
        require(ledgerTransactionId.isNotBlank()) { "settlement ledger transaction ID must not be blank" }
        require(engineSequence > 0) { "settlement engine sequence must be positive" }
        require(makerReservation.marketId == market.marketId && takerReservation.marketId == market.marketId) {
            "settlement reservations must belong to the market"
        }
        require(makerReservation.side != takerReservation.side) { "settlement reservations must have opposite sides" }
    }

    private enum class Account { HOLD, AVAILABLE, FEE_REVENUE }

    private fun appendPostings(
        postings: MutableList<LedgerPosting>,
        reservation: OrderReservation,
        plan: OrderFillSettlementPlan,
    ) {
        val user = reservation.userId
        val holdAccount = LedgerAccounts.hold(user, reservation.assetId)
        visitPostings(reservation, plan) { account, asset, side, amount ->
            val accountId =
                when (account) {
                    Account.HOLD -> holdAccount
                    Account.AVAILABLE -> LedgerAccounts.available(user, asset)
                    Account.FEE_REVENUE -> LedgerAccounts.feeRevenue(asset)
                }
            postings.add(LedgerPosting(accountId, asset, side, amount))
        }
    }

    /** 금액 0은 제외하며 외부에 보이는 분개 순서를 유지한다. */
    private inline fun visitPostings(
        reservation: OrderReservation,
        plan: OrderFillSettlementPlan,
        emit: (Account, AssetId, LedgerPostingSide, Amount) -> Unit,
    ) {
        if (!plan.holdAmountToConsume.isZero()) {
            emit(Account.HOLD, reservation.assetId, LedgerPostingSide.DEBIT, plan.holdAmountToConsume)
        }
        if (!plan.holdAmountToRelease.isZero()) {
            emit(Account.HOLD, reservation.assetId, LedgerPostingSide.DEBIT, plan.holdAmountToRelease)
            emit(Account.AVAILABLE, reservation.assetId, LedgerPostingSide.CREDIT, plan.holdAmountToRelease)
        }
        if (!plan.creditAmount.isZero()) {
            emit(Account.AVAILABLE, plan.creditAssetId, LedgerPostingSide.CREDIT, plan.creditAmount)
        }
        if (!plan.actualFeeAmount.isZero()) {
            emit(Account.FEE_REVENUE, plan.feeAssetId, LedgerPostingSide.CREDIT, plan.actualFeeAmount)
        }
    }
}
