package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.trading.infrastructure.aeron.bootstrap.DevelopmentSplitTradingNode
import com.exchange.core.api.trading.infrastructure.aeron.cluster.FundsArchiveCapture
import com.exchange.core.api.trading.infrastructure.aeron.cluster.SplitTradingClusterAdapter
import com.exchange.core.api.trading.infrastructure.aeron.configuration.SplitClusterIds
import com.exchange.core.api.trading.infrastructure.aeron.configuration.SplitTradingConfiguration
import com.exchange.core.api.trading.infrastructure.aeron.delivery.results.MatchingResultDeliveryAgent
import com.exchange.core.api.trading.infrastructure.aeron.identity.BoundedExecutionIdentity
import com.exchange.core.api.trading.infrastructure.aeron.settings.SplitClusterSettings
import com.exchange.core.api.trading.infrastructure.aeron.settings.SplitTradingNodeSettings
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitOrderDeliveryClient
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitOrderDeliveryEndpoint
import com.exchange.core.api.trading.infrastructure.codec.admission.DevelopmentBalanceCommandPayload
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingCommand
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCommand
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryReply
import com.exchange.core.api.trading.infrastructure.codec.result.CompactGtcProofFixture
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec
import com.exchange.core.api.trading.infrastructure.history.snapshot.BoundedTradingStateCodec
import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.fee.FeeProductType
import com.exchange.core.fee.FeeRate
import com.exchange.core.fee.FeeTier
import com.exchange.core.fee.MakerTakerFeeRates
import com.exchange.core.fee.TradingFeePolicySnapshot
import com.exchange.core.ledger.opening.OpeningBalance
import com.exchange.core.market.MarketDefinition
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.trading.policy.PolicyCodec
import com.exchange.core.trading.request.AdmissionReceipt
import com.exchange.core.trading.request.OrderIntent
import com.exchange.core.trading.request.RequestToken
import com.exchange.core.trading.request.execution.TradingLifecycle
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingClusterManifest
import com.exchange.core.trading.request.topology.TradingMarketContext
import com.exchange.core.trading.request.topology.TradingResourceLimits
import com.exchange.core.trading.request.topology.TradingServiceRole
import io.aeron.Image
import io.aeron.cluster.service.ClientSession
import io.aeron.cluster.service.Cluster
import io.aeron.cluster.service.ClusteredService
import io.aeron.driver.MediaDriver
import io.aeron.driver.ThreadingMode
import io.aeron.logbuffer.Header
import org.agrona.DirectBuffer
import org.agrona.concurrent.BackoffIdleStrategy
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.TreeMap
import java.util.TreeSet
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport

/** Local comparison only. The decorator inspects financial state solely after an explicit untimed checkpoint. */
private val comparisonJson = jacksonObjectMapper()
private val comparisonControl = Path.of(System.getenv("FUNDING_CONTROL_DIRECTORY") ?: "/control")
private const val MAKER_QUANTITY = 1_000_000_000_000L
private const val TAKER_FUNDS = 1_000_000_000_000L
private const val TAKER_COUNT = 16
private val comparisonMarket = MarketId("BTC-USDT")

@Volatile private var comparisonCapture: String? = null

@Volatile private var comparisonDiagnosticCapture: String? = null

private fun comparisonWrite(
    name: String,
    value: Any,
) {
    writeBoundedHttpArtifact(comparisonControl.resolve(name), comparisonJson.writeValueAsBytes(value), replaceExisting = true)
}

private class ComparisonService(
    private val delegate: SplitTradingClusterAdapter,
    private val settings: SplitTradingNodeSettings,
    private val settlementProbe: ComparisonSettlementProbe? = null,
    private val proof: CompactGtcProofFixture?,
    private val callbacks: ClusteredService = delegate,
    private val writeFactsOnlyCheckpoint: ((String) -> Unit)? = null,
) : ClusteredService by callbacks {
    private lateinit var cluster: Cluster
    private var checkpoint: String? = null
    private var diagnosticCheckpoint: String? = null
    private var compactFokResultBatches = 0L
    private val resultFrameCounts = LongArray(64)
    private val orderFrameCounts = LongArray(256)
    private val orderFrameBytes = LongArray(256)
    private var compactPolicyRows = 0L

    override fun onStart(
        cluster: Cluster,
        snapshotImage: Image?,
    ) {
        this.cluster = cluster
        callbacks.onStart(cluster, snapshotImage)
    }

    override fun onNewLeadershipTermEvent(
        leadershipTermId: Long,
        logPosition: Long,
        timestamp: Long,
        termBaseLogPosition: Long,
        leaderMemberId: Int,
        logSessionId: Int,
        timeUnit: TimeUnit,
        appVersion: Int,
    ) {
        callbacks.onNewLeadershipTermEvent(
            leadershipTermId,
            logPosition,
            timestamp,
            termBaseLogPosition,
            leaderMemberId,
            logSessionId,
            timeUnit,
            appVersion,
        )
    }

    override fun onSessionMessage(
        session: ClientSession?,
        timestamp: Long,
        buffer: DirectBuffer,
        offset: Int,
        length: Int,
        header: Header,
    ) {
        callbacks.onSessionMessage(session, timestamp, buffer, offset, length, header)
        if (settings.role == TradingServiceRole.FUNDS && settings.configuration.compactResultBatchEnabled && length >= 12 &&
            buffer.getShort(offset, ByteOrder.LITTLE_ENDIAN).toInt() == 89 &&
            buffer.getShort(offset + 4, ByteOrder.LITTLE_ENDIAN).toInt() == 1
        ) {
            val flags = buffer.getShort(offset + 6, ByteOrder.LITTLE_ENDIAN).toInt()
            if (flags in resultFrameCounts.indices) resultFrameCounts[flags]++
            if (flags == 16 || flags == 17) compactFokResultBatches++
        }
        if (settings.role == TradingServiceRole.MATCHING && length > SplitOrderDeliveryCodec.HEADER_BYTES &&
            buffer.getShort(offset + 2, ByteOrder.LITTLE_ENDIAN).toInt() == 1 &&
            buffer.getShort(offset + 4, ByteOrder.LITTLE_ENDIAN).toInt() == 88
        ) {
            val kind = buffer.getByte(offset + 7).toInt() and 255
            orderFrameCounts[kind]++
            orderFrameBytes[kind] += length.toLong()
            if (kind == 0x43) compactPolicyRows += (buffer.getByte(offset + SplitOrderDeliveryCodec.HEADER_BYTES).toInt() and 255).toLong()
        }
        val requested = comparisonCapture
        if (requested != null && requested != checkpoint && delegate.lifecycle == TradingLifecycle.RUNNING) {
            checkpoint = requested
            capture(requested)
        }
    }

    override fun doBackgroundWork(nowNs: Long): Int {
        val work = callbacks.doBackgroundWork(nowNs)
        val requested = comparisonDiagnosticCapture
        if (requested != null && requested != diagnosticCheckpoint && delegate.lifecycle == TradingLifecycle.RUNNING) {
            diagnosticCheckpoint = requested
            capture(requested, diagnostic = true)
        }
        return work
    }

    private fun capture(
        token: String,
        diagnostic: Boolean = false,
    ) {
        val common =
            linkedMapOf<String, Any?>(
                "token" to token,
                "memberId" to settings.transport.memberId,
                "role" to settings.role,
                "clusterRole" to cluster.role(),
                "logPosition" to cluster.logPosition(),
            )
        if (settings.role == TradingServiceRole.FUNDS) {
            val saved = checkNotNull(SplitServiceInspection.funds(delegate)).fundsRecoveryState()
            if (System.getenv("COMPARISON_POLICY_MODE") != null) {
                val release = saved.financial.policySnapshot?.release
                common["policyVersion"] = release?.version
                common["releaseHash"] = release?.let { PolicyCodec.hash(PolicyCodec.encodeRelease(it)) }
                val maker = saved.approvalInputs.single()
                common["makerReleaseHash"] = maker.context.stamp?.releaseHash
                common["resultFrameCounts"] = resultFrameCounts.withIndex().filter { it.value > 0 }.associate { it.index to it.value }
            }
            common["balances"] =
                saved.financial.balances.map {
                    mapOf(
                        "user" to it.userId.value,
                        "asset" to it.assetId.value,
                        "available" to it.available.value,
                        "hold" to it.hold.value,
                    )
                }
            common["feeRevenue"] = saved.financial.feeRevenueByAsset.mapKeys { it.key.value }
            common["assetTotals"] = saved.assetTotals.mapKeys { it.key.value }
            common["lastAdmission"] = saved.financial.lastAdmissionSequence
            common["executedThrough"] =
                saved.financial.markets
                    .single()
                    .executedThrough
            common["pending"] =
                saved.financial.markets
                    .single()
                    .pendingAdmissionSequences.size
            common["dispatchEntries"] = saved.dispatch.dispatchEntries
            common["activeOrders"] = saved.dispatch.activeOrders
            common["settledThrough"] = checkNotNull(saved.results).streams.single().resultThrough
            common["compactFokResultBatches"] = compactFokResultBatches
            common["compactGtcProofRows"] = (proof?.provenRows ?: 0L)
        } else {
            val saved = checkNotNull(SplitServiceInspection.matching(delegate)).recoveryState()
            common["orderFrameCounts"] = orderFrameCounts.withIndex().filter { it.value > 0 }.associate { it.index to it.value }
            common["orderFrameBytes"] = orderFrameBytes.withIndex().filter { it.value > 0 }.associate { it.index to it.value }
            common["compactPolicyRows"] = compactPolicyRows
            common["orders"] =
                saved.matching.markets.flatMap { it.orders }.map {
                    mapOf("side" to it.side, "remainingQuantity" to it.remainingQuantity.value)
                }
            val market = saved.matching.markets.singleOrNull()
            common["lastEngineSequence"] = market?.lastEngineSequence ?: 0
            common["appliedThrough"] = saved.streams.single().appliedThrough
            common["resultIssued"] = saved.streams.single().resultIssued
            common["fundsSettledThrough"] = saved.streams.single().fundsSettledThrough
            common["resultEntries"] = saved.resultEntries
        }
        if (settlementProbe != null) common["settlementProbe"] = settlementProbe.snapshot()
        if (!diagnostic) writeFactsOnlyCheckpoint?.invoke(token)
        val prefix = if (diagnostic) "diagnostic-" else ""
        comparisonWrite("${prefix}checkpoint-${settings.role.name.lowercase()}${settings.transport.memberId}.json", common)
    }
}

