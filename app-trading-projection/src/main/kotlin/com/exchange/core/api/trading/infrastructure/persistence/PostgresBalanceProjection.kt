package com.exchange.core.api.trading.infrastructure.persistence

import com.exchange.core.api.trading.application.model.OrderQueryLifecycle
import com.exchange.core.api.trading.application.model.balance.BalanceQuerySnapshot
import com.exchange.core.api.trading.application.model.feed.OrderQueryRecoveryFailure
import com.exchange.core.api.trading.application.port.OrderQueryInconsistentException
import com.exchange.core.api.trading.application.port.OrderQueryLedgerException
import com.exchange.core.api.trading.application.port.OrderQueryUnavailableException
import com.exchange.core.api.trading.application.port.OrderQueryWriteConflictException
import com.exchange.core.common.AssetId
import com.exchange.core.common.UserId
import com.exchange.core.ledger.account.LedgerAccounts
import com.exchange.core.ledger.account.UserAccountType
import com.exchange.core.ledger.opening.OpeningBalance
import com.exchange.core.ledger.opening.OpeningBalanceStateException
import com.exchange.core.ledger.transaction.LedgerPostingSide.CREDIT
import com.exchange.core.ledger.transaction.LedgerPostingSide.DEBIT
import com.exchange.core.ledger.transaction.LedgerTransaction
import com.exchange.core.ledger.transaction.LedgerTransactionType
import com.exchange.core.trading.funding.ledger.FundsLedgerBatch
import com.exchange.core.trading.request.TradingIdentifiers
import com.exchange.core.trading.request.topology.TradingMarketContext
import org.springframework.dao.DataAccessException
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigInteger

