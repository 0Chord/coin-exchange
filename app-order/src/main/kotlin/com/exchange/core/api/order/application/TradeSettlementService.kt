package com.exchange.core.api.order.application

import com.exchange.core.api.ledger.application.port.BalanceStore
import com.exchange.core.api.ledger.application.port.LedgerTransactionStore
import com.exchange.core.api.order.application.port.OrderReservationNotFoundException
import com.exchange.core.api.order.application.port.OrderReservationStore
import com.exchange.core.common.OrderId
import com.exchange.core.fee.LiquidityRole
import com.exchange.core.matching.event.TradeExecuted
import com.exchange.core.order.market.MarketDefinition
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.order.settlement.OrderFillSettlementCalculator
import com.exchange.core.order.settlement.OrderFillSettlementPlan
import com.exchange.core.trading.settlement.SettlementLedgerTransactions
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.util.UUID

/** 한 체결의 원장과 양쪽 예약, 잔고를 한 트랜잭션에 반영한다. */
open class TradeSettlementService(
    private val calculator: OrderFillSettlementCalculator,
    private val settlementLedgerTransactions: SettlementLedgerTransactions,
    private val balanceStore: BalanceStore,
    private val reservationStore: OrderReservationStore,
    private val ledgerTransactionStore: LedgerTransactionStore,
) {
    /**
     * 행 잠금은 maker, taker 순으로 획득한다. 체결에 시각이 없어서 분개에는 정산 시각을 사용한다.
     * 원장 저장에 성공해도 잔고 반영이 실패하면 두 주문의 변경과 분개를 모두 롤백한다.
     */
    @Transactional
    open fun settle(
        market: MarketDefinition,
        trade: TradeExecuted,
    ) {
        require(market.marketId == trade.marketId) {
            "trade market must match settlement market"
        }
        val maker = findReservationForUpdate(market, trade.makerOrderId)
        val taker = findReservationForUpdate(market, trade.takerOrderId)
        validateParticipants(trade, maker, taker)

        val makerPlan = planFor(market, trade, maker, LiquidityRole.MAKER)
        val takerPlan = planFor(market, trade, taker, LiquidityRole.TAKER)
        val ledgerTransaction =
            settlementLedgerTransactions.create(
                market = market,
                engineSequence = trade.engineSequence,
                makerReservation = maker,
                makerPlan = makerPlan,
                takerReservation = taker,
                takerPlan = takerPlan,
                ledgerTransactionId = UUID.randomUUID().toString(),
                occurredAt = Instant.now(),
            )

        ledgerTransactionStore.append(ledgerTransaction)
        applySettlement(maker, makerPlan)
        applySettlement(taker, takerPlan)
    }

    private fun validateParticipants(
        trade: TradeExecuted,
        maker: OrderReservation,
        taker: OrderReservation,
    ) {
        require(maker.userId == trade.makerUserId) {
            "maker reservation owner must match trade maker"
        }
        require(taker.userId == trade.takerUserId) {
            "taker reservation owner must match trade taker"
        }
        require(taker.side == trade.side) {
            "taker reservation side must match trade side"
        }
        require(maker.side != trade.side) {
            "maker and taker reservations must have opposite sides"
        }
    }

    private fun planFor(
        market: MarketDefinition,
        trade: TradeExecuted,
        reservation: OrderReservation,
        role: LiquidityRole,
    ): OrderFillSettlementPlan =
        calculator.calculate(
            market = market,
            reservation = reservation,
            executionPrice = trade.price,
            filledQuantity = trade.quantity,
            liquidityRole = role,
        )

    private fun findReservationForUpdate(
        market: MarketDefinition,
        orderId: OrderId,
    ): OrderReservation =
        reservationStore.findForUpdate(
            marketId = market.marketId,
            orderId = orderId,
        ) ?: throw OrderReservationNotFoundException(
            marketId = market.marketId,
            orderId = orderId,
        )

    /** 매수 시 소비할 금액과 매도 시 지급할 금액에는 이미 수수료가 반영돼 있다. */
    private fun applySettlement(
        reservation: OrderReservation,
        plan: OrderFillSettlementPlan,
    ) {
        reservationStore.update(plan.updatedReservation)

        balanceStore.consumeHold(
            userId = reservation.userId,
            assetId = reservation.assetId,
            amount = plan.holdAmountToConsume,
        )

        if (!plan.holdAmountToRelease.isZero()) {
            balanceStore.release(
                userId = reservation.userId,
                assetId = reservation.assetId,
                amount = plan.holdAmountToRelease,
            )
        }

        balanceStore.credit(
            userId = reservation.userId,
            assetId = plan.creditAssetId,
            amount = plan.creditAmount,
        )
    }
}