private fun comparisonNode() {
    val settings = SplitClusterSettings().node()
    val boot = UUID.randomUUID().toString()
    val probe = if (System.getenv("SETTLEMENT_PROBE") == "true") ComparisonSettlementProbe() else null
    val resultFactory: ((SplitTradingClusterAdapter) -> MatchingResultDeliveryAgent)? =
        if (probe == null) null else { source -> probe.agent(settings, source) }
    val fundsSharedNetworkDriver = System.getenv("COMPARISON_FUNDS_SHARED_NETWORK_DRIVER")?.toBooleanStrict() ?: false
    val compactGtcResultProof = System.getenv("COMPARISON_COMPACT_GTC_RESULT_PROOF")?.toBooleanStrict() ?: false
    require(!compactGtcResultProof || (settings.role == TradingServiceRole.FUNDS && settings.configuration.compactResultBatchEnabled))
    val proof = if (compactGtcResultProof) CompactGtcProofFixture() else null
    val liveRing = comparisonFollowerRing(settings, boot)
    val factsOnly = System.getenv("COMPARISON_FUNDS_LEDGER_FACTS_ONLY")?.toBooleanStrict() ?: false
    if (factsOnly) {
        require(liveRing == null && settings.role == TradingServiceRole.FUNDS && settings.transport.memberId == 2)
        require(settings.resultDeliveryEnabled && settings.configuration.archiveQueryEnabled && settings.configuration.directResultReads)
    }
    val deferSingleFill = System.getenv("COMPARISON_FUNDS_DEFER_SINGLE_FILL")?.toBooleanStrict() ?: false
    require(!deferSingleFill || liveRing != null)
    val reuseSettlementPostings = System.getenv("COMPARISON_FUNDS_REUSE_SETTLEMENT_POSTINGS")?.toBooleanStrict() ?: false
    require(!reuseSettlementPostings || (liveRing != null && !deferSingleFill))
    val capture =
        if (factsOnly) {
            FollowerFundsLedgerCapture(factsOnly = true)
        } else {
            liveRing?.let {
                FollowerFundsLedgerCapture(it, deferSingleFill = deferSingleFill, reuseSettlementPostings = reuseSettlementPostings)
            }
        }
    val node =
        DevelopmentSplitTradingNode.start(
            settings,
            serviceDecorator = { adapter ->
                if (factsOnly) {
                    val observation = checkNotNull(capture)
                    ComparisonService(adapter, settings, probe, proof, callbacks = observation.decorate(adapter, adapter)) { token ->
                        comparisonWrite("follower-ledger-facts-only.json", observation.factsOnlyCheckpoint(boot, token))
                    }
                } else {
                    val writeDeferred =
                        if (deferSingleFill) {
                            { token: String ->
                                val observation = checkNotNull(capture)
                                comparisonWrite(
                                    "follower-ledger-deferred.json",
                                    mapOf(
                                        "captureToken" to token,
                                        "bootId" to boot,
                                        "deferredSingleFills" to observation.deferredSingleFills,
                                        "invalidated" to observation.invalidated,
                                    ),
                                )
                            }
                        } else {
                            null
                        }
                    val service = ComparisonService(adapter, settings, probe, proof, writeFactsOnlyCheckpoint = writeDeferred)
                    capture?.decorate(service, adapter) ?: service
                }
            },
            resultDeliveryFactory = resultFactory,
            fundsSharedNetworkDriver = fundsSharedNetworkDriver,
            fundsCapture = capture?.facts?.let(FundsArchiveCapture::withLiveDispatch),
            resultCodec = proof?.codec ?: SplitResultDeliveryCodec(settings.configuration.genesisConfiguration.inputContractVersion),
        )
    liveRing?.start()
    liveRing.use {
        node.use {
            Runtime.getRuntime().addShutdownHook(Thread(node::close))
            var captureToken: String? = null
            var role: Cluster.Role? = null
            var factsReady = !factsOnly
            while (!node.isClosed && node.error == null) {
                if (!factsReady && node.role == Cluster.Role.FOLLOWER) {
                    val observation = checkNotNull(capture)
                    check(observation.invalidated == null) { "funds2 facts capture was invalidated: ${observation.invalidated}" }
                    observation.readyFactsTerm()?.let { term ->
                        comparisonWrite(
                            "follower-ledger-facts-ready.json",
                            mapOf("memberId" to 2, "leaderId" to 1, "term" to term, "bootId" to boot),
                        )
                        factsReady = true
                    }
                }
                val captureFile = comparisonControl.resolve("capture-request")
                if (Files.exists(captureFile)) {
                    val value = Files.readString(captureFile)
                    if (value != captureToken) {
                        captureToken = value
                        comparisonCapture = value
                        liveRing?.let { comparisonWrite("follower-ledger-ring-producer.json", it.snapshot()) }
                    }
                }
                val diagnosticFile = comparisonControl.resolve("diagnostic-capture-request")
                if (Files.exists(diagnosticFile)) comparisonDiagnosticCapture = Files.readString(diagnosticFile)
                if (role != node.role ||
                    !Files.exists(comparisonControl.resolve("runtime-${settings.role.name.lowercase()}${settings.transport.memberId}.json"))
                ) {
                    role = node.role
                    comparisonWrite(
                        "runtime-${settings.role.name.lowercase()}${settings.transport.memberId}.json",
                        mapOf(
                            "memberId" to settings.transport.memberId,
                            "role" to settings.role,
                            "clusterRole" to role,
                            "bootId" to boot,
                            "pid" to ProcessHandle.current().pid(),
                            "storageLevels" to node.storageLevels,
                            "driverThreadingMode" to node.driverThreadingMode.name,
                            "compactGtcResultProof" to (proof != null),
                            "reuseSettlementPostings" to (capture?.facts?.reusesSettlementPostings == true),
                            "resultIdSizeWithoutString" to true,
                            "jdk" to System.getProperty("java.version"),
                            "members" to settings.transport.members,
                            "artifactSha256" to BoundedExecutionIdentity.artifactSha256,
                            "schemaSha256" to BoundedExecutionIdentity.schemaSha256,
                            "topologySha256" to settings.configuration.resultTopologySha256,
                        ),
                    )
                }
                Thread.sleep(25)
            }
            node.error?.let { throw IllegalStateException("comparison node failed", it) }
        }
    }
}

private fun comparisonFollowerRing(
    settings: SplitTradingNodeSettings,
    boot: String,
): ComparisonFollowerLedgerRing? {
    val enabled = System.getenv("COMPARISON_FUNDS_LEDGER_RING")?.toBooleanStrict() ?: false
    val nonce = System.getenv("COMPARISON_FUNDS_LEDGER_RING_NONCE")
    val recordQueueBursts = System.getenv("COMPARISON_FUNDS_LEDGER_RING_BURST_DIAGNOSTICS")?.toBooleanStrict() ?: false
    val queueCapacity = System.getenv("COMPARISON_FUNDS_LEDGER_APPLIED_QUEUE_CAPACITY")
    if (!enabled) {
        require(nonce == null && !recordQueueBursts && queueCapacity == null) { "follower-ring settings require an explicit opt-in" }
        return null
    }
    require(settings.role == TradingServiceRole.FUNDS && settings.transport.memberId == 2)
    require(settings.resultDeliveryEnabled && settings.configuration.archiveQueryEnabled && settings.configuration.directResultReads)
    val runNonce = UUID.fromString(requireNotNull(nonce))
    require(runNonce.toString() == nonce) { "expected a canonical follower-ring nonce" }
    return ComparisonFollowerLedgerRing(
        settings.configuration,
        comparisonControl,
        runNonce,
        boot,
        recordQueueBursts,
        appliedQueueCapacity = queueCapacity?.toInt() ?: 256,
        writeMarker = ::comparisonWrite,
    )
}

