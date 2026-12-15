package com.exchange.core.api.order.application

import com.exchange.core.api.ledger.application.port.BalanceNotFoundException
import com.exchange.core.api.ledger.application.port.BalanceStore
import com.exchange.core.api.ledger.application.port.LedgerTransactionStore
import com.exchange.core.api.order.application.port.OrderReservationNotFoundException
import com.exchange.core.api.order.application.port.OrderReservationStore
import com.exchange.core.common.OrderId
import com.exchange.core.fee.LiquidityRole
import com.exchange.core.ledger.balance.InsufficientHoldException
import com.exchange.core.matching.event.TradeExecuted
import com.exchange.core.order.market.MarketDefinition
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.order.settlement.OrderFillSettlementCalculator
import com.exchange.core.order.settlement.OrderFillSettlementPlan
import com.exchange.core.trading.settlement.SettlementLedgerTransactions
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.util.UUID

/**
 * 확정된 한 체결을 maker·taker 예약, 잔고와 원장에 반영한다.
 *
 * Spring Bean을 통해 호출하면 이 변경들은 한 체결의 트랜잭션에 참여하며,
 * 뒤쪽 잔고 지급 실패 시 먼저 저장한 원장과 양쪽 주문의 변경도 함께 롤백된다.
 *
 * 실행 순서와 회계 배경은 저장소 engineering/flow-and-scope-contract.md의
 * ‘정산 순서와 원장 분개’에서 설명한다.
 */
open class TradeSettlementService(
    private val calculator: OrderFillSettlementCalculator,
    private val settlementLedgerTransactions: SettlementLedgerTransactions,
    private val balanceStore: BalanceStore,
    private val reservationStore: OrderReservationStore,
    private val ledgerTransactionStore: LedgerTransactionStore,
) {
    /**
     * 한 체결의 원장 기록과 maker·taker 양쪽 예약 및 잔고 변경을 원자적으로 실행한다.
     *
     * [TradeExecuted.side]는 taker 방향이며 maker 예약은 반대 방향이어야 한다.
     * 양쪽 분개를 합친 자산별 차변·대변 균형을 검증한 뒤 원장과 예약·잔고를 반영한다.
     *
     * 원장의 `sourceEventId`는 마켓 ID와 엔진 순번으로 구성한다. [TradeExecuted]에 발생
     * 시각이 없으므로 `occurredAt`에는 매칭 시각이 아닌 현재 정산 처리 시각을 기록한다.
     *
     * @param market 체결이 발생한 마켓의 자산과 수량 scale 정보
     * @param trade 매칭 엔진이 확정한 maker/taker 주문, 체결 가격과 수량
     * @throws IllegalArgumentException 마켓, 주문 소유자 또는 주문 방향이 체결 정보와 다른 경우
     * @throws OrderReservationNotFoundException maker 또는 taker 주문 예약을 찾을 수 없는 경우
     * @throws BalanceNotFoundException 지급 또는 소비할 잔고가 없는 경우
     * @throws InsufficientHoldException 체결에 소비할 hold가 부족한 경우
     */
    @Transactional
    open fun settle(
        market: MarketDefinition,
        trade: TradeExecuted,
    ) {
        require(market.marketId == trade.marketId) {
            "trade market must match settlement market"
        }

        val makerReservation =
            findReservationForUpdate(
                market = market,
                orderId = trade.makerOrderId,
            )

        val takerReservation =
            findReservationForUpdate(
                market = market,
                orderId = trade.takerOrderId,
            )

        require(makerReservation.userId == trade.makerUserId) {
            "maker reservation owner must match trade maker"
        }

        require(takerReservation.userId == trade.takerUserId) {
            "taker reservation owner must match trade taker"
        }

        require(takerReservation.side == trade.side) {
            "taker reservation side must match trade side"
        }

        require(makerReservation.side != trade.side) {
            "maker and taker reservations must have opposite sides"
        }

        val makerPlan =
            calculator.calculate(
                market = market,
                reservation = makerReservation,
                executionPrice = trade.price,
                filledQuantity = trade.quantity,
                liquidityRole = LiquidityRole.MAKER,
            )

        val takerPlan =
            calculator.calculate(
                market = market,
                reservation = takerReservation,
                executionPrice = trade.price,
                filledQuantity = trade.quantity,
                liquidityRole = LiquidityRole.TAKER,
            )

        val ledgerTransaction =
            settlementLedgerTransactions.create(
                market = market,
                engineSequence = trade.engineSequence,
                makerReservation = makerReservation,
                makerPlan = makerPlan,
                takerReservation = takerReservation,
                takerPlan = takerPlan,
                ledgerTransactionId = UUID.randomUUID().toString(),
                occurredAt = Instant.now(),
            )

        ledgerTransactionStore.append(ledgerTransaction)

        applySettlement(
            reservation = makerReservation,
            plan = makerPlan,
        )

        applySettlement(
            reservation = takerReservation,
            plan = takerPlan,
        )
    }

    /**
     * 갱신 중 다른 체결이나 취소가 같은 예약을 변경하지 못하도록 row lock과 함께
     * 조회한다.
     *
     * @param market 주문 예약을 찾을 마켓
     * @param orderId 잠금 조회할 주문 식별자
     * @return 잠금이 적용된 주문 예약
     * @throws OrderReservationNotFoundException 주문 예약이 존재하지 않는 경우
     */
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

    /**
     * 한 주문의 정산 계획을 주문 예약과 사용자 Balance에 적용한다.
     *
     * BUY의 hold 소비액에는 실제 수수료가 포함되어 있고 SELL의 지급액은 수수료 차감 후
     * 금액이므로 여기서 수수료를 다시 차감하지 않는다.
     *
     * @param reservation 체결 직전 주문 예약
     * @param plan [calculator]가 계산한 주문별 정산 계획
     */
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
