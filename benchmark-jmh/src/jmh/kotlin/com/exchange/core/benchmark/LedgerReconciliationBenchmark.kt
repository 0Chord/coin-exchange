package com.exchange.core.benchmark

import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.common.UserId
import com.exchange.core.ledger.balance.Balance
import com.exchange.core.ledger.opening.OpeningBalance
import com.exchange.core.ledger.reconciliation.LedgerReconciliation
import com.exchange.core.ledger.reconciliation.LedgerReconciliationReport
import com.exchange.core.ledger.reconciliation.LedgerReconciliationScope
import com.exchange.core.ledger.reconciliation.LedgerReconciliationSnapshot
import com.exchange.core.ledger.reconciliation.ReconciliationStatus
import com.exchange.core.ledger.reconciliation.ReservationHold
import com.exchange.core.ledger.transaction.LedgerPosting
import com.exchange.core.ledger.transaction.LedgerPostingSide
import com.exchange.core.ledger.transaction.LedgerTransaction
import com.exchange.core.ledger.transaction.LedgerTransactionType
import org.openjdk.jmh.annotations.Benchmark
import org.openjdk.jmh.annotations.BenchmarkMode
import org.openjdk.jmh.annotations.Mode
import org.openjdk.jmh.annotations.OutputTimeUnit
import org.openjdk.jmh.annotations.Param
import org.openjdk.jmh.annotations.Scope
import org.openjdk.jmh.annotations.Setup
import org.openjdk.jmh.annotations.State
import java.time.Instant
import java.util.concurrent.TimeUnit

/** 계정마다 예약 8건 중 6건이 활성인 고정 스냅샷을 대사한다. */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
open class LedgerReconciliationBenchmark {
    @Param("32", "1024")
    var accounts = 0

    private val asset = AssetId("KRW")
    private val scope = LedgerReconciliationScope(MarketId("BTC-KRW"), AssetId("BTC"), asset)
    private val reconciliation = LedgerReconciliation()
    private lateinit var snapshot: LedgerReconciliationSnapshot

    @Setup
    fun prepare() {
        val balances = mutableListOf<Balance>()
        val transactions = mutableListOf<LedgerTransaction>()
        val reservations = mutableListOf<ReservationHold>()
        repeat(accounts) { index ->
            val user = UserId("user-$index")
            val opening = OpeningBalance("seed-$index", user, asset, Amount(1000))
            transactions += opening.transaction("open-$index", Instant.EPOCH)
            balances += Balance(user, asset, Amount(700), Amount(300))
            repeat(6) { number ->
                val order = "order-$index-$number"
                transactions +=
                    LedgerTransaction(
                        order,
                        "RESERVE:$order",
                        LedgerTransactionType.RESERVE,
                        Instant.EPOCH,
                        listOf(
                            LedgerPosting(opening.availableAccount, asset, LedgerPostingSide.DEBIT, Amount(50)),
                            LedgerPosting(opening.holdAccount, asset, LedgerPostingSide.CREDIT, Amount(50)),
                        ),
                    )
                reservations += ReservationHold(scope.marketId.value, order, user, asset, "ACTIVE", 50)
            }
            reservations += ReservationHold(scope.marketId.value, "done-$index", user, asset, "SETTLED", 0)
            reservations += ReservationHold(scope.marketId.value, "cancel-$index", user, asset, "RELEASED", 0)
        }
        snapshot = LedgerReconciliationSnapshot(transactions, balances, reservations)
        val report = compare()
        check(report.status == ReconciliationStatus.MATCHED && report.accounts.size == accounts)
    }

    @Benchmark
    open fun compare(): LedgerReconciliationReport = reconciliation.compare(scope, snapshot)
}
