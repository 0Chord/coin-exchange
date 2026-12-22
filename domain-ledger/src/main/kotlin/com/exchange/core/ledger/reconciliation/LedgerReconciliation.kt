package com.exchange.core.ledger.reconciliation

import com.exchange.core.common.AssetId
import com.exchange.core.common.UserId
import com.exchange.core.ledger.account.LedgerAccounts
import com.exchange.core.ledger.balance.Balance
import com.exchange.core.ledger.transaction.ExactAssetBalance
import com.exchange.core.ledger.transaction.LedgerPosting
import com.exchange.core.ledger.transaction.LedgerPostingSide
import com.exchange.core.ledger.transaction.LedgerTransaction

/** 원장으로 복구할 때는 손상된 첫 기록에서 중단하고, 대사할 때는 차이의 근거를 모은다. */
class LedgerReconciliation {
    fun reconstructBalances(transactions: Sequence<LedgerTransaction>): List<Balance> =
        ledgerBalances(transactions) { transaction, posting ->
            throw IllegalArgumentException("원장 계정을 해석할 수 없습니다: ${transaction.ledgerTransactionId}/${posting.accountId}")
        }.values.map { it.restoredBalance() }

    fun compare(
        scope: LedgerReconciliationScope,
        snapshot: LedgerReconciliationSnapshot,
    ): LedgerReconciliationReport =
        compare(
            scope,
            snapshot.transactions.asSequence(),
            snapshot.balances,
            snapshot.reservations,
            snapshot.problems,
        )

    /** JDBC에서 흘러오는 거래는 한 번만 읽는다. 손상된 기록이 있으면 부분 합계를 잔고로 제시하지 않는다. */
    fun compare(
        scope: LedgerReconciliationScope,
        transactions: Sequence<LedgerTransaction>,
        balances: List<Balance>,
        reservations: List<ReservationHold>,
        storedProblems: List<ReconciliationDifference> = emptyList(),
    ): LedgerReconciliationReport {
        if (reservations.any { it.active() && it.assetId in scope.assets && it.marketId != scope.marketId.value }) {
            return LedgerReconciliationReport(
                scope,
                ReconciliationStatus.UNAVAILABLE,
                failure = ReconciliationFailure.OTHER_MARKET_HOLD,
                detail = "같은 자산에 다른 마켓의 활성 예약이 있어 hold 소유 범위를 검증할 수 없습니다",
            )
        }

        val problems = storedProblems.toMutableList()
        val totals =
            ledgerBalances(transactions, scope.assets) { transaction, posting ->
                problems +=
                    ReconciliationDifference(
                        ReconciliationItem.INVALID_RECORD,
                        assetId = posting.assetId,
                        source = transaction.ledgerTransactionId,
                        reason = "계정과 분개 자산을 해석할 수 없습니다: ${posting.accountId}",
                    )
            }
        includeBalances(scope, totals, balances, problems)
        includeReservations(scope, totals, reservations, problems)
        includeProblemOwners(scope, totals, problems)

        val ledgerComplete = problems.isEmpty()
        val accounts = totals.values.map { it.snapshot(ledgerComplete) }
        return LedgerReconciliationReport.from(scope, accounts, problems)
    }

    private fun ledgerBalances(
        transactions: Sequence<LedgerTransaction>,
        assets: Set<AssetId>? = null,
        onInvalid: (LedgerTransaction, LedgerPosting) -> Unit,
    ): MutableMap<AccountKey, AccountTotals> {
        val totals = linkedMapOf<AccountKey, AccountTotals>()
        val balancesByAccountId = HashMap<String, ExactAssetBalance>()

        fun balanceFor(
            transaction: LedgerTransaction,
            posting: LedgerPosting,
        ): ExactAssetBalance? {
            val cached = balancesByAccountId[posting.accountId]
            if (cached != null && cached.assetId == posting.assetId) return cached

            val account = LedgerAccounts.parseUserAccount(posting.accountId, posting.assetId)
            if (account == null) {
                if (!LedgerAccounts.isSystemAccount(posting.accountId, posting.assetId)) onInvalid(transaction, posting)
                return null
            }
            if (assets != null && posting.assetId !in assets) return null

            val balance = totals.accountFor(account.userId, posting.assetId).ledgerBalance(account.type)
            balancesByAccountId[posting.accountId] = balance
            return balance
        }

        for (transaction in transactions) {
            for (posting in transaction.postings) {
                val balance = balanceFor(transaction, posting) ?: continue
                val amount = posting.amount.value
                balance.add(if (posting.side == LedgerPostingSide.CREDIT) amount else -amount)
            }
        }
        return totals
    }

    private fun includeBalances(
        scope: LedgerReconciliationScope,
        totals: MutableMap<AccountKey, AccountTotals>,
        balances: List<Balance>,
        problems: MutableList<ReconciliationDifference>,
    ) {
        var duplicate = false
        for (balance in balances) {
            if (balance.assetId !in scope.assets) continue
            val account = totals.accountFor(balance.userId, balance.assetId)
            if (account.balance != null) duplicate = true
            account.balance = balance
        }
        if (duplicate) problems += ReconciliationDifference(ReconciliationItem.INVALID_RECORD, reason = "같은 사용자·자산 잔고가 중복되었습니다")
    }

    private fun includeReservations(
        scope: LedgerReconciliationScope,
        totals: MutableMap<AccountKey, AccountTotals>,
        reservations: List<ReservationHold>,
        problems: MutableList<ReconciliationDifference>,
    ) {
        for (reservation in reservations) {
            if (reservation.assetId !in scope.assets) continue
            reservation.validationProblem()?.let(problems::add)
            totals.accountFor(reservation.userId, reservation.assetId).include(reservation)
        }
    }

    private fun includeProblemOwners(
        scope: LedgerReconciliationScope,
        totals: MutableMap<AccountKey, AccountTotals>,
        problems: List<ReconciliationDifference>,
    ) {
        for (problem in problems) {
            val user = problem.userId ?: continue
            val asset = problem.assetId ?: continue
            if (asset !in scope.assets) continue
            totals.accountFor(user, asset)
        }
    }

    private fun MutableMap<AccountKey, AccountTotals>.accountFor(
        userId: UserId,
        assetId: AssetId,
    ): AccountTotals {
        val key = AccountKey(userId, assetId)
        return getOrPut(key) { AccountTotals(key) }
    }
}
