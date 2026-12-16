package com.exchange.core.api.trading.infrastructure.aeron.feed.ledger

import com.exchange.core.api.ledger.stream.application.model.LedgerPublicationMode
import com.exchange.core.api.ledger.stream.application.port.LedgerPublicationInput
import com.exchange.core.api.ledger.stream.application.port.LedgerPublicationSource
import com.exchange.core.api.trading.infrastructure.aeron.archive.SplitArchiveSource
import com.exchange.core.api.trading.infrastructure.aeron.configuration.SplitTradingConfiguration

class ArchiveLedgerPublicationSource(
    private val configuration: SplitTradingConfiguration,
    private val openSource: () -> SplitArchiveSource,
    private val ledgerOnlyReplay: Boolean = true,
    private val maxTransactionSequences: Int = ArchiveFundsLedgerPublication.DEFAULT_TRANSACTION_SEQUENCES,
    private val openPreencoded: (() -> PreencodedArchiveLedger?)? = null,
) : LedgerPublicationSource {
    init {
        require(openPreencoded == null || ledgerOnlyReplay)
    }

    override val lineage = configuration.fundsLineage
    override val mode =
        when {
            openPreencoded != null -> LedgerPublicationMode.PREENCODED
            maxTransactionSequences != ArchiveFundsLedgerPublication.DEFAULT_TRANSACTION_SEQUENCES -> LedgerPublicationMode.ISOLATED
            else -> LedgerPublicationMode.STANDARD
        }

    override fun open(): LedgerPublicationInput =
        ArchiveLedgerInput(
            openSource(),
            configuration,
            ledgerOnlyReplay,
            maxTransactionSequences,
            openPreencoded,
        )
}
