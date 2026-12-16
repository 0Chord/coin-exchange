package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.common.MarketId
import com.exchange.core.matching.engine.MatchingEngine
import com.exchange.core.trading.runtime.OrderAdmissionState
import com.exchange.core.trading.runtime.TradingState

internal object TradingStateTestAccess {
    fun admissionOwner(state: TradingState): OrderAdmissionState = read(state, "admission") as OrderAdmissionState

    fun failOnPreparationWrite(
        state: OrderAdmissionState,
        failure: Throwable,
    ) {
        val book = read(state, "book")
        val ledger = read(book, "ledger")
        failOnPut(ledger, "preparations") { throw failure }
    }

    fun failOnOrderWrite(
        state: TradingState,
        failure: Throwable,
    ) {
        val book = read(admissionOwner(state), "book")
        val orders = read(book, "orders")
        failOnPut(orders, "records") { throw failure }
    }

    fun failAfterBalanceWrite(
        state: TradingState,
        fail: () -> Nothing,
    ) {
        val book = read(admissionOwner(state), "book")
        val ledger = read(book, "ledger")
        failOnPut(ledger, "balances", writeFirst = true, fail = fail)
    }

    /** 차단된 상태는 정상 조회가 금지되므로 실제 쓰기 직전과 직후의 값을 직접 비교한다. */
    fun rawValues(
        state: TradingState,
        marketId: MarketId,
    ): List<Any> {
        val book = read(admissionOwner(state), "book")
        val ledger = read(book, "ledger")
        val orders = read(book, "orders")
        val engine = read(state, "engine") as MatchingEngine
        return listOf(
            values(ledger, "balances").toMap(),
            values(orders, "currentReservations").toMap(),
            (read(ledger, "ledgerTransactions") as List<*>).toList(),
            values(state, "completions").toMap(),
            values(orders, "pendingByMarket").mapValues { (_, pending) -> (pending as Collection<*>).toList() },
            engine.restingOrders(marketId),
            engine.lastEngineSequence(marketId),
        )
    }

    private fun field(
        owner: Any,
        name: String,
    ) = owner.javaClass.getDeclaredField(name).apply { isAccessible = true }

    private fun read(
        owner: Any,
        name: String,
    ): Any = checkNotNull(field(owner, name).get(owner))

    @Suppress("UNCHECKED_CAST")
    private fun values(
        owner: Any,
        name: String,
    ): MutableMap<Any, Any> = read(owner, name) as MutableMap<Any, Any>

    private fun failOnPut(
        owner: Any,
        name: String,
        writeFirst: Boolean = false,
        fail: () -> Nothing,
    ) {
        val original = values(owner, name)
        val failing =
            object : MutableMap<Any, Any> by original {
                override fun put(
                    key: Any,
                    value: Any,
                ): Any? {
                    if (writeFirst) original[key] = value
                    fail()
                }
            }
        field(owner, name).set(owner, failing)
    }
}
