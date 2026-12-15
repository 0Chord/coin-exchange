package com.exchange.core.trading

import com.exchange.core.ledger.balance.Balance
import com.exchange.core.trading.runtime.AdmissionBook
import com.exchange.core.trading.runtime.OrderAdmissionState
import com.exchange.core.trading.runtime.TradingState

internal fun admissionBook(state: TradingState): AdmissionBook =
    admissionBook(TradingStateFailureTestSupport.read(state, "admission") as OrderAdmissionState)

internal fun admissionBook(state: OrderAdmissionState): AdmissionBook = TradingStateFailureTestSupport.read(state, "book") as AdmissionBook

internal fun admissionField(name: String) = AdmissionBook::class.java.getDeclaredField(name).apply { isAccessible = true }

@Suppress("UNCHECKED_CAST")
internal fun installedBalances(book: AdmissionBook): Collection<Balance> = (admissionField("balances").get(book) as Map<*, Balance>).values