private fun requireFollowerRingClaim(
    nonce: String,
    configuration: SplitTradingConfiguration,
) {
    require(UUID.fromString(nonce).toString() == nonce)
    val ready = comparisonJson.readTree(Files.readAllBytes(comparisonControl.resolve("follower-ledger-ring-ready.json")))
    val claim = comparisonJson.readTree(Files.readAllBytes(comparisonControl.resolve("follower-ledger-ring-claimed.json")))
    val runtime = comparisonJson.readTree(Files.readAllBytes(comparisonControl.resolve("runtime-funds2.json")))
    check(!Files.exists(comparisonControl.resolve("follower-ledger-ring-failed.json")))
    check(
        ready.required("scopeSha256").asText() == followerLedgerRingScope(configuration) &&
            ready.required("leaderId").intValue() == 1 && ready.required("memberId").intValue() == 2 &&
            ready.required("term").longValue() >= 0L && ready.required("nonce").asText() == nonce &&
            ready.required("bindingName").asText() == "follower-ledger-ready-ring.bin" &&
            runtime.required("clusterRole").asText() == "FOLLOWER" && ready.required("bootId") == runtime.required("bootId") &&
            listOf("nonce", "term", "memberId", "leaderId", "bootId").all { ready.required(it) == claim.required(it) },
    ) { "follower ledger ring was not claimed for the current comparison boot" }
}

private fun comparisonSetup() {
    Files.createDirectories(comparisonControl)
    val context =
        TradingMarketContext(
            MarketDefinition(comparisonMarket, AssetId("BTC"), AssetId("USDT"), 0, marketOrderProtectionBps = 1_000),
            TradingFeePolicySnapshot(FeeProductType.SPOT, FeeTier.NORMAL, 1, MakerTakerFeeRates(FeeRate(10_000), FeeRate(10_000))),
            0,
        )
    val manifest =
        TradingClusterManifest(
            ClusterLineage(226, 1),
            "market-comparison-226",
            BoundedExecutionIdentity.artifactSha256,
            BoundedExecutionIdentity.schemaSha256,
            1,
            listOf(context),
            TradingResourceLimits(
                maxAccounts = 32,
                channelsPerAccount = 1,
                maxChannels = 32,
                requestWindow = 4096,
                maxInboxEntries = 32768,
                maxActiveOrders = 2048,
                maxPendingOrders = 1024,
                maxMarketActiveOrders = 2048,
                maxMarketPendingOrders = 1024,
                maxBalanceKeys = 64,
                maxPreparations = 32,
                maxMarkets = 1,
                maxAssets = 2,
            ),
            configuredAssetScales =
                if (System.getenv("COMPARISON_POLICY_MODE") != null) mapOf(context.market.quoteAssetId to 0) else emptyMap(),
        )
    val configuration = SplitClusterSettings(System.getenv()).configuration(manifest)
    configuration.requireResultDeliveryCompatible()
    if (System.getenv("COMPARISON_POLICY_MODE") == "published") ComparisonPolicy(manifest, configuration).sign(comparisonControl)
    Files.write(comparisonControl.resolve("manifest.bin"), BoundedTradingStateCodec().encodeManifest(manifest))
}

private class ComparisonHistogram {
    private val bins = LongArray(1_200_001)
    private var total = 0L
    private var overflow = 0L

    fun record(ns: Long) {
        val bin = ns / 100_000
        if (bin <= bins.lastIndex) bins[bin.toInt()]++ else overflow++
        total++
    }

    fun result(): Map<String, Any?> {
        fun percentile(p: Double): Double? {
            if (total == 0L) return 0.0
            val target = kotlin.math.ceil(total * p).toLong()
            var observed = 0L
            for (i in bins.indices) {
                observed += bins[i]
                if (observed >= target) return (i + 1) / 10.0
            }
            return null
        }
        return mapOf(
            "samples" to total,
            "p95UpperMs" to percentile(.95),
            "p99UpperMs" to percentile(.99),
            "resolutionMs" to .1,
            "overflowSamples" to overflow,
        )
    }
}

private data class ComparisonAttempt(
    val user: Int,
    val sequence: Long,
    val started: Long,
) {
    var published = false
}

private class ComparisonMinute {
    var issued = 0L
    var accepted = 0L
    var settled = 0L
}

