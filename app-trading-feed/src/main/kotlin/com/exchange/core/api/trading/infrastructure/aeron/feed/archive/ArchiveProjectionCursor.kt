package com.exchange.core.api.trading.infrastructure.aeron.feed.archive

import com.exchange.core.api.trading.infrastructure.aeron.archive.SplitArchiveLeaderUnavailableException
import com.exchange.core.api.trading.infrastructure.aeron.archive.SplitArchiveProjection
import com.exchange.core.api.trading.infrastructure.aeron.archive.SplitArchiveRead
import com.exchange.core.api.trading.infrastructure.aeron.archive.SplitArchiveSource
import com.exchange.core.api.trading.infrastructure.aeron.configuration.SplitTradingConfiguration
import com.exchange.core.api.trading.infrastructure.aeron.feed.MarketProjectionHead
import com.exchange.core.api.trading.infrastructure.aeron.recording.RecordedApplicationFrame
import com.exchange.core.api.trading.infrastructure.recovery.gate.SplitRemoteRecoveryCut
import com.exchange.core.api.trading.infrastructure.recovery.gate.splitRecoveryOrigin
import com.exchange.core.trading.funding.ledger.FundsLedgerBatch
import com.exchange.core.trading.funding.ledger.FundsLedgerRecovery
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingServiceRole
import org.slf4j.Logger

