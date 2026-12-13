package com.exchange.core.ledger.reconciliation

import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.common.UserId
import com.exchange.core.ledger.balance.Balance
import com.exchange.core.ledger.opening.OpeningBalance
import com.exchange.core.ledger.transaction.LedgerPosting
import com.exchange.core.ledger.transaction.LedgerPostingSide
import com.exchange.core.ledger.transaction.LedgerTransaction
import com.exchange.core.ledger.transaction.LedgerTransactionType
import java.math.BigInteger
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LedgerReconciliationTest {
    private val buyer = UserId("buyer")
    private val krw = AssetId("KRW")
    private val scope = LedgerReconciliationScope(MarketId("BTC-KRW"), AssetId("BTC"), krw)

    @Test
    fun `복구 잔고는 원장 순서와 무관하며 사용 후 영이 된 계정도 남긴다`() {
        val calculator = LedgerReconciliation()
        assertEquals(emptyList(), calculator.reconstructBalances(emptySequence()))
        val reserved = reservedSnapshot(700)
        assertEquals(reserved.balances, calculator.reconstructBalances(reserved.transactions.reversed().asSequence()))
        val opening = OpeningBalance("zero", buyer, krw, Amount(100)).transaction("opening-zero", Instant.EPOCH)
        assertEquals(
            listOf(Balance(buyer, krw, Amount.ZERO, Amount.ZERO)),
            calculator.reconstructBalances(sequenceOf(reverse(opening), opening)),
        )
    }

    @Test
    fun `복구 합산의 중간값이 Long을 넘어도 최종 잔고를 정확히 재구성한다`() {
        val first = OpeningBalance("one", buyer, krw, Amount(Long.MAX_VALUE)).transaction("one", Instant.EPOCH)
        val second = OpeningBalance("two", buyer, krw, Amount(Long.MAX_VALUE)).transaction("two", Instant.EPOCH)
        val reversed = reverse(first)
        val calculator = LedgerReconciliation()
        for (history in listOf(listOf(first, second, reversed), listOf(reversed, second, first), listOf(second, reversed, first))) {
            assertEquals(
                listOf(Balance(buyer, krw, Amount(Long.MAX_VALUE), Amount.ZERO)),
                calculator.reconstructBalances(history.asSequence()),
            )
        }
    }

    @Test
    fun `예약으로 가용액과 보류액이 서로 반대 방향으로 Long을 넘어도 역분개로 복원한다`() {
        val ledger = LedgerReconciliation()
        val reserve = reservedSnapshot(700).transactions.last()
        val postings = reserve.postings.map { it.copy(amount = Amount(Long.MAX_VALUE)) }
        val first = LedgerTransaction("first", "first", LedgerTransactionType.RESERVE, Instant.EPOCH, postings)
        val second = LedgerTransaction("second", "second", LedgerTransactionType.RESERVE, Instant.EPOCH, postings)
        val zero = Balance(buyer, krw, Amount.ZERO, Amount.ZERO)
        val report = ledger.compare(scope, sequenceOf(first, second), listOf(zero), emptyList())
        val total = BigInteger.valueOf(Long.MAX_VALUE) * BigInteger.TWO

        assertEquals(-total, report.accounts.single().ledgerAvailable)
        assertEquals(total, report.accounts.single().ledgerHold)
        assertEquals(listOf(zero), ledger.reconstructBalances(sequenceOf(first, second, reverse(first), reverse(second))))
    }

    @Test
    fun `이미 읽은 계정도 분개 자산이 달라지면 범위 밖의 손상까지 거래별로 보고한다`() {
        val ledger = LedgerReconciliation()
        val opening = OpeningBalance("valid", buyer, krw, Amount(5)).transaction("valid", Instant.EPOCH)
        val invalid =
            listOf(scope.baseAssetId, AssetId("USDT")).map { asset ->
                LedgerTransaction(
                    asset.value,
                    asset.value,
                    LedgerTransactionType.OPENING,
                    Instant.EPOCH,
                    listOf(
                        LedgerPosting("SYSTEM:${asset.value}:DEVELOPMENT_FUNDING", asset, LedgerPostingSide.DEBIT, Amount(5)),
                        opening.postings.last().copy(assetId = asset),
                    ),
                )
            }
        val history = listOf(opening) + invalid
        val balance = Balance(buyer, krw, Amount(5), Amount.ZERO)
        val report = ledger.compare(scope, history.asSequence().constrainOnce(), listOf(balance), emptyList())

        assertEquals(ReconciliationStatus.MISMATCHED, report.status)
        assertEquals(listOf("BTC", "USDT"), report.differences.map { it.source })
        assertTrue(report.differences.all { it.item == ReconciliationItem.INVALID_RECORD })
        assertNull(report.accounts.single().ledgerAvailable)
        assertFailsWith<IllegalArgumentException> { ledger.reconstructBalances(history.asSequence()) }
    }

    @Test
    fun `손상된 원장 계정과 표현 불가능한 최종 잔고와 읽기 실패는 복구 값으로 바꾸지 않는다`() {
        val calculator = LedgerReconciliation()
        val opening = OpeningBalance("invalid", buyer, krw, Amount(Long.MAX_VALUE)).transaction("invalid", Instant.EPOCH)
        val invalidAccount =
            LedgerTransaction(
                "bad-account",
                "bad-account",
                LedgerTransactionType.OPENING,
                Instant.EPOCH,
                opening.postings.map {
                    if (it.side == LedgerPostingSide.CREDIT) it.copy(accountId = "USER:buyer:BTC:AVAILABLE") else it
                },
            )
        assertFailsWith<IllegalArgumentException> { calculator.reconstructBalances(sequenceOf(invalidAccount)) }
        assertFailsWith<IllegalArgumentException> { calculator.reconstructBalances(sequenceOf(reverse(opening))) }
        assertFailsWith<ArithmeticException> { calculator.reconstructBalances(sequenceOf(opening, opening)) }
        assertFailsWith<IllegalStateException> {
            calculator.reconstructBalances(
                sequence {
                    yield(opening)
                    throw IllegalStateException("원장 읽기 실패")
                },
            )
        }
    }

    @Test
    fun `원장과 잔고와 활성 예약 700 300 300은 일치한다`() {
        val report = LedgerReconciliation().compare(scope, reservedSnapshot(700))

        assertEquals(ReconciliationStatus.MATCHED, report.status)
        assertEquals(1, report.accounts.size)
        val account = report.accounts.single()
        assertEquals(buyer, account.userId)
        assertEquals(krw, account.assetId)
        assertEquals(BigInteger.valueOf(700), account.ledgerAvailable)
        assertEquals(BigInteger.valueOf(300), account.ledgerHold)
        assertEquals(BigInteger.valueOf(300), account.reservationHold)
        assertEquals(BigInteger.valueOf(700), account.available)
        assertEquals(BigInteger.valueOf(300), account.hold)
        assertEquals(emptyList(), report.differences)
    }

    @Test
    fun `DB available만 701이면 사용자와 자산과 차이 1을 보고한다`() {
        val report = LedgerReconciliation().compare(scope, reservedSnapshot(701))

        assertEquals(ReconciliationStatus.MISMATCHED, report.status)
        val difference = report.differences.single()
        assertEquals(buyer, difference.userId)
        assertEquals(krw, difference.assetId)
        assertEquals(ReconciliationItem.AVAILABLE, difference.item)
        assertEquals(BigInteger.valueOf(700), difference.expected)
        assertEquals(BigInteger.valueOf(701), difference.actual)
        assertEquals(BigInteger.ONE, difference.delta)
    }

    @Test
    fun `총액이 같아도 available hold 예약의 세 차이를 따로 보고한다`() {
        val original = reservedSnapshot(700)
        val changed =
            LedgerReconciliationSnapshot(
                original.transactions,
                listOf(Balance(buyer, krw, Amount(800), Amount(200))),
                original.reservations,
            )
        val report = LedgerReconciliation().compare(scope, changed)
        assertEquals(ReconciliationStatus.MISMATCHED, report.status)
        assertEquals(
            mapOf(ReconciliationItem.AVAILABLE to 100L, ReconciliationItem.HOLD to -100L, ReconciliationItem.RESERVATION_HOLD to -100L),
            report.differences.associate { it.item to it.delta!!.longValueExact() },
        )
    }

    @Test
    fun `빈 대상과 원장 없는 영 잔고는 서로 다른 결과다`() {
        val empty = LedgerReconciliation().compare(scope, LedgerReconciliationSnapshot(emptyList(), emptyList(), emptyList()))
        assertEquals(ReconciliationStatus.EMPTY, empty.status)
        assertEquals(emptyList(), empty.accounts)
        val zero =
            LedgerReconciliation().compare(
                scope,
                LedgerReconciliationSnapshot(emptyList(), listOf(Balance(buyer, krw, Amount.ZERO, Amount.ZERO)), emptyList()),
            )
        assertEquals(ReconciliationStatus.MATCHED, zero.status)
        assertEquals(BigInteger.ZERO, zero.accounts.single().ledgerAvailable)
    }

    @Test
    fun `원장과 예약에만 있는 사용자도 누락된 잔고를 보고한다`() {
        val original = reservedSnapshot(700)
        val report =
            LedgerReconciliation().compare(
                scope,
                LedgerReconciliationSnapshot(original.transactions, emptyList(), original.reservations),
            )
        assertEquals(ReconciliationStatus.MISMATCHED, report.status)
        assertEquals(ReconciliationItem.MISSING_BALANCE, report.differences.single().item)
        assertNull(report.accounts.single().available)
        assertNull(report.differences.single().actual)
        assertNull(report.differences.single().delta)
        val orphan =
            LedgerReconciliation().compare(
                scope,
                LedgerReconciliationSnapshot(emptyList(), emptyList(), original.reservations),
            )
        assertEquals(ReconciliationItem.MISSING_BALANCE, orphan.differences.single().item)
    }

    @Test
    fun `Long 범위를 넘는 원장 합계와 차이도 정확히 계산한다`() {
        val transactions =
            listOf("first", "second").map {
                OpeningBalance(it, buyer, krw, Amount(Long.MAX_VALUE)).transaction(it, Instant.EPOCH)
            }
        val report =
            LedgerReconciliation().compare(
                scope,
                LedgerReconciliationSnapshot(transactions, listOf(Balance(buyer, krw, Amount(Long.MAX_VALUE), Amount.ZERO)), emptyList()),
            )
        val expected = BigInteger("18446744073709551614")
        assertEquals(expected, report.accounts.single().ledgerAvailable)
        assertEquals(BigInteger("-9223372036854775807"), report.differences.single().delta)
        assertEquals(ReconciliationStatus.MISMATCHED, report.status)
    }

    @Test
    fun `역분개도 합산하며 자산 간 차이를 상쇄하지 않는다`() {
        val btc = AssetId("BTC")
        val opening = OpeningBalance("seed", buyer, krw, Amount(100)).transaction("open", Instant.EPOCH)
        val reverse =
            LedgerTransaction(
                "reverse",
                "reverse-event",
                LedgerTransactionType.REVERSAL,
                Instant.EPOCH,
                opening.postings.map {
                    it.copy(
                        side =
                            if (it.side ==
                                LedgerPostingSide.CREDIT
                            ) {
                                LedgerPostingSide.DEBIT
                            } else {
                                LedgerPostingSide.CREDIT
                            },
                    )
                },
            )
        val reversalReport =
            LedgerReconciliation().compare(
                scope,
                LedgerReconciliationSnapshot(listOf(opening, reverse), listOf(Balance(buyer, krw, Amount.ZERO, Amount.ZERO)), emptyList()),
            )
        assertEquals(ReconciliationStatus.MATCHED, reversalReport.status)
        val second = OpeningBalance("btc", buyer, btc, Amount(100)).transaction("btc", Instant.EPOCH)
        val report =
            LedgerReconciliation().compare(
                scope,
                LedgerReconciliationSnapshot(
                    listOf(opening, second),
                    listOf(Balance(buyer, krw, Amount(101), Amount.ZERO), Balance(buyer, btc, Amount(99), Amount.ZERO)),
                    emptyList(),
                ),
            )
        assertEquals(ReconciliationStatus.MISMATCHED, report.status)
        assertEquals(listOf(BigInteger.valueOf(-1), BigInteger.ONE), report.differences.map { it.delta })
    }

    @Test
    fun `종료된 예약은 대상에 남지만 활성 hold에 더하지 않는다`() {
        val snapshot =
            LedgerReconciliationSnapshot(
                emptyList(),
                listOf(Balance(buyer, krw, Amount.ZERO, Amount.ZERO)),
                listOf("RELEASED", "SETTLED").map { ReservationHold("BTC-KRW", it, buyer, krw, it, 0) },
            )
        val report = LedgerReconciliation().compare(scope, snapshot)
        assertEquals(ReconciliationStatus.MATCHED, report.status)
        assertEquals(BigInteger.ZERO, report.accounts.single().reservationHold)
    }

    @Test
    fun `같은 자산의 다른 마켓 활성 예약은 비교 범위를 지원하지 않는다`() {
        val report =
            LedgerReconciliation().compare(
                scope,
                LedgerReconciliationSnapshot(
                    emptyList(),
                    emptyList(),
                    listOf(ReservationHold("ETH-KRW", "other", buyer, krw, "ACTIVE", 1)),
                ),
            )
        assertEquals(ReconciliationStatus.UNAVAILABLE, report.status)
        assertEquals(ReconciliationFailure.OTHER_MARKET_HOLD, report.failure)
        assertTrue(report.accounts.isEmpty())
    }

    @Test
    fun `손상된 기록이 있으면 부분 합계를 원장 잔고로 제시하지 않는다`() {
        val original = reservedSnapshot(700)
        val report =
            LedgerReconciliation().compare(
                scope,
                LedgerReconciliationSnapshot(
                    original.transactions,
                    original.balances,
                    original.reservations,
                    listOf(ReconciliationDifference(ReconciliationItem.INVALID_RECORD, source = "broken", reason = "분개 누락")),
                ),
            )
        assertEquals(ReconciliationStatus.MISMATCHED, report.status)
        assertEquals("broken", report.differences.single().source)
        assertNull(report.accounts.single().ledgerAvailable)
        assertNull(report.accounts.single().ledgerHold)
    }

    @Test
    fun `사용자 ID의 콜론은 보존하고 계정 자산 불일치는 손상으로 보고한다`() {
        val user = UserId("group:buyer")

        fun snapshot(account: String) =
            LedgerReconciliationSnapshot(
                listOf(
                    LedgerTransaction(
                        "t",
                        "e",
                        LedgerTransactionType.OPENING,
                        Instant.EPOCH,
                        listOf(
                            LedgerPosting(account, krw, LedgerPostingSide.CREDIT, Amount(5)),
                            LedgerPosting("SYSTEM:KRW:DEVELOPMENT_FUNDING", krw, LedgerPostingSide.DEBIT, Amount(5)),
                        ),
                    ),
                ),
                listOf(Balance(user, krw, Amount(5), Amount.ZERO)),
                emptyList(),
            )
        val good = LedgerReconciliation().compare(scope, snapshot("USER:group:buyer:KRW:AVAILABLE"))
        assertEquals(ReconciliationStatus.MATCHED, good.status)
        assertEquals(user, good.accounts.single().userId)
        val bad = LedgerReconciliation().compare(scope, snapshot("USER:group:buyer:BTC:AVAILABLE"))
        assertEquals(ReconciliationStatus.MISMATCHED, bad.status)
        assertEquals(ReconciliationItem.INVALID_RECORD, bad.differences.single().item)
    }

    @Test
    fun `손상된 예약은 무시하지 않고 검사 입력 목록도 외부 수정으로 바뀌지 않는다`() {
        val reservations = mutableListOf(ReservationHold("BTC-KRW", "bad", buyer, krw, "RELEASED", 5))
        val snapshot = LedgerReconciliationSnapshot(emptyList(), emptyList(), reservations)
        reservations.clear()
        val report = LedgerReconciliation().compare(scope, snapshot)
        assertEquals(ReconciliationStatus.MISMATCHED, report.status)
        assertTrue(report.differences.any { it.item == ReconciliationItem.INVALID_RECORD })
        assertEquals(1, snapshot.reservations.size)
        assertFailsWith<UnsupportedOperationException> { (snapshot.reservations as MutableList).clear() }
    }

    @Test
    fun `한 번 정한 대사 범위는 외부에서 바꿀 수 없고 복사한 범위는 새 자산을 사용한다`() {
        assertFailsWith<UnsupportedOperationException> { (scope.assets as MutableSet).clear() }
        val newScope = scope.copy(quoteAssetId = AssetId("USDT"))
        assertEquals(setOf(AssetId("BTC"), krw), scope.assets)
        assertEquals(setOf(AssetId("BTC"), AssetId("USDT")), newScope.assets)
    }

    @Test
    fun `같은 자산과 와일드카드 범위는 입력에서 거절한다`() {
        assertFailsWith<IllegalArgumentException> { LedgerReconciliationScope(MarketId("market"), krw, krw) }
        assertFailsWith<IllegalArgumentException> { LedgerReconciliationScope(MarketId("*"), AssetId("BTC"), krw) }
    }

    @Test
    fun `예약 상태와 잔여금 조합은 합계가 같아도 기존 상태 규칙을 만족해야 한다`() {
        val cases =
            listOf(
                Triple("ACTIVE", 0L, ReconciliationStatus.MISMATCHED),
                Triple("ACTIVE", -1L, ReconciliationStatus.MISMATCHED),
                Triple("SETTLED", 0L, ReconciliationStatus.MATCHED),
                Triple("SETTLED", 1L, ReconciliationStatus.MISMATCHED),
                Triple("RELEASED", 0L, ReconciliationStatus.MATCHED),
                Triple("RELEASED", 1L, ReconciliationStatus.MISMATCHED),
                Triple("UNKNOWN", 0L, ReconciliationStatus.MISMATCHED),
            )
        for ((status, remaining, expected) in cases) {
            val report =
                LedgerReconciliation().compare(
                    scope,
                    LedgerReconciliationSnapshot(
                        emptyList(),
                        listOf(Balance(buyer, krw, Amount.ZERO, Amount.ZERO)),
                        listOf(ReservationHold("BTC-KRW", "boundary", buyer, krw, status, remaining)),
                    ),
                )
            assertEquals(expected, report.status, "$status/$remaining")
            if (expected == ReconciliationStatus.MATCHED) {
                assertTrue(report.differences.isEmpty())
                assertEquals(BigInteger.ZERO, report.accounts.single().reservationHold)
            } else {
                val problem = report.differences.single { it.item == ReconciliationItem.INVALID_RECORD }
                assertEquals(buyer, problem.userId)
                assertEquals(krw, problem.assetId)
                assertEquals("BTC-KRW/boundary", problem.source)
                assertNull(report.accounts.single().ledgerAvailable)
                assertNull(report.accounts.single().ledgerHold)
            }
        }
    }

    @Test
    fun `사용자 구분자가 빠진 계정을 사용자 이름으로 복구하지 않는다`() {
        val original = OpeningBalance("seed", buyer, krw, Amount(10)).transaction("open", Instant.EPOCH)
        val ledger = LedgerReconciliation()
        for (name in listOf("USER:KRW:HOLD", "USER:KRW:AVAILABLE", "USER::KRW:HOLD")) {
            val damaged =
                LedgerTransaction(
                    original.ledgerTransactionId,
                    original.sourceEventId,
                    original.transactionType,
                    original.occurredAt,
                    listOf(original.postings.first(), original.postings.last().copy(accountId = name)),
                )
            val report = ledger.compare(scope, sequenceOf(damaged), emptyList(), emptyList())
            assertEquals(ReconciliationItem.INVALID_RECORD, report.differences.single().item, name)
            assertTrue(report.accounts.isEmpty())
            assertFailsWith<IllegalArgumentException> { ledger.reconstructBalances(sequenceOf(damaged)) }
        }
    }

    @Test
    fun `여러 예약을 계정별로 합산하고 종료된 예약만 남은 사용자의 누락 잔고도 찾는다`() {
        val original = reservedSnapshot(700)
        val hold = original.reservations.single()
        val closed = hold.copy(orderId = "closed", userId = UserId("seller"), status = "RELEASED", remainingAmount = 0)
        val report =
            LedgerReconciliation().compare(
                scope,
                original.transactions.asSequence().constrainOnce(),
                original.balances,
                listOf(closed, hold.copy(remainingAmount = 200), hold.copy(orderId = "second", remainingAmount = 100)),
            )

        assertEquals(listOf(buyer, closed.userId), report.accounts.map { it.userId })
        assertEquals(listOf(BigInteger.valueOf(300), BigInteger.ZERO), report.accounts.map { it.reservationHold })
        assertEquals(ReconciliationItem.MISSING_BALANCE, report.differences.single().item)
        assertEquals(closed.userId, report.differences.single().userId)
    }

    @Test
    fun `예약 합계는 Long을 넘어도 사용자와 자산별로 정확히 비교한다`() {
        val first = ReservationHold("BTC-KRW", "first", buyer, krw, "ACTIVE", Long.MAX_VALUE)
        val second = first.copy(orderId = "second", remainingAmount = 1)
        val btc = first.copy(orderId = "btc", assetId = scope.baseAssetId, remainingAmount = 7)
        val balances = listOf(krw, btc.assetId).map { Balance(buyer, it, Amount.ZERO, Amount.ZERO) }
        val report = LedgerReconciliation().compare(scope, emptySequence(), balances, listOf(first, btc, second))

        assertEquals(listOf(btc.assetId, krw), report.accounts.map { it.assetId })
        assertEquals(listOf(BigInteger.valueOf(7), BigInteger.ONE.shiftLeft(63)), report.accounts.map { it.reservationHold })
        assertTrue(report.differences.all { it.item == ReconciliationItem.RESERVATION_HOLD })
    }

    @Test
    fun `중복 잔고는 한 번 보고하고 마지막 행을 보존하며 원장 부분합을 숨긴다`() {
        val original = reservedSnapshot(700)
        val last = original.balances.single().copy(available = Amount(30))
        val report =
            LedgerReconciliation().compare(
                scope,
                original.transactions.asSequence(),
                original.balances + original.balances + last,
                original.reservations,
            )

        assertEquals(ReconciliationItem.INVALID_RECORD, report.differences.single().item)
        assertEquals(BigInteger.valueOf(30), report.accounts.single().available)
        assertNull(report.accounts.single().ledgerHold)
        assertNull(report.accounts.single().ledgerAvailable)
    }

    @Test
    fun `다른 마켓의 활성 예약을 만나면 원장 스트림을 열기 전에 차단한다`() {
        val other = ReservationHold("ETH-KRW", "other", buyer, krw, "ACTIVE", 100)
        val unreadable = sequence<LedgerTransaction> { error("원장을 읽을 수 없음") }
        val report = LedgerReconciliation().compare(scope, unreadable, emptyList(), listOf(other))
        assertEquals(ReconciliationStatus.UNAVAILABLE, report.status)
        assertEquals(ReconciliationFailure.OTHER_MARKET_HOLD, report.failure)
    }

    private fun reverse(transaction: LedgerTransaction) =
        LedgerTransaction(
            "reverse-${transaction.ledgerTransactionId}",
            "reverse-${transaction.sourceEventId}",
            LedgerTransactionType.REVERSAL,
            transaction.occurredAt,
            transaction.postings.map {
                it.copy(side = if (it.side == LedgerPostingSide.CREDIT) LedgerPostingSide.DEBIT else LedgerPostingSide.CREDIT)
            },
        )

    private fun reservedSnapshot(available: Long) =
        LedgerReconciliationSnapshot(
            transactions =
                listOf(
                    OpeningBalance("seed", buyer, krw, Amount(1000)).transaction("opening", Instant.EPOCH),
                    LedgerTransaction(
                        "reserve",
                        "reserve-event",
                        LedgerTransactionType.RESERVE,
                        Instant.EPOCH,
                        listOf(
                            LedgerPosting("USER:buyer:KRW:AVAILABLE", krw, LedgerPostingSide.DEBIT, Amount(300)),
                            LedgerPosting("USER:buyer:KRW:HOLD", krw, LedgerPostingSide.CREDIT, Amount(300)),
                        ),
                    ),
                ),
            balances = listOf(Balance(buyer, krw, Amount(available), Amount(300))),
            reservations = listOf(ReservationHold("BTC-KRW", "buy-1", buyer, krw, "ACTIVE", 300)),
        )
}