private fun comparisonLoad(
    kind: String,
    warmupOrders: Int,
    measureOrders: Int,
    outstanding: Int = 1024,
    ackEvery: Int = 256,
    httpUrl: String? = null,
    backendUrls: List<String> = emptyList(),
    durationSeconds: Int = 0,
    targetRate: Int = 0,
    pendingResponseHeadroom: Int = 0,
) {
    require(outstanding in 1..1024)
    val fokKinds = setOf("LIMIT_FOK_BUY", "LIMIT_FOK_SELL", "LIMIT_FOK_BUY_INSUFFICIENT")
    val existingKinds = setOf("GTC", "GTC_SELL", "LIMIT_IOC_BUY", "LIMIT_IOC_SELL", "MIXED_LIMIT_BUY", "MARKET_BUY", "MARKET_SELL")
    require(kind in existingKinds || kind in fokKinds)
    val env = System.getenv()
    val phaseTimeout = env["COMPARISON_TIMEOUT_SECONDS"]?.toLong() ?: 120L
    require(phaseTimeout in 1..120)
    val warmupTimeout = env["COMPARISON_WARMUP_TIMEOUT_SECONDS"]?.toLong() ?: phaseTimeout
    require(warmupTimeout in 1..600)
    require(warmupOrders > 0 && durationSeconds in 0..3600)
    require((durationSeconds > 0 && measureOrders == 0 && httpUrl == null) || (durationSeconds == 0 && measureOrders > 0))
    require(targetRate in 0..1_000_000 && (targetRate == 0 || durationSeconds > 0))
    require(pendingResponseHeadroom == 0 || (pendingResponseHeadroom == 128 && durationSeconds > 0))
    val admissionBatchEnabled = env["COMPARISON_ADMISSION_BATCH"] == "true"
    val batchAdmissionReplies = env["COMPARISON_BATCH_ADMISSION_REPLIES"] == "true"
    val includeSettlementProgress = env["COMPARISON_ADMISSION_SETTLEMENT_PROGRESS"] == "true"
    val progressOnlyWhenPending = env["COMPARISON_PROGRESS_ONLY_WHEN_PENDING"] == "true"
    val producerIdleBackoff = env["COMPARISON_PRODUCER_IDLE_BACKOFF"] == "true"
    require(!batchAdmissionReplies || admissionBatchEnabled)
    require(!includeSettlementProgress || batchAdmissionReplies)
    val manifest = BoundedTradingStateCodec().decodeManifest(Files.readAllBytes(comparisonControl.resolve("manifest.bin")))
    val configuration = SplitClusterSettings(env).configuration(manifest)
    val policyMode = env["COMPARISON_POLICY_MODE"]
    val policy = if (policyMode == "published") ComparisonPolicy(manifest, configuration) else null
    var verifiedReceipts = 0L

    fun verifyReceipt(receipt: AdmissionReceipt) {
        if (policyMode == null) return
        if (policy == null) check(receipt.stamp == null) else policy.verify(receipt)
        verifiedReceipts++
    }

    env["COMPARISON_EXPECT_FUNDS_LEDGER_RING_NONCE"]?.let { requireFollowerRingClaim(it, configuration) }
    val compactGtcAdmission64 = env["COMPARISON_COMPACT_GTC_ADMISSION_64"] == "true"
    require(!compactGtcAdmission64 || configuration.compactGtcAdmission64Enabled)
    val measureAdmissionWire = env["COMPARISON_ADMISSION_WIRE_METRICS"] == "true"
    require(!compactGtcAdmission64 || (kind in setOf("GTC", "GTC_SELL") && includeSettlementProgress))
    val admissionBatchWidth = if (compactGtcAdmission64) SplitOrderDeliveryCodec.COMPACT_GTC_ADMISSION_ENTRIES else 32
    val market = kind == "MARKET_BUY" || kind == "MARKET_SELL"
    val marketAdmissionBatch = market && admissionBatchEnabled
    require(!marketAdmissionBatch || configuration.compactMarketBatchesEnabled)
    val sell = kind in setOf("MARKET_SELL", "GTC_SELL", "LIMIT_IOC_SELL", "LIMIT_FOK_SELL")
    val limitFok = kind in fokKinds
    val insufficient = kind == "LIMIT_FOK_BUY_INSUFFICIENT"
    val makerQuantity = if (insufficient) 2L else MAKER_QUANTITY
    val takerQuantity = if (insufficient) 3L else 1L
    val users = (0 until TAKER_COUNT).map { UserId("taker$it") }
    val maker = UserId("maker")
    val clientDriverRoot = Path.of(env["COMPARISON_CLIENT_DRIVER_ROOT"] ?: "/dev/shm")
    val clientHost = env["COMPARISON_CLIENT_HOST"] ?: "client"
    MediaDriver
        .launch(
            MediaDriver
                .Context()
                .aeronDirectoryName(clientDriverRoot.resolve("comparison-client-${UUID.randomUUID()}").toString())
                .dirDeleteOnStart(false)
                .dirDeleteOnShutdown(true)
                .threadingMode(ThreadingMode.SHARED),
        ).use { driver ->
            fun endpoint(matching: Boolean) =
                SplitOrderDeliveryEndpoint(
                    driver.aeronDirectoryName(),
                    requireNotNull(env[if (matching) "SPLIT_MATCHING_INGRESS" else "SPLIT_FUNDS_INGRESS"]),
                    "$clientHost:0",
                    if (matching) SplitClusterIds.DEFAULT_MATCHING else SplitClusterIds.FUNDS,
                    2,
                )
            SplitOrderDeliveryClient(endpoint(false), 60_000).use { control ->
                SplitOrderDeliveryClient(endpoint(true), 60_000).use { matching ->
                    for (client in listOf(control, matching)) {
                        check(
                            client.request(SplitOrderDeliveryCommand.InitializeRole(configuration.topologySha256)).code in
                                setOf("INITIALIZED", "ALREADY_INITIALIZED"),
                        )
                    }
                }
                policy?.publish(control, comparisonControl)
                for ((index, user) in (users + maker).withIndex()) {
                    val asset = if ((user == maker) == sell) AssetId("USDT") else AssetId("BTC")
                    // The buy maker reserves 101 units per coin including the fee limit.
                    val amount = if (user == maker && sell) 101 * makerQuantity else TAKER_FUNDS
                    val funding =
                        DevelopmentBalanceCommandPayload(
                            OpeningBalance("opening-$index", user, asset, Amount(amount)),
                            "opening-ledger-$index",
                            Instant.parse("2026-12-01T00:00:00Z"),
                        )
                    check(control.request(SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Funding(funding))).code == "PREPARED")
                    check(control.request(SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Rotate(user, 0, 0))).control?.epoch == 1L)
                }
                val makerIntent =
                    OrderIntent(
                        comparisonMarket,
                        1,
                        if (sell) Side.BUY else Side.SELL,
                        OrderType.LIMIT,
                        TimeInForce.GTC,
                        Price(100),
                        Quantity(makerQuantity),
                        expectedMarketRevision = policy?.marketRevision,
                        expectedMemberRevision = policy?.memberRevision,
                    )
                val makerReply =
                    control.request(
                        SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Admit(RequestToken(maker, 0, 1, 1), makerIntent)),
                    )
                check(makerReply.code == "ACCEPTED") { makerReply }
                verifyReceipt(checkNotNull(makerReply.control?.admission))
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
                while (true) {
                    val progress =
                        control
                            .request(SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Progress))
                            .control!!
                            .markets
                            .single()
                    if (progress.settledResultThrough == 1L) break
                    check(System.nanoTime() < deadline)
                    Thread.sleep(1)
                }
            }
            if (httpUrl != null) {
                comparisonHttpLoad(httpUrl, backendUrls, warmupOrders, measureOrders, outstanding, ::endpoint)
                return
            }
            val nextSequences = LongArray(TAKER_COUNT) { 1L }
            val completed = LongArray(TAKER_COUNT)
            val acked = LongArray(TAKER_COUNT)
            val completedGaps = Array(TAKER_COUNT) { TreeSet<Long>() }
            val totalByUser = LongArray(TAKER_COUNT)
            val lastReceiptSequences = LongArray(TAKER_COUNT)
            val lastReceipts = arrayOfNulls<AdmissionReceipt>(TAKER_COUNT)
            val standardIntent =
                OrderIntent(
                    comparisonMarket,
                    1,
                    if (sell) Side.SELL else Side.BUY,
                    if (market) OrderType.MARKET else OrderType.LIMIT,
                    when {
                        market -> TimeInForce.IOC
                        limitFok -> TimeInForce.FOK
                        else -> TimeInForce.GTC
                    },
                    if (market) null else Price(100),
                    if (kind == "MARKET_BUY") null else Quantity(takerQuantity),
                    if (kind == "MARKET_BUY") Amount(101) else null,
                    expectedMarketRevision = policy?.marketRevision,
                    expectedMemberRevision = policy?.memberRevision,
                )
            val limitIocIntent = if (market) null else standardIntent.copy(timeInForce = TimeInForce.IOC)
            val limitIocUsers =
                BooleanArray(TAKER_COUNT) { user ->
                    kind == "LIMIT_IOC_BUY" || kind == "LIMIT_IOC_SELL" || (kind == "MIXED_LIMIT_BUY" && user % 2 == 1)
                }

            fun admission(
                user: Int,
                sequence: Long,
            ): SplitOrderDeliveryCommand.Control {
                val token = RequestToken(users[user], 0, 1, sequence)
                val command =
                    if (limitIocUsers[user]) {
                        BoundedTradingCommand.Admit(token, checkNotNull(limitIocIntent), allowLimitIoc = true)
                    } else {
                        BoundedTradingCommand.Admit(token, standardIntent, allowLimitFok = limitFok)
                    }
                return SplitOrderDeliveryCommand.Control(command)
            }

            fun limitIocAccepted(): Long = totalByUser.indices.filter { limitIocUsers[it] }.sumOf { totalByUser[it] }

            var correlation = 1_000_000L
            var frontier = 1L
            val allPhases = mutableListOf<Map<String, Any>>()

            fun phase(
                name: String,
                targetOrders: Int,
                seconds: Int = 0,
            ) {
                val timed = seconds > 0
                val limitIocBefore = limitIocAccepted()
                val headroom = if (timed) pendingResponseHeadroom else 0
                val producerLimit = outstanding + headroom
                val minuteNs = TimeUnit.MINUTES.toNanos(1)
                val minutes = Array((seconds + 59) / 60) { ComparisonMinute() }
                val pending = HashMap<Long, ComparisonAttempt>()
                val retries = ArrayDeque<ComparisonAttempt>()
                val accepted = TreeMap<Long, ComparisonAttempt>()
                val admissionLatency = ComparisonHistogram()
                val settlementLatency = ComparisonHistogram()
                val drainAdmissionLatency = if (timed) ComparisonHistogram() else null
                val drainSettlementLatency = if (timed) ComparisonHistogram() else null
                val codes = sortedMapOf<String, Long>()
                val producerIdle = if (producerIdleBackoff) BackoffIdleStrategy(10, 5, 1_000, 20_000) else null
                val process = ProcessHandle.current()
                var admissions = 0L
                var settlements = 0L
                var transportBackpressure = 0L
                var admissionBatches = 0L
                var compactGtcAdmissionBatches = 0L
                var singleAdmissionFrames = 0L
                var singleAdmissionBytes = 0L
                var sharedAdmissionBytes = 0L
                var compactAdmissionBytes = 0L
                val countSingleBytes: ((Int) -> Unit)? = if (measureAdmissionWire) ({ singleAdmissionBytes += it }) else null
                val countSharedBytes: ((Int) -> Unit)? = if (measureAdmissionWire) ({ sharedAdmissionBytes += it }) else null
                val countCompactBytes: ((Int) -> Unit)? = if (measureAdmissionWire) ({ compactAdmissionBytes += it }) else null
                var createdOrders = 0L
                var issuedOrders = 0L
                var discardedAtStop = 0
                var lastAdmissionNs = 0L
                var lastSettlementNs = 0L
                var progressCorrelation: Long? = null
                var lastProgress = 0L
                var lastPushedAdvance = 0L
                val progressTimeoutNs = TimeUnit.MILLISECONDS.toNanos(250)
                var progressOffers = 0L
                var progressReplies = 0L
                var progressTimeouts = 0L
                var maxBacklog = 0
                var admissionBacklogAtStop = 0
                var settlementBacklogAtStop = 0
                var start = 0L
                var startEpochMillis = 0L
                var end = Long.MAX_VALUE
                var drainDeadline = Long.MAX_VALUE
                var stopped = false
                var clientCpuNs: Long? = null
                val acknowledgements = ArrayDeque<Pair<Long, BoundedTradingCommand.Acknowledge>>()

                fun published(
                    attempt: ComparisonAttempt,
                    at: Long,
                ) {
                    if (timed && !attempt.published) {
                        check(at < end)
                        attempt.published = true
                        issuedOrders++
                        minutes[((at - start) / minuteNs).toInt()].issued++
                    }
                }

                fun observeSettlements(
                    through: Long,
                    now: Long,
                ) {
                    frontier = maxOf(frontier, through)
                    while (accepted.isNotEmpty() && accepted.firstKey() <= frontier) {
                        val observed = accepted.pollFirstEntry().value
                        settlements++
                        lastSettlementNs = now
                        if (!timed || now < end) {
                            settlementLatency.record(now - observed.started)
                            if (timed) minutes[((now - start) / minuteNs).toInt()].settled++
                        } else {
                            checkNotNull(drainSettlementLatency).record(now - observed.started)
                        }
                    }
                }

                var pushedProgressReplies = 0L
                lateinit var client: SplitOrderDeliveryClient
                client =
                    SplitOrderDeliveryClient(endpoint(false), 60_000, onReply = { reply: SplitOrderDeliveryReply ->
                        val now = System.nanoTime()
                        if (reply.correlationId == progressCorrelation) {
                            check(reply.code == "PROGRESS" && reply.role == TradingServiceRole.FUNDS)
                            check(reply.lineage == configuration.fundsLineage && reply.topologySha256 == configuration.topologySha256)
                            val control = checkNotNull(reply.control)
                            check(control.lineage == reply.lineage)
                            val market = control.markets.single()
                            check(market.marketId == comparisonMarket.value)
                            progressCorrelation = null
                            progressReplies++
                            observeSettlements(checkNotNull(market.settledResultThrough), now)
                        } else if (reply.code != "PROGRESS") {
                            pending.remove(reply.correlationId)?.let { attempted ->
                                val progress = reply.settlementProgress
                                if (progress != null) {
                                    check(includeSettlementProgress && reply.lineage == configuration.fundsLineage)
                                    check(progress.marketId == comparisonMarket)
                                    pushedProgressReplies++
                                    if (progress.settledThrough > frontier) {
                                        observeSettlements(progress.settledThrough, now)
                                        lastPushedAdvance = now
                                    }
                                }
                                codes[reply.code] = (codes[reply.code] ?: 0) + 1
                                if (reply.code == "ACCEPTED") {
                                    val receipt = checkNotNull(reply.control?.admission)
                                    verifyReceipt(receipt)
                                    // This workload starts with an empty market and submits no cancellations.
                                    // Each market admission, including the maker, produces one result in the same sequence.
                                    val sequence = checkNotNull(receipt.marketAdmissionSequence)
                                    admissions++
                                    totalByUser[attempted.user]++
                                    lastAdmissionNs = now
                                    if (!timed || now < end) {
                                        admissionLatency.record(now - attempted.started)
                                        if (timed) minutes[((now - start) / minuteNs).toInt()].accepted++
                                    } else {
                                        checkNotNull(drainAdmissionLatency).record(now - attempted.started)
                                    }
                                    if (timed && attempted.sequence > lastReceiptSequences[attempted.user]) {
                                        lastReceiptSequences[attempted.user] = attempted.sequence
                                        lastReceipts[attempted.user] = receipt
                                    }
                                    check(accepted.put(sequence, attempted) == null)
                                    if (includeSettlementProgress && sequence <= frontier) {
                                        observeSettlements(frontier, now)
                                    }
                                    completedGaps[attempted.user].add(attempted.sequence)
                                    while (completedGaps[attempted.user].remove(completed[attempted.user] + 1)) completed[attempted.user]++
                                    if (ackEvery > 0 && completed[attempted.user] - acked[attempted.user] >= ackEvery) {
                                        acked[attempted.user] = completed[attempted.user]
                                        acknowledgements.addLast(
                                            ++correlation to
                                                BoundedTradingCommand.Acknowledge(users[attempted.user], 0, 1, acked[attempted.user]),
                                        )
                                    }
                                } else if (reply.code == "RETRYABLE_CAPACITY") {
                                    retries.addLast(attempted)
                                } else {
                                    error("unexpected admission ${reply.code}: $reply")
                                }
                            }
                        }
                    })
                client.use {
                    if (marketAdmissionBatch || compactGtcAdmission64) {
                        val peer = client.request(SplitOrderDeliveryCommand.DescribePeer)
                        check(peer.code == "DESCRIBED" && peer.role == TradingServiceRole.FUNDS)
                        check(peer.lineage == configuration.fundsLineage && peer.topologySha256 == configuration.topologySha256)
                    }
                    val startingCpuNs =
                        process
                            .info()
                            .totalCpuDuration()
                            .orElse(null)
                            ?.toNanos()
                    startEpochMillis = System.currentTimeMillis()
                    start = System.nanoTime()
                    lastProgress = start - progressTimeoutNs
                    if (timed) end = start + TimeUnit.SECONDS.toNanos(seconds.toLong())
                    val timeoutSeconds = if (name == "warmup") warmupTimeout else phaseTimeout
                    drainDeadline = (if (timed) end else start) + TimeUnit.SECONDS.toNanos(timeoutSeconds)
                    var nextHeartbeat = start + TimeUnit.SECONDS.toNanos(15)
                    var userCursor = 0
                    var unoffered = emptyList<Pair<Long, ComparisonAttempt>>()
                    var unofferedCommands = emptyList<SplitOrderDeliveryCommand>()
                    var unofferedIndex = 0
                    var sharedPrepared = false
                    while (true) {
                        val now = System.nanoTime()
                        if (!stopped && (if (timed) now >= end else createdOrders >= targetOrders)) {
                            if (timed) {
                                val unofferedCount = unoffered.size - unofferedIndex
                                val retryCount = unoffered.drop(unofferedIndex).takeWhile { it.second.published }.size
                                discardedAtStop = unofferedCount - retryCount
                                unoffered = unoffered.subList(unofferedIndex, unofferedIndex + retryCount)
                                unofferedCommands = unofferedCommands.subList(unofferedIndex, unofferedIndex + retryCount)
                                unofferedIndex = 0
                                sharedPrepared = sharedPrepared && retryCount == 32
                            } else {
                                end = now
                            }
                            stopped = true
                            admissionBacklogAtStop = pending.size + retries.size + unoffered.size - unofferedIndex
                            settlementBacklogAtStop = accepted.size
                        }
                        check(
                            now < drainDeadline,
                        ) {
                            comparisonWrite(
                                "producer-diagnostic.json",
                                mapOf(
                                    "phase" to name,
                                    "created" to createdOrders,
                                    "issued" to issuedOrders,
                                    "admissions" to admissions,
                                    "settlements" to settlements,
                                    "frontier" to frontier,
                                    "stopped" to stopped,
                                    "pending" to pending.size,
                                    "retries" to retries.size,
                                    "accepted" to accepted.size,
                                    "firstAccepted" to if (accepted.isEmpty()) null else accepted.firstKey(),
                                    "lastAccepted" to if (accepted.isEmpty()) null else accepted.lastKey(),
                                    "unoffered" to unoffered.size - unofferedIndex,
                                    "progressPending" to (progressCorrelation != null),
                                    "progressTimeouts" to progressTimeouts,
                                    "acknowledgements" to acknowledgements.size,
                                    "codes" to codes,
                                ),
                            )
                            "$name drain timed out: pending=${pending.size} retries=${retries.size} accepted=${accepted.size}"
                        }
                        if (timed && now >= nextHeartbeat) {
                            comparisonWrite(
                                "load-heartbeat.json",
                                mapOf(
                                    "elapsedSeconds" to (now - start) / 1_000_000_000.0,
                                    "issued" to issuedOrders,
                                    "accepted" to admissions,
                                    "settled" to settlements,
                                    "outstanding" to issuedOrders - settlements,
                                    "stopped" to stopped,
                                ),
                            )
                            nextHeartbeat += TimeUnit.SECONDS.toNanos(15)
                        }
                        var work = client.poll()
                        if (acknowledgements.isNotEmpty()) {
                            val ack = acknowledgements.first()
                            if (client.offer(ack.first, SplitOrderDeliveryCommand.Control(ack.second)) > 0) {
                                acknowledgements.removeFirst()
                                work++
                            }
                        }
                        val progressIntervalNs = if (includeSettlementProgress && !stopped) 5_000_000 else 1_000_000
                        val progressAge = now - lastProgress
                        if (progressCorrelation != null && progressAge >= progressTimeoutNs) {
                            progressCorrelation = null
                            progressTimeouts++
                        }
                        val lastProgressActivity =
                            if (includeSettlementProgress &&
                                !stopped
                            ) {
                                maxOf(lastProgress, lastPushedAdvance)
                            } else {
                                lastProgress
                            }
                        val awaitingSettlement = accepted.isNotEmpty()
                        if ((!progressOnlyWhenPending || awaitingSettlement) && progressCorrelation == null &&
                            now - lastProgressActivity >= progressIntervalNs
                        ) {
                            val requestCorrelation = ++correlation
                            if (client.offer(requestCorrelation, SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Progress)) > 0) {
                                progressCorrelation = requestCorrelation
                                lastProgress = now
                                progressOffers++
                                work++
                            }
                        }
                        var issued = 0
                        while (issued < 32 && pending.size + accepted.size < producerLimit) {
                            if (unoffered.isEmpty()) {
                                val used = pending.size + accepted.size + retries.size
                                val availableFresh =
                                    when {
                                        stopped -> 0L
                                        !timed -> targetOrders - createdOrders
                                        targetRate == 0 -> producerLimit.toLong()
                                        else -> maxOf(0, 1 + (now - start) * targetRate / 1_000_000_000L - createdOrders)
                                    }
                                val fresh = minOf(availableFresh, (producerLimit - used).toLong()).toInt()
                                val available = retries.size + fresh
                                if (available == 0) break
                                val count =
                                    if (admissionBatchEnabled && issued == 0 && available >= 32) {
                                        if (available >= admissionBatchWidth) admissionBatchWidth else 32
                                    } else {
                                        1
                                    }
                                val attempts = ArrayList<Pair<Long, ComparisonAttempt>>(count)
                                val commands = ArrayList<SplitOrderDeliveryCommand>(count)
                                repeat(count) {
                                    val attempt =
                                        if (retries.isNotEmpty()) {
                                            retries.removeFirst()
                                        } else {
                                            createdOrders++
                                            val user = userCursor
                                            userCursor = (userCursor + 1) % TAKER_COUNT
                                            ComparisonAttempt(user, nextSequences[user]++, System.nanoTime())
                                        }
                                    attempts.add(++correlation to attempt)
                                    commands.add(admission(attempt.user, attempt.sequence))
                                }
                                unoffered = attempts
                                unofferedCommands = commands
                                unofferedIndex = 0
                                sharedPrepared = count > 1
                            }
                            val offerAt = if (timed) System.nanoTime() else 0L
                            if (timed && !stopped && offerAt >= end) break
                            if (sharedPrepared) {
                                fun offerShared(count: Int): Long? =
                                    client.offerSharedAdmissionBatch(
                                        unoffered.first().first,
                                        unofferedCommands.subList(0, count),
                                        batchAdmissionReplies,
                                        includeSettlementProgress,
                                        allowLimitIocBatch = configuration.compactResultBatchEnabled,
                                        allowCompactGtc64 = compactGtcAdmission64,
                                        countAcceptedBytes =
                                            if (count == SplitOrderDeliveryCodec.COMPACT_GTC_ADMISSION_ENTRIES) {
                                                countCompactBytes
                                            } else {
                                                countSharedBytes
                                            },
                                    )
                                var count = unoffered.size
                                var offered = offerShared(count)
                                if (offered == null && count > 32) {
                                    count = 32
                                    offered = offerShared(count)
                                }
                                if (offered != null) {
                                    if (offered <= 0) {
                                        transportBackpressure++
                                        break
                                    }
                                    for (index in 0 until count) {
                                        val (id, attempt) = unoffered[index]
                                        published(attempt, offerAt)
                                        pending[id] = attempt
                                    }
                                    issued += count
                                    admissionBatches++
                                    if (count == SplitOrderDeliveryCodec.COMPACT_GTC_ADMISSION_ENTRIES) compactGtcAdmissionBatches++
                                    unoffered = unoffered.subList(count, unoffered.size)
                                    unofferedCommands = unofferedCommands.subList(count, unofferedCommands.size)
                                    sharedPrepared = unoffered.isNotEmpty()
                                    continue
                                }
                                sharedPrepared = false
                            }
                            val (id, attempt) = unoffered[unofferedIndex]
                            if (client.offerMeasured(id, unofferedCommands[unofferedIndex], countSingleBytes) <= 0) {
                                transportBackpressure++
                                break
                            }
                            published(attempt, offerAt)
                            pending[id] = attempt
                            singleAdmissionFrames++
                            issued++
                            unofferedIndex++
                            if (unofferedIndex == unoffered.size) {
                                unoffered = emptyList()
                                unofferedCommands = emptyList()
                                unofferedIndex = 0
                            }
                        }
                        val backlog = pending.size + accepted.size + retries.size + unoffered.size - unofferedIndex
                        check(backlog <= producerLimit) { "comparison admission backlog $backlog exceeds $producerLimit" }
                        maxBacklog = maxOf(maxBacklog, backlog)
                        if (stopped && pending.isEmpty() && retries.isEmpty() && accepted.isEmpty() && unoffered.isEmpty() &&
                            (!timed || acknowledgements.isEmpty())
                        ) {
                            break
                        }
                        if (producerIdle != null) producerIdle.idle(work + issued) else Thread.onSpinWait()
                    }
                    val endingCpuNs =
                        process
                            .info()
                            .totalCpuDuration()
                            .orElse(null)
                            ?.toNanos()
                    if (startingCpuNs != null && endingCpuNs != null) clientCpuNs = endingCpuNs - startingCpuNs
                }
                val issued = if (timed) issuedOrders else targetOrders.toLong()
                check(issued > 0 && admissions == settlements && admissions == issued && createdOrders == issued + discardedAtStop)
                val acceptedInWindow = minutes.sumOf { it.accepted }
                val settledInWindow = minutes.sumOf { it.settled }
                val result =
                    linkedMapOf<String, Any>(
                        "phase" to name,
                        "orders" to issued,
                        "admissionSeconds" to (lastAdmissionNs - start) / 1_000_000_000.0,
                        "settlementSeconds" to (lastSettlementNs - start) / 1_000_000_000.0,
                        "admissionTps" to
                            if (timed) acceptedInWindow.toDouble() / seconds else admissions * 1_000_000_000.0 / (lastAdmissionNs - start),
                        "settledTps" to
                            if (timed) settledInWindow.toDouble() / seconds else settlements * 1_000_000_000.0 / (lastSettlementNs - start),
                        "finalAccepted" to admissions,
                        "finalSettled" to settlements,
                        "limitIocAccepted" to limitIocAccepted() - limitIocBefore,
                        "transportBackpressure" to transportBackpressure,
                        "progressOffers" to progressOffers,
                        "progressReplies" to progressReplies,
                        "progressTimeouts" to progressTimeouts,
                        "pushedProgressReplies" to pushedProgressReplies,
                        "producerIdleBackoff" to producerIdleBackoff,
                        "admissionBatchEnabled" to admissionBatchEnabled,
                        "batchAdmissionReplies" to batchAdmissionReplies,
                        "admissionBatches" to admissionBatches,
                        "compactGtcAdmissionBatches" to compactGtcAdmissionBatches,
                        "codes" to codes,
                        "admissionLatency" to admissionLatency.result(),
                        "settlementLatency" to settlementLatency.result(),
                        "maxOutstanding" to maxBacklog,
                        "admissionBacklogAtStop" to if (timed) issued - acceptedInWindow else admissionBacklogAtStop,
                        "settlementBacklogAtStop" to if (timed) acceptedInWindow - settledInWindow else settlementBacklogAtStop,
                        "drainMs" to (System.nanoTime() - end) / 1_000_000.0,
                        "settledFrontier" to frontier,
                    )
                if (measureAdmissionWire) {
                    val sharedFrames = admissionBatches - compactGtcAdmissionBatches
                    check(singleAdmissionFrames + 32 * sharedFrames + 64 * compactGtcAdmissionBatches == codes.values.sum())
                    result["admissionWire"] =
                        mapOf(
                            "singleFrames" to singleAdmissionFrames,
                            "shared32Frames" to sharedFrames,
                            "compact64Frames" to compactGtcAdmissionBatches,
                            "singleBytes" to singleAdmissionBytes,
                            "shared32Bytes" to sharedAdmissionBytes,
                            "compact64Bytes" to compactAdmissionBytes,
                            "retryableCapacityReplies" to (codes["RETRYABLE_CAPACITY"] ?: 0),
                            "transportBackpressure" to transportBackpressure,
                        )
                }
                clientCpuNs?.let { result["clientProcessCpuSeconds"] = it / 1_000_000_000.0 }
                if (timed) {
                    result["durationSeconds"] = seconds
                    result["startEpochMillis"] = startEpochMillis
                    result["targetRate"] = targetRate
                    result["pendingResponseHeadroom"] = headroom
                    result["producerOutstandingLimit"] = producerLimit
                    result["issuedInWindow"] = issued
                    result["acceptedInWindow"] = acceptedInWindow
                    result["settledInWindow"] = settledInWindow
                    result["acceptedAfterWindow"] = admissions - acceptedInWindow
                    result["settledAfterWindow"] = settlements - settledInWindow
                    result["discardedBeforeFirstPublication"] = discardedAtStop
                    result["drainAdmissionLatency"] = checkNotNull(drainAdmissionLatency).result()
                    result["drainSettlementLatency"] = checkNotNull(drainSettlementLatency).result()
                    result["minutes"] =
                        minutes.mapIndexed { index, counts ->
                            val bucketSeconds = minOf(60, seconds - index * 60)
                            mapOf(
                                "minute" to index + 1,
                                "seconds" to bucketSeconds,
                                "issued" to counts.issued,
                                "accepted" to counts.accepted,
                                "settled" to counts.settled,
                                "admissionTps" to counts.accepted.toDouble() / bucketSeconds,
                                "settledTps" to counts.settled.toDouble() / bucketSeconds,
                            )
                        }
                }
                allPhases.add(result)
                comparisonWrite("load-progress.json", mapOf("kind" to kind, "phases" to allPhases))
                println(comparisonJson.writeValueAsString(result))
            }
            phase("warmup", warmupOrders)
            phase("measurement", measureOrders, durationSeconds)
            val replay =
                if (durationSeconds > 0) {
                    val retained = users.indices.firstOrNull { lastReceiptSequences[it] > acked[it] }
                    val user = retained ?: users.indices.first { lastReceiptSequences[it] > 0 }
                    val sequence = lastReceiptSequences[user]
                    val command = admission(user, sequence)
                    SplitOrderDeliveryClient(endpoint(false), 60_000).use { client ->
                        val reply = client.request(command)
                        if (retained != null || reply.code != "RETIRED_UNAVAILABLE") {
                            check(reply.code == "ACCEPTED" && reply.control?.admission == lastReceipts[user])
                        }
                        val ack = BoundedTradingCommand.Acknowledge(users[user], 0, 1, sequence)
                        check(client.request(SplitOrderDeliveryCommand.Control(ack)).code == "ACKNOWLEDGED")
                        val retired = client.request(command)
                        check(retired.code == "RETIRED_UNAVAILABLE")
                        mapOf(
                            "user" to users[user].value,
                            "sequence" to sequence,
                            "originalReply" to reply.code,
                            "retiredReply" to retired.code,
                        )
                    }
                } else {
                    null
                }
            Thread.sleep(1000)
            Files.writeString(comparisonControl.resolve("capture-request"), UUID.randomUUID().toString())
            Thread.sleep(150)
            SplitOrderDeliveryClient(endpoint(false), 60_000).use { client ->
                repeat(5) {
                    client.request(SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Progress))
                    Thread.sleep(50)
                }
            }
            // Replicated log messages invoke all members, including all three matching service callbacks.
            SplitOrderDeliveryClient(endpoint(true), 60_000).use { client ->
                repeat(5) {
                    client.request(SplitOrderDeliveryCommand.DescribePeer)
                    Thread.sleep(50)
                }
            }
            val result =
                mapOf(
                    "kind" to kind,
                    "policyMode" to policyMode,
                    "releaseHash" to policy?.releaseHash,
                    "verifiedReceipts" to verifiedReceipts,
                    "admissionBatchEnabled" to admissionBatchEnabled,
                    "batchAdmissionReplies" to batchAdmissionReplies,
                    "admissionSettlementProgress" to includeSettlementProgress,
                    "progressOnlyWhenPending" to progressOnlyWhenPending,
                    "phases" to allPhases,
                    "acceptedByUser" to totalByUser.toList(),
                    "totalFills" to if (insufficient) 0L else totalByUser.sum(),
                    "limitIocAccepted" to limitIocAccepted(),
                    "makerQuantity" to makerQuantity,
                    "takerOpening" to TAKER_FUNDS,
                    "configuredFundsPendingLimit" to manifest.limits.maxPendingOrders,
                    "price" to 100,
                    "quantityPerOrder" to takerQuantity,
                    "makerFeePpm" to 10_000,
                    "takerFeePpm" to 10_000,
                    "admissionBoundary" to "order preparation for first offer to accepted reply; saturation retries retain original start",
                    "settlementBoundary" to
                        if (includeSettlementProgress) {
                            "same start to funds settledResultThrough attached to admission replies or explicitly polled when no advancement is reported; observation upper bound"
                        } else {
                            "same start to 1ms-polled funds settledResultThrough; observation upper bound"
                        },
                    "latencyCohort" to
                        if (durationSeconds > 0) {
                            "measurement-window observations, separate drain histograms; 0.1ms upper bounds"
                        } else {
                            "all fixed-count phase orders including drain; histogram0.1ms upper bounds"
                        },
                    "tpsBoundary" to
                        if (durationSeconds >
                            0
                        ) {
                            "admission and settled-frontier observations strictly inside the fixed-duration measurement window"
                        } else {
                            "same accepted order count / elapsed first attempt to last admission or last settled frontier; includes drain"
                        },
                    "replay" to replay,
                )
            comparisonWrite("result.json", result)
            println(comparisonJson.writeValueAsString(result))
        }
}

