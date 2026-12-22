package com.exchange.core.api.trading.infrastructure.aeron.feed.archive

import com.exchange.core.api.trading.application.model.balance.BalanceArchiveObservation
import com.exchange.core.api.trading.application.model.balance.BalanceQueryCode
import com.exchange.core.api.trading.application.model.balance.BalanceSourceStatus
import com.exchange.core.api.trading.application.model.feed.OrderQueryRecoveryFailure
import com.exchange.core.api.trading.application.port.OrderQueryInconsistentException
import com.exchange.core.api.trading.application.port.OrderQueryLedgerException
import com.exchange.core.api.trading.application.port.OrderQueryUnavailableException
import com.exchange.core.api.trading.infrastructure.aeron.archive.SplitArchiveRead
import com.exchange.core.api.trading.infrastructure.aeron.recording.SPLIT_ARCHIVE_READ_TIMEOUT_MS
import org.slf4j.Logger
import org.springframework.dao.DataAccessException
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.transaction.TransactionException
import java.util.concurrent.TimeUnit

internal class ArchiveBalanceProjector(
    private val applyBalances: (() -> Boolean)?,
    private val protection: ProjectionProtection?,
    private val checkRunning: () -> Unit,
    private val logger: Logger,
) {
    @Volatile
    var balanceStatus = BalanceSourceStatus()

    private var balanceProjectionError: BalanceQueryCode? = null
    val hasError: Boolean get() = balanceProjectionError != null

    fun reset() {
        balanceProjectionError = null
    }

    fun observe(
        ledgerThrough: Long,
        fundsRead: SplitArchiveRead,
    ) {
        if (applyBalances != null) {
            balanceStatus =
                balanceStatus.copy(
                    observation =
                        BalanceArchiveObservation(
                            ledgerThrough = ledgerThrough,
                            caughtUp = fundsRead.caughtUp,
                            expiresAtNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(SPLIT_ARCHIVE_READ_TIMEOUT_MS),
                        ),
                    error = balanceProjectionError,
                )
        }
    }

    fun projectBalances(): Boolean {
        val applyPage = applyBalances ?: return false
        if (balanceProjectionError == BalanceQueryCode.QUERY_INCONSISTENT) return false
        checkRunning()
        return try {
            val advanced = applyPage()
            if (balanceProjectionError != null) {
                balanceProjectionError = null
                balanceStatus = balanceStatus.copy(error = null)
            }
            advanced
        } catch (failure: RuntimeException) {
            val code =
                when (failure) {
                    is OrderQueryInconsistentException, is OrderQueryLedgerException, is DataIntegrityViolationException -> {
                        BalanceQueryCode.QUERY_INCONSISTENT
                    }

                    is DataAccessException, is TransactionException, is OrderQueryUnavailableException -> {
                        BalanceQueryCode.QUERY_UNAVAILABLE
                    }

                    else -> {
                        throw failure
                    }
                }
            protection?.suspendOrders(OrderQueryRecoveryFailure.DB_UNAVAILABLE)
            if (balanceProjectionError != code) logger.warn("PostgreSQL 잔고 반영 실패", failure)
            balanceProjectionError = code
            balanceStatus = balanceStatus.copy(error = code, session = Any())
            false
        }
    }
}
