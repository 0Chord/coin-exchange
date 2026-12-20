package com.exchange.core.trading

import com.exchange.core.ledger.balance.Balance
import com.exchange.core.trading.runtime.AdmissionBook
import com.exchange.core.trading.runtime.AdmissionHistoryBuffer
import com.exchange.core.trading.runtime.AdmissionLedger
import com.exchange.core.trading.runtime.AdmissionOrderIndex
import com.exchange.core.trading.runtime.OrderAdmissionState
import com.exchange.core.trading.runtime.TradingState

internal fun admissionBook(state: TradingState): AdmissionBook =
    admissionBook(TradingStateFailureTestSupport.read(state, "admission") as OrderAdmissionState)

internal fun admissionBook(state: OrderAdmissionState): AdmissionBook = TradingStateFailureTestSupport.read(state, "book") as AdmissionBook

internal fun admissionLedger(book: AdmissionBook) = TradingStateFailureTestSupport.read(book, "ledger") as AdmissionLedger

internal fun setLastAdmissionSequence(
    state: OrderAdmissionState,
    sequence: Long,
) = TradingStateFailureTestSupport.write(admissionBook(state), "lastSequence", sequence)

internal fun admissionLedgerField(name: String) = AdmissionLedger::class.java.getDeclaredField(name).apply { isAccessible = true }

internal fun installedBalances(book: AdmissionBook): Collection<Balance> = admissionLedger(book).balances()

internal fun admissionOrders(book: AdmissionBook) = TradingStateFailureTestSupport.read(book, "orders") as AdmissionOrderIndex

internal fun failOnAdmissionWrite(
    state: OrderAdmissionState,
    target: String,
    afterWrite: Boolean,
    failure: Throwable,
) {
    val book = admissionBook(state)
    val owner =
        when (target) {
            "records" -> admissionOrders(book)
            "requestRecords" -> book
            else -> admissionLedger(book)
        }
    val field = TradingStateFailureTestSupport.field(owner, target)
    if (target == "transactionIds" || target == "sourceEventIds") {
        @Suppress("UNCHECKED_CAST")
        val original = field.get(owner) as MutableSet<String>
        val failing =
            object : MutableSet<String> by original {
                override fun add(element: String): Boolean {
                    if (afterWrite) original.add(element)
                    throw failure
                }
            }
        field.set(owner, failing)
    } else {
        @Suppress("UNCHECKED_CAST")
        val original = field.get(owner) as MutableMap<Any, Any>
        val failing =
            object : MutableMap<Any, Any> by original {
                override fun put(
                    key: Any,
                    value: Any,
                ): Any? {
                    if (afterWrite) original[key] = value
                    throw failure
                }
            }
        field.set(owner, failing)
    }
}

internal fun usedAdmissionIds(
    state: OrderAdmissionState,
    name: String,
): Set<String> {
    @Suppress("UNCHECKED_CAST")
    return (admissionLedgerField(name).get(admissionLedger(admissionBook(state))) as Set<String>).toSet()
}

internal fun admissionHistoryBuffer(book: AdmissionBook) = TradingStateFailureTestSupport.read(book, "history") as AdmissionHistoryBuffer