/** 자금 원장의 연속 범위를 사용자·자산별 잔고로 반영한다. */
open class PostgresBalanceProjection(
    query: PostgresOrderQueryStore,
    ledger: PostgresOrderQueryFeedStore,
    private val jdbc: NamedParameterJdbcTemplate,
) {
    private val database = query.database
    private val ledger = ledger.ledger

    private val namespace = mapOf("namespace" to database.namespaceKey)

    @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW)
    open fun read(
        userId: String,
        assetId: String,
    ): BalanceQuerySnapshot =
        try {
            jdbc
                .query(
                    """
                    select p.lifecycle, coalesce(b.projected_through, 0) as projected_through,
                        coalesce((select max(sequence) from order_query.funds_ledger_batch where namespace = p.namespace), 0) as ledger_through,
                        a.available, a.reserved
                    from order_query.query_progress p
                    left join order_query.balance_progress b on b.namespace = p.namespace
                    left join order_query.balance_projection a on a.namespace = p.namespace
                        and a.user_id = :userId and a.asset_id = :assetId
                    where p.namespace = :namespace
                    """.trimIndent(),
                    namespace + mapOf("userId" to userId, "assetId" to assetId),
                ) { row, _ ->
                    val ledgerThrough = row.getLong("ledger_through")
                    val projectedThrough = row.getLong("projected_through")
                    val available = row.getObject("available", Long::class.javaObjectType)
                    val reserved = row.getObject("reserved", Long::class.javaObjectType)
                    if (ledgerThrough < 0L || projectedThrough < 0L || (available == null) != (reserved == null) ||
                        (available != null && (projectedThrough == 0L || available < 0L || checkNotNull(reserved) < 0L))
                    ) {
                        throw OrderQueryInconsistentException("저장된 잔고 또는 원장 진행 순번이 올바르지 않습니다")
                    }
                    BalanceQuerySnapshot(
                        lifecycle = database.sourceLifecycle(OrderQueryLifecycle.valueOf(row.getString("lifecycle"))),
                        ledgerThrough = ledgerThrough,
                        projectedThrough = projectedThrough,
                        available = available,
                        reserved = reserved,
                    )
                }.singleOrNull() ?: BalanceQuerySnapshot(lifecycle = null, ledgerThrough = 0, projectedThrough = 0)
        } catch (error: DataAccessException) {
            throw OrderQueryUnavailableException("잔고 조회 DB에 연결할 수 없습니다", error)
        } catch (error: IllegalArgumentException) {
            throw OrderQueryInconsistentException("저장된 잔고 조회 상태를 해석할 수 없습니다", error)
        }

    /** 잔고 잠금을 오래 기다려야 하면 다음 Archive 반영으로 제어를 돌려준다. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    open fun applyNextPage(contexts: Collection<TradingMarketContext>): Boolean {
        val markets = contexts.associateBy { it.market.marketId.value }
        require(markets.keys == database.namespace.markets) { "잔고 반영 마켓이 조회 설정과 다릅니다" }
        val supportedAssets = markets.values.flatMapTo(linkedSetOf()) { listOf(it.market.baseAssetId, it.market.quoteAssetId) }
        return try {
            jdbc.jdbcTemplate.execute("set local lock_timeout = '2s'")
            val progress = database.lockedProgress()
            if (progress.lifecycle == OrderQueryLifecycle.BLOCKED) return false
            val projectedThrough = projectedThrough()
            val ledgerThrough = ledger.ledgerThrough()
            if (projectedThrough > ledgerThrough) missingLedger(projectedThrough)
            if (projectedThrough == ledgerThrough) return false

            val batches = ledger.readLedgerPage(projectedThrough)
            if (batches.isEmpty()) missingLedger(projectedThrough + 1)
            var expectedSequence = projectedThrough + 1
            var previousPosition = ledgerPosition(projectedThrough)
            val changes = ArrayList<Map<BalanceAccount, BalanceDelta>>(batches.size)
            for (batch in batches) {
                if (batch.sequence != expectedSequence) missingLedger(expectedSequence)
                require(batch.followsLogPosition(previousPosition)) { "원장 로그 위치가 올바르지 않습니다" }
                changes.add(balanceChanges(batch, markets, supportedAssets))
                expectedSequence = batch.sequence + 1
                previousPosition = batch.logPosition
            }

            val balances = readAffectedBalances(changes.flatMapTo(linkedSetOf()) { it.keys })
            for (batchChanges in changes) {
                for ((account, delta) in batchChanges) {
                    val previous = balances[account] ?: BalanceAmounts(0, 0)
                    val available = (BigInteger.valueOf(previous.available) + delta.available).longValueExact()
                    val reserved = (BigInteger.valueOf(previous.reserved) + delta.reserved).longValueExact()
                    require(available >= 0 && reserved >= 0) { "반영한 잔고가 음수입니다" }
                    balances[account] = BalanceAmounts(available, reserved)
                }
            }
            writeBalances(balances)
            jdbc.update(
                """
                insert into order_query.balance_progress (namespace, projected_through) values (:namespace, :through)
                on conflict (namespace) do update set projected_through = excluded.projected_through
                """.trimIndent(),
                namespace + ("through" to batches.last().sequence),
            )
            true
        } catch (error: RuntimeException) {
            throw when (error) {
                is DataIntegrityViolationException, is OrderQueryWriteConflictException, is OpeningBalanceStateException,
                is IllegalArgumentException, is ArithmeticException,
                -> OrderQueryInconsistentException("원장에서 잔고를 반영할 수 없습니다", error)

                is DataAccessException -> OrderQueryUnavailableException("잔고 반영 DB 작업에 실패했습니다", error)

                else -> error
            }
        }
    }

    open fun hasPendingPage(): Boolean =
        jdbc.queryForObject(
            """
            select coalesce((select max(sequence) from order_query.funds_ledger_batch where namespace = :namespace), 0) <>
                coalesce((select projected_through from order_query.balance_progress where namespace = :namespace), 0)
            """.trimIndent(),
            namespace,
            Boolean::class.java,
        ) == true

    private fun projectedThrough(): Long =
        jdbc
            .query(
                "select projected_through from order_query.balance_progress where namespace = :namespace",
                namespace,
            ) { row, _ -> row.getLong("projected_through") }
            .singleOrNull() ?: 0

    private fun ledgerPosition(sequence: Long): Long {
        if (sequence == 0L) return 0L
        return jdbc
            .query(
                "select log_position from order_query.funds_ledger_batch where namespace = :namespace and sequence = :sequence",
                namespace + ("sequence" to sequence),
            ) { row, _ -> row.getLong("log_position") }
            .singleOrNull() ?: missingLedger(sequence)
    }

    private fun balanceChanges(
        batch: FundsLedgerBatch,
        markets: Map<String, TradingMarketContext>,
        supportedAssets: Set<AssetId>,
    ): Map<BalanceAccount, BalanceDelta> {
        val changes = linkedMapOf<BalanceAccount, BalanceDelta>()
        for (transaction in batch.transactions) {
            when (transaction.transactionType) {
                LedgerTransactionType.OPENING -> {
                    val opening = OpeningBalance.fromTransaction(transaction)
                    require(opening.assetId in supportedAssets) { "마켓 밖의 지급 자산입니다" }
                    val delta = changes.getOrPut(BalanceAccount(opening.userId, opening.assetId), ::BalanceDelta)
                    delta.available += BigInteger.valueOf(opening.amount.value)
                }

                LedgerTransactionType.RESERVE, LedgerTransactionType.RELEASE -> {
                    val reserve = transaction.transactionType == LedgerTransactionType.RESERVE
                    val debitBalance = if (reserve) UserAccountType.AVAILABLE else UserAccountType.HOLD
                    val creditBalance = if (reserve) UserAccountType.HOLD else UserAccountType.AVAILABLE
                    val owner = transferAccount(transaction, debitBalance, creditBalance)
                    require(owner.asset in supportedAssets) { "마켓 밖의 예약·반환 자산입니다" }
                    OpeningBalance.validateAccount(owner.user, owner.asset)
                    val amount = BigInteger.valueOf(transaction.postings[0].amount.value)
                    val held = if (reserve) amount else -amount
                    val delta = changes.getOrPut(owner, ::BalanceDelta)
                    delta.available -= held
                    delta.reserved += held
                    if (reserve) {
                        val market = reservedMarket(transaction, owner, markets).market
                        val counterpart = if (owner.asset == market.baseAssetId) market.quoteAssetId else market.baseAssetId
                        changes.getOrPut(BalanceAccount(owner.user, counterpart), ::BalanceDelta)
                    }
                }

                LedgerTransactionType.SETTLEMENT -> {
                    applySettlementDeltas(transaction, supportedAssets, changes)
                }

                else -> {
                    throw OrderQueryInconsistentException("잔고에 반영할 수 없는 원장 유형입니다")
                }
            }
        }
        require(changes.isNotEmpty()) { "원장의 사용자 잔고 변경이 없습니다" }
        return changes
    }

    private fun reservedMarket(
        transaction: LedgerTransaction,
        owner: BalanceAccount,
        markets: Map<String, TradingMarketContext>,
    ): TradingMarketContext {
        markets.values.singleOrNull()?.let { return it }
        val reserveId = transaction.ledgerTransactionId
        require(reserveId.startsWith("R2")) { "예약 분개의 주문 식별자가 올바르지 않습니다" }
        val orderId = "O2" + reserveId.substring(2)
        val origin =
            jdbc
                .query(
                    """
                    select market_id, admission_sequence, record_payload ->> 'userId' as user_id,
                        record_payload ->> 'side' as side
                    from order_query.order_record where namespace = :namespace and order_id = :orderId
                    """.trimIndent(),
                    namespace + ("orderId" to orderId),
                ) { row, _ ->
                    val market = markets.getValue(row.getString("market_id"))
                    require(
                        reserveId == TradingIdentifiers.reserve(database.namespace.fundsLineage, row.getLong("admission_sequence")) &&
                            row.getString("user_id") == owner.user.value,
                    ) { "예약 분개와 원본 주문이 일치하지 않습니다" }
                    val asset =
                        when (row.getString("side")) {
                            "BUY" -> market.market.quoteAssetId
                            "SELL" -> market.market.baseAssetId
                            else -> throw IllegalArgumentException("예약 주문의 방향을 확인할 수 없습니다")
                        }
                    require(owner.asset == asset) { "예약 분개의 자산과 원본 주문이 일치하지 않습니다" }
                    market
                }.singleOrNull()
        return requireNotNull(origin) { "예약 분개의 원본 주문을 찾을 수 없습니다" }
    }

    private fun applySettlementDeltas(
        transaction: LedgerTransaction,
        assets: Set<AssetId>,
        changes: MutableMap<BalanceAccount, BalanceDelta>,
    ) {
        for (posting in transaction.postings) {
            val asset = posting.assetId
            require(asset in assets) { "마켓 밖의 정산 자산입니다" }
            val account = LedgerAccounts.parseUserAccount(posting.accountId, asset)
            if (account == null) {
                require(LedgerAccounts.isFeeRevenue(posting.accountId, asset) && posting.side == CREDIT) {
                    "정산 원장 계정을 해석할 수 없습니다"
                }
                continue
            }
            val (user, balance) = account
            OpeningBalance.validateAccount(user, asset)
            val amount = BigInteger.valueOf(posting.amount.value)
            val delta = changes.getOrPut(BalanceAccount(user, asset), ::BalanceDelta)
            if (balance == UserAccountType.AVAILABLE) {
                require(posting.side == CREDIT) { "정산 원장의 사용 가능액 방향이 올바르지 않습니다" }
                delta.available += amount
            } else {
                require(posting.side == DEBIT) { "정산 원장의 예약액 방향이 올바르지 않습니다" }
                delta.reserved -= amount
            }
        }
    }

    private fun transferAccount(
        transaction: LedgerTransaction,
        debitBalance: UserAccountType,
        creditBalance: UserAccountType,
    ): BalanceAccount {
        require(transaction.postings.size == 2) { "예약·반환 원장에는 한 사용자 계정 사이의 이동만 허용됩니다" }
        val debit = transaction.postings[0]
        val credit = transaction.postings[1]
        val source = LedgerAccounts.parseUserAccount(debit.accountId, debit.assetId)
        val target = LedgerAccounts.parseUserAccount(credit.accountId, credit.assetId)
        require(
            source != null && source.type == debitBalance && debit.side == DEBIT &&
                target != null && target.type == creditBalance && credit.side == CREDIT &&
                source.userId == target.userId && debit.assetId == credit.assetId && debit.amount == credit.amount,
        ) { "예약·반환 원장에 올바르지 않은 계정이 있습니다" }
        return BalanceAccount(source.userId, debit.assetId)
    }

    private fun readAffectedBalances(accounts: Set<BalanceAccount>): MutableMap<BalanceAccount, BalanceAmounts> {
        val keys = accounts.map { arrayOf(it.user.value, it.asset.value) }
        return jdbc
            .query(
                """
                select user_id, asset_id, available, reserved from order_query.balance_projection
                where namespace = :namespace and (user_id, asset_id) in (:keys)
                """.trimIndent(),
                namespace + ("keys" to keys),
            ) { row, _ ->
                BalanceAccount(UserId(row.getString("user_id")), AssetId(row.getString("asset_id"))) to
                    BalanceAmounts(row.getLong("available"), row.getLong("reserved"))
            }.toMap(LinkedHashMap())
    }

    private fun writeBalances(balances: Map<BalanceAccount, BalanceAmounts>) {
        val rows =
            balances.map { (account, amounts) ->
                namespace +
                    mapOf(
                        "userId" to account.user.value,
                        "assetId" to account.asset.value,
                        "available" to amounts.available,
                        "reserved" to amounts.reserved,
                    )
            }
        jdbc.batchUpdate(
            """
            insert into order_query.balance_projection(namespace, user_id, asset_id, available, reserved)
            values (:namespace, :userId, :assetId, :available, :reserved)
            on conflict (namespace, user_id, asset_id) do update set available = excluded.available, reserved = excluded.reserved
            """.trimIndent(),
            rows.toTypedArray(),
        )
    }

    private fun missingLedger(sequence: Long): Nothing =
        throw OrderQueryLedgerException(OrderQueryRecoveryFailure.LEDGER_INCOMPLETE, "잔고 반영 원장 묶음 $sequence 누락")

    private data class BalanceAccount(
        val user: UserId,
        val asset: AssetId,
    )

    private data class BalanceAmounts(
        val available: Long,
        val reserved: Long,
    )

    private class BalanceDelta {
        var available: BigInteger = BigInteger.ZERO
        var reserved: BigInteger = BigInteger.ZERO
    }
}
