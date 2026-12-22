package com.exchange.core.benchmark

import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.ledger.transaction.LedgerPosting
import com.exchange.core.ledger.transaction.LedgerPostingSide
import com.exchange.core.ledger.transaction.LedgerTransaction
import com.exchange.core.ledger.transaction.LedgerTransactionType
import org.openjdk.jmh.annotations.Benchmark
import org.openjdk.jmh.annotations.BenchmarkMode
import org.openjdk.jmh.annotations.Mode
import org.openjdk.jmh.annotations.OutputTimeUnit
import org.openjdk.jmh.annotations.Scope
import org.openjdk.jmh.annotations.State
import java.time.Instant
import java.util.concurrent.TimeUnit

/** 같은 분개 두 줄이 캐시에 적중할 때의 복사와 자산별 검증 비용을 측정한다. */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
open class LedgerTransactionBenchmark {
    private val postings =
        listOf(
            LedgerPosting("USER:buyer:KRW:AVAILABLE", AssetId("KRW"), LedgerPostingSide.DEBIT, Amount(300)),
            LedgerPosting("USER:buyer:KRW:HOLD", AssetId("KRW"), LedgerPostingSide.CREDIT, Amount(300)),
        )

    @Benchmark
    open fun reserve(): LedgerTransaction = LedgerTransaction("id", "reserve", LedgerTransactionType.RESERVE, Instant.EPOCH, postings)
}
