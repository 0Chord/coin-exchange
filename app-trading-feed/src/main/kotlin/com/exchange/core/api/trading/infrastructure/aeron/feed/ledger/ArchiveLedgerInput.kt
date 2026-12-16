package com.exchange.core.api.trading.infrastructure.aeron.feed.ledger

import com.exchange.core.api.ledger.stream.application.port.LedgerPublicationInput
import com.exchange.core.api.ledger.stream.application.port.LedgerReplay
import com.exchange.core.api.ledger.stream.application.port.LedgerReplayTarget
import com.exchange.core.api.trading.infrastructure.aeron.archive.SplitArchiveSource
import com.exchange.core.api.trading.infrastructure.aeron.configuration.SplitTradingConfiguration
import java.util.concurrent.Executors

internal class ArchiveLedgerInput(
    private val source: SplitArchiveSource,
    private val configuration: SplitTradingConfiguration,
    private val ledgerOnlyReplay: Boolean,
    private val maxTransactionSequences: Int,
    private val openPreencoded: (() -> PreencodedArchiveLedger?)?,
) : LedgerPublicationInput {
    override fun withReplay(
        target: LedgerReplayTarget,
        consume: (LedgerReplay) -> Unit,
    ) {
        val prefetch = Executors.newSingleThreadExecutor { action -> Thread(action, "kafka-ledger-archive") }
        var cache: PreencodedArchiveLedger? = null
        try {
            cache = openPreencoded?.invoke()
            val publication =
                ArchiveFundsLedgerPublication(
                    source,
                    configuration,
                    target,
                    prefetchExecutor = prefetch,
                    ledgerOnlyReplay = ledgerOnlyReplay,
                    maxTransactionSequences = maxTransactionSequences,
                    preencoded = cache,
                    publishPreencoded =
                        cache?.let { active ->
                            { frames -> target.publishPreencoded(frames, active::checkUsable) }
                        },
                    checkActive = target::ensureActive,
                )
            consume(publication)
        } finally {
            try {
                prefetch.shutdownNow()
                prefetch.close()
            } finally {
                cache?.close()
            }
        }
    }

    override fun close() = source.close()
}
