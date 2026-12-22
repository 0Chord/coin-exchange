package com.exchange.core.ledger.opening

import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.UserId
import com.exchange.core.ledger.account.LedgerAccounts
import com.exchange.core.ledger.account.UserAccountType
import com.exchange.core.ledger.balance.Balance
import com.exchange.core.ledger.transaction.LedgerPosting
import com.exchange.core.ledger.transaction.LedgerPostingSide
import com.exchange.core.ledger.transaction.LedgerTransaction
import com.exchange.core.ledger.transaction.LedgerTransactionType
import java.time.Instant

/** 개발용 최초 자금의 원본 입력. DB 저장과 현재 잔고 조회는 하지 않는다. */
data class OpeningBalance(
    val preparationId: String,
    val userId: UserId,
    val assetId: AssetId,
    val amount: Amount,
) {
    init {
        require(preparationId.isNotBlank() && validText(sourceEventId, 128)) { "잘못된 준비 식별자" }
        validateAccount(userId, assetId)
        require(amount.value > 0) { "개시 금액은 양수여야 합니다" }
    }

    val sourceEventId: String get() = "OPENING:$preparationId"
    val availableAccount: String get() = LedgerAccounts.available(userId, assetId)
    val holdAccount: String get() = LedgerAccounts.hold(userId, assetId)

    fun transaction(
        id: String,
        time: Instant,
    ): LedgerTransaction =
        LedgerTransaction(
            id,
            sourceEventId,
            LedgerTransactionType.OPENING,
            time,
            postings(),
        )

    private fun postings(): List<LedgerPosting> =
        listOf(
            LedgerPosting(LedgerAccounts.developmentFunding(assetId), assetId, LedgerPostingSide.DEBIT, amount),
            LedgerPosting(availableAccount, assetId, LedgerPostingSide.CREDIT, amount),
        )

    /** 잔고가 다시 0이 됐더라도 과거 사용 이력이 있으면 재개시하지 않는다. */
    fun requireUnused(
        balance: Balance,
        hasHistory: Boolean,
    ) {
        if (balance.userId != userId || balance.assetId != assetId ||
            !balance.available.isZero() || !balance.hold.isZero() || hasHistory
        ) {
            throw OpeningBalanceConflictException("이미 사용했거나 설명되지 않는 잔고입니다")
        }
    }

    companion object {
        /** 신규 지급과 잔고 생성은 구분자가 들어간 식별자를 허용하지 않는다. */
        fun validateAccount(
            userId: UserId,
            assetId: AssetId,
        ) {
            require(validText(userId.value, 64) && ':' !in userId.value) { "잘못된 개시 사용자" }
            require(validText(assetId.value, 64) && ':' !in assetId.value) { "잘못된 개시 자산" }
        }

        private fun validText(
            value: String,
            max: Int,
        ) = value.isNotBlank() &&
            value.codePointCount(0, value.length) <= max && '\u0000' !in value

        /** 균형 검증에 더해 개시의 정확한 두 계정·방향·금액을 대조한다. */
        fun fromTransaction(transaction: LedgerTransaction): OpeningBalance {
            try {
                require(transaction.transactionType == LedgerTransactionType.OPENING)
                require(transaction.sourceEventId.startsWith("OPENING:"))
                require(transaction.postings.size == 2)
                val credit = transaction.postings[1]
                val account = requireNotNull(LedgerAccounts.parseUserAccount(credit.accountId, credit.assetId))
                require(account.type == UserAccountType.AVAILABLE)
                val opening =
                    OpeningBalance(
                        transaction.sourceEventId.removePrefix("OPENING:"),
                        account.userId,
                        credit.assetId,
                        credit.amount,
                    )
                require(transaction.postings == opening.postings())
                return opening
            } catch (error: IllegalArgumentException) {
                throw OpeningBalanceStateException("개시 원장의 종류·항목이 완전하지 않습니다", error)
            }
        }
    }
}