private data class ComparisonHttpCompletion(
    val attempt: ComparisonAttempt,
    val completedNs: Long,
    val response: HttpResponse<String>?,
    val error: Throwable?,
)

/** Actual product HTTP admission; independent Aeron progress observations keep settlement timing separate from202 timing. */
private fun comparisonHttpLoad(
    url: String,
    backendUrls: List<String>,
    warmupOrders: Int,
    measureOrders: Int,
    outstanding: Int,
    endpoint: (Boolean) -> SplitOrderDeliveryEndpoint,
) {
    require(warmupOrders + measureOrders <= 32_768 && (warmupOrders + measureOrders + 15) / 16 <= 4096)
    val sequences = LongArray(TAKER_COUNT) { 1L }
    val totals = LongArray(TAKER_COUNT)
    var correlation = 10_000_000L
    var frontier = 1L
    var replayAttempt: ComparisonAttempt? = null
    var replayReceipt: String? = null
    val phases = mutableListOf<Map<String, Any>>()
    val path = "/api/trading/v3/markets/BTC-USDT/orders"

    fun body(a: ComparisonAttempt) =
        """{"userId":"taker${a.user}","channel":0,"epoch":1,"sequence":${a.sequence},"expectedConfigurationVersion":1,"side":"BUY","orderType":"LIMIT","timeInForce":"GTC","price":100,"quantity":1}"""

    fun request(
        base: String,
        a: ComparisonAttempt,
    ) = HttpRequest
        .newBuilder(URI.create(base + path))
        .timeout(Duration.ofSeconds(10))
        .header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(body(a)))
        .build()
    HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(10)).build().use { http ->
        val readiness =
            (backendUrls + url).distinct().map { base ->
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90)
                var ready = false
                while (!ready && System.nanoTime() < deadline) {
                    try {
                        val probe =
                            HttpRequest
                                .newBuilder(URI.create(base + "/api/trading/v3/channels/0/epoch"))
                                .timeout(Duration.ofSeconds(3))
                                .header("Content-Type", "application/json")
                                .POST(HttpRequest.BodyPublishers.ofString("""{"userId":"taker0","expectedEpoch":0}"""))
                                .build()
                        val response = http.send(probe, HttpResponse.BodyHandlers.ofString())
                        ready = response.statusCode() == 200 && comparisonJson.readTree(response.body()).path("epoch").asLong() == 1L
                    } catch (_: Exception) {
                    }
                    if (!ready) Thread.sleep(100)
                }
                check(ready) { "actual product HTTP admission gateway not ready:$base" }
                mapOf("backend" to base, "epoch" to 1, "ready" to true)
            }

        fun phase(
            name: String,
            target: Int,
        ) {
            val responses = ConcurrentLinkedQueue<ComparisonHttpCompletion>()
            val retries = ArrayDeque<ComparisonAttempt>()
            val waiting = TreeMap<Long, ComparisonAttempt>()
            val observed = HashMap<Long, Long>()
            val orderIds = HashSet<String>()
            val admissionLatency = ComparisonHistogram()
            val settlementLatency = ComparisonHistogram()
            val statuses = sortedMapOf<String, Long>()
            val routes = sortedMapOf<String, Long>()
            var created = 0
            var active = 0
            var admitted = 0L
            var settled = 0L
            var requests = 0L
            var progressPending = false
            var lastProgress = 0L
            var lastAdmittedNs = 0L
            var lastSettledNs = 0L
            var maxOutstanding = 0
            var producerStopped = 0L
            var backlogAtStop = 0
            var start = 0L

            fun settle(
                sequence: Long,
                attempted: ComparisonAttempt,
            ) {
                val at = checkNotNull(observed.remove(sequence)) { "no independent settlement observation for$sequence" }
                settlementLatency.record(at - attempted.started)
                lastSettledNs = maxOf(lastSettledNs, at)
                settled++
            }
            SplitOrderDeliveryClient(endpoint(false), 60_000, onReply = { reply ->
                if (reply.code == "PROGRESS") {
                    progressPending = false
                    val through =
                        reply.control!!
                            .markets
                            .single()
                            .settledResultThrough!!
                    val at = System.nanoTime()
                    for (sequence in frontier + 1..through) observed[sequence] = at
                    frontier = maxOf(frontier, through)
                    while (waiting.isNotEmpty() && waiting.firstKey() <= frontier) {
                        val row = waiting.pollFirstEntry()
                        settle(row.key, row.value)
                    }
                }
            }).use { progress ->
                start = System.nanoTime()
                val deadline = start + TimeUnit.SECONDS.toNanos(120)
                while (admitted < target || settled < target || active > 0) {
                    val now = System.nanoTime()
                    check(now < deadline) {
                        "HTTP$name deadline: admitted=$admitted settled=$settled active=$active retries=${retries.size} statuses=$statuses"
                    }
                    progress.poll()
                    while (true) {
                        val completed = responses.poll() ?: break
                        active--
                        val response = completed.response
                        val status = response?.statusCode()?.toString() ?: "TRANSPORT_ERROR"
                        statuses[status] = (statuses[status] ?: 0) + 1
                        if (response != null) {
                            val route = response.headers().firstValue("X-Benchmark-Backend").orElse("direct")
                            routes[route] = (routes[route] ?: 0) + 1
                        }
                        if (response?.statusCode() == 202) {
                            val receipt = comparisonJson.readTree(response.body())
                            check(receipt.path("status").asString() == "ACCEPTED") { response.body() }
                            val sequence = receipt.path("marketAdmissionSequence").asLong()
                            check(sequence > 1 && orderIds.add(receipt.path("orderId").asString())) { "duplicate accepted HTTP order" }
                            admissionLatency.record(completed.completedNs - completed.attempt.started)
                            lastAdmittedNs = maxOf(lastAdmittedNs, completed.completedNs)
                            admitted++
                            totals[completed.attempt.user]++
                            replayAttempt = completed.attempt
                            replayReceipt = response.body()
                            if (sequence <= frontier) settle(sequence, completed.attempt) else waiting[sequence] = completed.attempt
                        } else if (response == null || response.statusCode() in setOf(429, 503, 504)) {
                            retries.addLast(completed.attempt)
                        } else {
                            error("HTTP admission ${response.statusCode()}: ${response.body()}")
                        }
                    }
                    if (!progressPending && now - lastProgress >= 1_000_000) {
                        if (progress.offer(++correlation, SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Progress)) > 0) {
                            progressPending = true
                            lastProgress = now
                        }
                    }
                    while (active + waiting.size < outstanding && (retries.isNotEmpty() || created < target)) {
                        val attempted =
                            if (retries.isNotEmpty()) {
                                retries.removeFirst()
                            } else {
                                val user = created++ % TAKER_COUNT
                                ComparisonAttempt(user, sequences[user]++, System.nanoTime())
                            }
                        active++
                        requests++
                        try {
                            http.sendAsync(request(url, attempted), HttpResponse.BodyHandlers.ofString()).whenComplete { response, error ->
                                responses.add(ComparisonHttpCompletion(attempted, System.nanoTime(), response, error))
                            }
                        } catch (error: Throwable) {
                            responses.add(ComparisonHttpCompletion(attempted, System.nanoTime(), null, error))
                        }
                    }
                    maxOutstanding = maxOf(maxOutstanding, active + waiting.size)
                    if (created == target && producerStopped == 0L) {
                        producerStopped = System.nanoTime()
                        backlogAtStop = active + waiting.size + retries.size
                    }
                    LockSupport.parkNanos(50_000)
                }
            }
            check(admitted == target.toLong() && settled == target.toLong() && orderIds.size == target)
            val result =
                linkedMapOf<String, Any>(
                    "phase" to name,
                    "orders" to target,
                    "finalAccepted" to admitted,
                    "finalSettled" to settled,
                    "admissionSeconds" to (lastAdmittedNs - start) / 1_000_000_000.0,
                    "settlementSeconds" to (lastSettledNs - start) / 1_000_000_000.0,
                    "admissionTps" to admitted * 1_000_000_000.0 / (lastAdmittedNs - start),
                    "settledTps" to settled * 1_000_000_000.0 / (lastSettledNs - start),
                    "admissionLatency" to admissionLatency.result(),
                    "settlementLatency" to settlementLatency.result(),
                    "httpRequests" to requests,
                    "httpStatuses" to statuses,
                    "routes" to routes,
                    "uniqueOrderIds" to orderIds.size,
                    "maxOutstanding" to maxOutstanding,
                    "backlogAtLastNewOrder" to backlogAtStop,
                    "drainMs" to (maxOf(lastAdmittedNs, lastSettledNs) - producerStopped) / 1_000_000.0,
                )
            phases.add(result)
            comparisonWrite("load-progress.json", mapOf("entryPath" to "HTTP", "phases" to phases))
            println(comparisonJson.writeValueAsString(result))
        }
        phase("warmup", warmupOrders)
        phase("measurement", measureOrders)
        val original = comparisonJson.readTree(checkNotNull(replayReceipt))
        val replays =
            backendUrls.map { backend ->
                val reply = http.send(request(backend, checkNotNull(replayAttempt)), HttpResponse.BodyHandlers.ofString())
                val receipt = comparisonJson.readTree(reply.body())
                check(reply.statusCode() == 202)
                for (field in listOf("status", "orderId", "admissionSequence", "marketAdmissionSequence", "sequence")) {
                    check(receipt.path(field) == original.path(field)) { "cross-WAS replay changed$field" }
                }
                mapOf("backend" to backend, "httpStatus" to reply.statusCode(), "receipt" to receipt)
            }
        Thread.sleep(1000)
        Files.writeString(comparisonControl.resolve("capture-request"), UUID.randomUUID().toString())
        Thread.sleep(150)
        SplitOrderDeliveryClient(endpoint(false), 60_000).use { client ->
            repeat(5) {
                client.request(SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Progress))
                Thread.sleep(50)
            }
        }
        SplitOrderDeliveryClient(endpoint(true), 60_000).use { client ->
            repeat(5) {
                client.request(SplitOrderDeliveryCommand.DescribePeer)
                Thread.sleep(50)
            }
        }
        comparisonWrite(
            "result.json",
            mapOf(
                "kind" to "GTC",
                "entryPath" to "HTTP",
                "httpUrl" to url,
                "outstandingLimit" to outstanding,
                "phases" to phases,
                "acceptedByUser" to totals.toList(),
                "totalFills" to totals.sum(),
                "makerQuantity" to MAKER_QUANTITY,
                "takerOpening" to TAKER_FUNDS,
                "price" to 100,
                "quantityPerOrder" to 1,
                "makerFeePpm" to 10_000,
                "takerFeePpm" to 10_000,
                "replayOriginal" to original,
                "replays" to replays,
                "readiness" to readiness,
                "admissionBoundary" to
                    "HTTP sendAsync submission to202 response callback; includes HTTP client,LB,WAS queues; retries retain first start",
                "settlementBoundary" to
                    "same HTTP submission to first independent1ms-polled funds frontier covering its eventual admission sequence; can precede202 callback",
                "latencyCohort" to "all fixed-count orders including drain;0.1ms histogram upper bounds",
                "receiptAcknowledgements" to "none; fixed cohort fits4096 window/user; lasttoken replayed through every activeWAS",
            ),
        )
    }
}

