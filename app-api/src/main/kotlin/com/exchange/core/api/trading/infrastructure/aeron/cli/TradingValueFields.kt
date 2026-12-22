package com.exchange.core.api.trading.infrastructure.aeron.cli

import com.exchange.core.api.market.application.model.MarketRegistry
import com.exchange.core.fee.TradingFeePolicySnapshot
import com.exchange.core.ledger.balance.Balance
import com.exchange.core.ledger.transaction.LedgerTransaction
import com.exchange.core.market.MarketDefinition
import com.exchange.core.order.OrderAdmissionInput
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.trading.admission.OrderAdmissionResult
import java.time.Instant

internal object TradingValueFields {
    /** 고정 호가만 쓰면 기존 READY 형식을 유지한다. 혼합 구성은 같은 자산을 쓰는 마켓의 자릿수까지 복원해야 한다. */
    fun markets(markets: MarketRegistry): List<Map<String, Any?>> {
        val contexts = markets.all()
        val includeOrderSettings = contexts.any { it.market.rules.initial != null }
        return contexts.map { context ->
            marketFields(context.market, context.quoteAssetScale, includeOrderSettings) +
                ("feePolicy" to feePolicy(context.feePolicySnapshot))
        }
    }

    fun order(order: OrderAdmissionInput): Map<String, Any?> {
        val fields =
            mutableMapOf<String, Any?>(
                "marketId" to order.marketId.value,
                "orderId" to order.orderId.value,
                "userId" to order.userId.value,
                "side" to order.side.name,
                "orderType" to order.orderType.name,
                "timeInForce" to order.timeInForce.name,
                "price" to order.price?.value,
                "quantity" to order.quantity?.value,
            )
        val quoteBudget = order.quoteBudget
        if (quoteBudget != null) {
            fields["quoteBudget"] = quoteBudget.value
        }
        return fields
    }

    fun market(market: MarketDefinition): Map<String, Any?> =
        marketFields(market, market.rules.initial?.scale, includeOrderSettings = market.rules.initial != null)

    private fun marketFields(
        market: MarketDefinition,
        quoteAssetScale: Int?,
        includeOrderSettings: Boolean,
    ): Map<String, Any?> =
        buildMap {
            put("marketId", market.marketId.value)
            put("baseAssetId", market.baseAssetId.value)
            put("quoteAssetId", market.quoteAssetId.value)
            put("baseQuantityScale", market.baseAssetScale)
            put("priceTick", market.priceTick)
            put("quantityStep", market.quantityStep)
            if (includeOrderSettings) {
                val rules = market.rules
                if (rules.isConfigured) {
                    put(
                        "orderRules",
                        mapOf(
                            "minimumAmount" to rules.minimumAmount,
                            "maximumAmount" to rules.maximumAmount,
                            "bands" to rules.bands.map { mapOf("fromInclusive" to it.fromInclusive, "tick" to it.tick) },
                        ),
                    )
                }
                quoteAssetScale?.let { put("quoteAssetScale", it) }
                market.marketOrderProtectionBps?.let { put("marketOrderProtectionBps", it) }
            }
        }

    fun feePolicy(policy: TradingFeePolicySnapshot): Map<String, Any?> =
        mapOf(
            "productType" to policy.productType.name,
            "feeTier" to policy.feeTier.name,
            "scheduleVersion" to policy.scheduleVersion,
            "makerPartsPerMillion" to policy.feeRates.makerFeeRate.partsPerMillion,
            "takerPartsPerMillion" to policy.feeRates.takerFeeRate.partsPerMillion,
        )

    fun balance(balance: Balance): Map<String, Any?> =
        mapOf(
            "userId" to balance.userId.value,
            "assetId" to balance.assetId.value,
            "available" to balance.available.value,
            "hold" to balance.hold.value,
        )

    fun reservation(reservation: OrderReservation): Map<String, Any?> =
        mapOf(
            "marketId" to reservation.marketId.value,
            "orderId" to reservation.orderId.value,
            "userId" to reservation.userId.value,
            "side" to reservation.side.name,
            "assetId" to reservation.assetId.value,
            "limitPrice" to reservation.limitPrice?.value,
            "initialQuantity" to reservation.initialQuantity?.value,
            "remainingQuantity" to reservation.remainingQuantity?.value,
            "reservedAmount" to reservation.reservedAmount.value,
            "remainingAmount" to reservation.remainingAmount.value,
            "feePolicy" to feePolicy(reservation.feePolicySnapshot),
            "initialFeeReserveAmount" to reservation.initialFeeReserveAmount.value,
            "remainingFeeReserveAmount" to reservation.remainingFeeReserveAmount.value,
            "status" to reservation.status.name,
            "feeRemainder" to reservation.feeRemainder.numerator,
            "releasedAmount" to reservation.releasedAmount?.value,
        )

    fun insufficientBalance(balance: OrderAdmissionResult.InsufficientBalance): Map<String, Any?> =
        mapOf(
            "assetId" to balance.assetId.value,
            "available" to balance.available.value,
            "required" to balance.required.value,
            "shortfall" to balance.shortfall.value,
        )

    fun transaction(transaction: LedgerTransaction): Map<String, Any?> =
        mapOf(
            "transactionId" to transaction.ledgerTransactionId,
            "sourceEventId" to transaction.sourceEventId,
            "kind" to transaction.transactionType.name,
            "postings" to
                transaction.postings.map { posting ->
                    mapOf(
                        "accountId" to posting.accountId,
                        "assetId" to posting.assetId.value,
                        "side" to posting.side.name,
                        "amount" to posting.amount.value,
                    )
                },
        ) + instant(transaction.occurredAt)

    fun instant(instant: Instant): Map<String, Any?> =
        mapOf(
            "occurredAt" to instant.toString(),
            "occurredAtEpochSecond" to instant.epochSecond,
            "occurredAtNano" to instant.nano,
        )
}