internal class ArchiveProjectionCursor(
    private val configuration: SplitTradingConfiguration,
    private val fundsSource: SplitArchiveSource,
    matchingSources: Map<ClusterLineage, SplitArchiveSource>,
    private val captureRecovery: Boolean,
    private val checkRunning: () -> Unit,
    private val logger: Logger,
) {
    val contexts =
        configuration.topology.fundsManifest.markets
            .associateBy { it.market.marketId.value }
    val streams =
        contexts.mapValues { (_, context) ->
            val marketId = context.market.marketId
            val lineage = configuration.dispatchConfiguration.stream(marketId).matchingLineage
            configuration.forMatching(lineage).matchingConfiguration.resultStream(marketId)
        }
    val matchingArchives =
        matchingSources.mapValues { (lineage, source) ->
            val ownedMarkets = streams.filterValues { it.matchingLineage == lineage }.keys
            MatchingReplayCursor(configuration, lineage, ownedMarkets, source)
        }
    val matchingHeads = contexts.keys.associateWith { MarketProjectionHead() }
    var funds = SplitArchiveProjection(TradingServiceRole.FUNDS, configuration, captureRecoveryFacts = captureRecovery)
        private set
    var fundsRead = SplitArchiveRead(0, false)
        private set
    var admitted = 0L
        private set
    var ledgerThrough = 0L
        private set
    var waitingForKafkaLedger = false
    private var fundsOrigin: String? = null
    val admissions = ArrayDeque<FundsOrderDispatch>()
    val ledger = ArrayDeque<FundsLedgerBatch>()
    val targetVersion = configuration.topology.fundsManifest.configurationVersion
    var configurationAhead = false
        private set
    val protectedMarket get() = matchingHeads.values.single()
    val protectedArchive get() = matchingArchives.values.single()
    val settlementsEmpty get() = matchingHeads.values.all { it.settlements.isEmpty() }

    val queryCaughtUp: Boolean
        get() {
            val archiveCaughtUp =
                fundsRead.caughtUp && funds.isReady && funds.activeConfigurationVersion == targetVersion &&
                    matchingArchives.values.all { archive ->
                        archive.read.caughtUp && archive.projection.isReady &&
                            archive.projection.activeConfigurationVersion == targetVersion
                    }
            return archiveCaughtUp && admissions.isEmpty() && matchingHeads.values.all { it.results.isEmpty() }
        }

    val financeCaughtUp: Boolean get() = ledger.isEmpty() && settlementsEmpty

    fun readFunds(
        cut: SplitRemoteRecoveryCut?,
        balances: ArchiveBalanceProjector,
    ) {
        val previousFunds = fundsRead.position
        val canReadWhileSourcesLag =
            (waitingForKafkaLedger || (matchingArchives.size > 1 && ledger.isEmpty())) &&
                ledger.size < FundsLedgerRecovery.MAX_RETAINED_ENTRIES &&
                ledger.sumOf { it.canonicalBytes } < FundsLedgerRecovery.MAX_RETAINED_BYTES &&
                matchingHeads.values.sumOf { it.settlements.size } < FundsLedgerRecovery.MAX_RETAINED_ENTRIES
        if (admissions.isEmpty() && ((ledger.isEmpty() && settlementsEmpty) || canReadWhileSourcesLag)) {
            checkRunning()
            fundsRead =
                read(fundsSource, previousFunds, cut?.funds?.appliedThrough) { frame ->
                    if (cut != null && fundsOrigin == null) {
                        fundsOrigin = splitRecoveryOrigin(frame)
                        require(cut.fundsOrigin == fundsOrigin) { "자금 Archive와 외부 사본의 시작 기록이 다릅니다" }
                    }
                    val facts = funds.apply(frame)
                    if ((funds.activeConfigurationVersion ?: 0) > targetVersion) {
                        configurationAhead = true
                        return@read
                    }
                    admissions.addAll(facts.admissions)
                    ledger.addAll(facts.ledger)
                    facts.admissions.lastOrNull()?.let { admitted = it.admissionSequence }
                    facts.ledger.lastOrNull()?.let { ledgerThrough = it.sequence }
                    for (entry in facts.settlements) {
                        val head = matchingHeads.getValue(entry.fact.stream.marketId.value)
                        head.settlements.addLast(entry)
                        head.settled = entry.fact.resultSequence
                    }
                }
            balances.observe(ledgerThrough, fundsRead)
        }
    }

    fun readMatching(cut: SplitRemoteRecoveryCut?): Boolean {
        var advanced = false
        for (archive in matchingArchives.values) {
            val markets = archive.markets
            if (markets.all { matchingHeads.getValue(it).results.isEmpty() }) {
                checkRunning()
                val previousPosition = archive.read.position
                try {
                    archive.read =
                        read(archive.source, previousPosition, cut?.matching?.appliedThrough) { frame ->
                            if (cut != null && archive.origin == null) {
                                archive.origin = splitRecoveryOrigin(frame)
                                require(cut.matchingOrigin == archive.origin) { "매칭 Archive와 외부 사본의 시작 기록이 다릅니다" }
                            }
                            for (result in archive.projection.apply(frame).matching) {
                                val market = result.stream.marketId.value
                                if (market !in markets && (archive.projection.activeConfigurationVersion ?: 0) > targetVersion) {
                                    configurationAhead = true
                                    continue
                                }
                                require(market in markets) { "다른 마켓의 매칭 결과를 읽었습니다" }
                                val head = matchingHeads.getValue(market)
                                head.results.addLast(result)
                                head.matched = result.resultSequence
                            }
                        }
                    archive.leaderUnavailable = false
                } catch (failure: SplitArchiveLeaderUnavailableException) {
                    if (matchingArchives.size == 1) throw failure
                    archive.read = archive.read.copy(caughtUp = false)
                    if (!archive.leaderUnavailable) logger.warn("매칭 Archive 리더를 기다립니다: markets={}", markets)
                    archive.leaderUnavailable = true
                }
                advanced = advanced || archive.read.position != previousPosition
            }
        }
        return advanced
    }

    private fun read(
        source: SplitArchiveSource,
        previous: Long,
        protectedThrough: Long?,
        consume: (RecordedApplicationFrame) -> Unit,
    ): SplitArchiveRead =
        if (protectedThrough == null) source.read(previous, consume) else source.readThrough(previous, protectedThrough, consume)

    fun rewind() {
        funds = SplitArchiveProjection(TradingServiceRole.FUNDS, configuration, captureRecoveryFacts = captureRecovery)
        matchingArchives.values.forEach { it.rewind() }
        matchingHeads.values.forEach { head ->
            head.results.clear()
            head.settlements.clear()
            head.matched = 0
            head.settled = 0
        }
        fundsRead = SplitArchiveRead(0, false)
        admitted = 0
        ledgerThrough = 0
        waitingForKafkaLedger = false
        fundsOrigin = null
        admissions.clear()
        ledger.clear()
    }
}