fun main(args: Array<String>) {
    when (args.firstOrNull()) {
        "setup" -> {
            comparisonSetup()
        }

        "node" -> {
            comparisonNode()
        }

        "audit-ledger" -> {
            val audit = ComparisonLedgerAudit().replay(args[1].toLong())
            println("LEDGER_AUDIT " + comparisonJson.writeValueAsString(audit))
        }

        "load" -> {
            comparisonLoad(
                args[1],
                args
                    .getOrElse(2) {
                        "2000"
                    }.toInt(),
                args.getOrElse(3) { "10000" }.toInt(),
                args.getOrElse(4) { "1024" }.toInt(),
                args.getOrElse(5) { "256" }.toInt(),
            )
        }

        "timed-load" -> {
            comparisonLoad(
                args[1],
                args[2].toInt(),
                measureOrders = 0,
                durationSeconds = args[3].toInt(),
                targetRate = args.getOrElse(4) { "0" }.toInt(),
                pendingResponseHeadroom = args.getOrElse(5) { "0" }.toInt(),
            )
        }

        "http-load" -> {
            comparisonLoad(
                "GTC",
                args
                    .getOrElse(2) {
                        "2000"
                    }.toInt(),
                args
                    .getOrElse(3) {
                        "10000"
                    }.toInt(),
                args.getOrElse(4) { "128" }.toInt(),
                0,
                args[1],
                args.getOrElse(5) { "" }.split(',').filter(String::isNotBlank),
            )
        }

        else -> {
            error("expected setup|node|load|timed-load|http-load")
        }
    }
}
