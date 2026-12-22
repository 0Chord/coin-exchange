package com.exchange.core.benchmark

import com.exchange.core.api.trading.infrastructure.codec.order.PolicySignature
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCommand
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCommand
import com.exchange.core.api.trading.infrastructure.history.snapshot.funds.FundsRoleSnapshotCodec
import com.exchange.core.api.trading.infrastructure.history.snapshot.matching.MatchingRoleSnapshotCodec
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
import com.exchange.core.fee.TradingFeeCalculator
import com.exchange.core.fee.TradingFeePolicySnapshot
import com.exchange.core.fee.TradingFeeReserveCalculator
import com.exchange.core.ledger.opening.OpeningBalance
import com.exchange.core.market.MarketDefinition
import com.exchange.core.market.PriceTickBand
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.order.reservation.OrderReservationCalculator
import com.exchange.core.order.settlement.OrderFillSettlementCalculator
import com.exchange.core.settlement.OrderSettlementCalculator
import com.exchange.core.settlement.SettlementLedgerTransactions
import com.exchange.core.trading.admission.OrderAdmissionCalculator
import com.exchange.core.trading.funding.BoundedFundingState
import com.exchange.core.trading.funding.state.FundsResultStatus
import com.exchange.core.trading.matching.ReservedMatchingState
import com.exchange.core.trading.policy.PolicyOutcome
import com.exchange.core.trading.policy.PolicyTopology
import com.exchange.core.trading.policy.PolicyTransfer
import com.exchange.core.trading.policy.PolicyValidation
import com.exchange.core.trading.policy.TradingPolicyChange
import com.exchange.core.trading.protocol.MatchingIntakeConfiguration
import com.exchange.core.trading.protocol.MatchingIntakeStatus
import com.exchange.core.trading.protocol.dispatch.FundsDispatchAckStatus
import com.exchange.core.trading.protocol.dispatch.FundsDispatchConfiguration
import com.exchange.core.trading.protocol.dispatch.FundsDispatchLimits
import com.exchange.core.trading.protocol.dispatch.MarketFundsDispatchLimits
import com.exchange.core.trading.protocol.result.MatchingResultAckStatus
import com.exchange.core.trading.request.AdmissionCode
import com.exchange.core.trading.request.AdmissionReply
import com.exchange.core.trading.request.OrderIntent
import com.exchange.core.trading.request.RequestToken
import com.exchange.core.trading.request.inbox.AckStatus
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingClusterManifest
import com.exchange.core.trading.request.topology.TradingMarketAssignment
import com.exchange.core.trading.request.topology.TradingMarketContext
import com.exchange.core.trading.request.topology.TradingResourceLimits
import com.exchange.core.trading.request.topology.TradingRoleDeclaration
import com.exchange.core.trading.request.topology.TradingRoleTopology
import com.exchange.core.trading.request.topology.TradingServiceRole
import com.exchange.core.trading.runtime.TradingRoleAssembly
import java.io.ByteArrayOutputStream
import java.security.KeyPairGenerator
import java.time.Instant
import java.util.Base64
import kotlin.system.measureNanoTime

private const val RESTING = 32
private const val CHANGES = 5
private const val WARMUPS = 4

private class PolicyRoundTrip(
    private val managed: Boolean,
    private val pairs: Int,
) {
    private val at = Instant.parse("2026-11-02T00:00:00Z")
    private val buyer = UserId("buyer")
    private val seller = UserId("seller")
    private val market = MarketDefinition(MarketId("A-QUOTE"), AssetId("A"), AssetId("QUOTE"), 0, marketOrderProtectionBps = 1000)
    private val fees =
        TradingFeePolicySnapshot(FeeProductType.SPOT, FeeTier.NORMAL, 1, MakerTakerFeeRates(FeeRate(10_000), FeeRate(20_000)))
    private val markets = listOf(TradingMarketContext(market, fees, 0))
    private val manifest =
        TradingClusterManifest(
            ClusterLineage(1, 2),
            "benchmark",
            "0".repeat(64),
            "1".repeat(64),
            7,
            markets,
            TradingResourceLimits(),
            configuredAssetScales = mapOf(market.quoteAssetId to 0),
        )
    private val lineage = ClusterLineage(3, 4)
    private val topology = TradingRoleTopology(manifest, listOf(TradingMarketAssignment(market.marketId, lineage, 1)))
    private val epochs = mapOf(market.marketId to 1L)
    private val fundsRole = TradingRoleDeclaration(TradingServiceRole.FUNDS, manifest.lineage, 7, markets, epochs)
    private val matchingRole = TradingRoleDeclaration(TradingServiceRole.MATCHING, lineage, 7, markets, epochs)
    private val intake = MatchingIntakeConfiguration(topology, matchingRole, inputContractVersion = 2)
    private val limits =
        FundsDispatchLimits(
            mapOf(market.marketId to MarketFundsDispatchLimits(maxDispatchBytes = 262_144, maxActiveBytes = 262_144)),
            maxDispatchBytes = 262_144,
            maxActiveBytes = 262_144,
        )
    private val configuration = FundsDispatchConfiguration(topology, limits, 2)
    private val stream = configuration.stream(market.marketId)
    private val reserve = TradingFeeReserveCalculator()
    private val admission = OrderAdmissionCalculator(OrderReservationCalculator(reserve))
    private val settlement =
        OrderSettlementCalculator(
            OrderFillSettlementCalculator(TradingFeeCalculator(), reserve),
            OrderReservationCalculator(reserve),
            reserve,
            SettlementLedgerTransactions(),
        )

    private val orders = SplitOrderDeliveryCodec(2)
    private val results = SplitResultDeliveryCodec(2)
    private val ledger = PolicyBenchLedger()
    private val funds = newFunds()
    private val matching = ReservedMatchingState(intake)
    private var release = PolicyTopology.seed(manifest, topology.assignments)
    private var previousHash = ""
    private var position = 2L
    private val measurements = PolicyMeasurements(managed, pairs)
    private val keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    private val privateKey = Base64.getEncoder().encodeToString(keys.private.encoded)
    private val publicKey = Base64.getEncoder().encodeToString(keys.public.encoded)

    private fun newFunds(): BoundedFundingState =
        TradingRoleAssembly.funds(topology, fundsRole, admission, limits, inputContractVersion = 2, archiveFacts = ledger)

    fun run(): PolicyMeasurements {
        funds.initialize(manifest)
        matching.initialize()
        funds.prepareDevelopmentBalance(OpeningBalance("seller-base", seller, market.baseAssetId, Amount(pairs.toLong() + RESTING)), at, 1)
        funds.prepareDevelopmentBalance(OpeningBalance("buyer-quote", buyer, market.quoteAssetId, Amount(102L * pairs)), at, 2)
        funds.rotateEpoch(seller, 0, 0)
        funds.rotateEpoch(buyer, 0, 0)
        repeat(CHANGES) { block ->
            if (managed) measurements.changeNs[block] = measureNanoTime { changePolicy() }
            measurements.elapsed +=
                measureNanoTime {
                    repeat(pairs / CHANGES) { index ->
                        val offset = block * (pairs / CHANGES) + index
                        order(Side.SELL, offset + 1L, 2 * offset)
                        order(Side.BUY, offset + 1L, 2 * offset + 1)
                    }
                }
        }
        verify(funds, matching, 0)
        repeat(RESTING) { order(Side.SELL, pairs + it + 1L, -1) }
        verify(funds, matching, RESTING)
        measurements.ledgerHash = ledger.verify(pairs, RESTING)
        checkpoint()
        return measurements
    }

    private fun changePolicy() {
        val version = release.version + 1
        val tick = if (version % 2 == 1L) 2L else 1L
        val nextMarket = release.markets.single().copy(bands = listOf(PriceTickBand(tick, tick)))
        val next = release.copy(parentVersion = release.version, version = version, markets = listOf(nextMarket))
        val revised = PolicyValidation.revise(release, next)
        val change = TradingPolicyChange("1:2", version, "tick-$version", previousHash, 7, release.version, revised)
        val replies =
            PolicyTransfer.transfer(change).map { frame ->
                val command = SplitOrderDeliveryCommand.ApplyPolicy(frame, PolicySignature.sign(frame, privateKey))
                val payload = orders.decode(orders.encode(++position, command)).command as SplitOrderDeliveryCommand.ApplyPolicy
                check(PolicySignature.verify(payload.frame, payload.signature, publicKey))
                funds.policy(payload.frame, position)
            }
        val decision = checkNotNull(replies.last().decision)
        check(decision.outcome == PolicyOutcome.APPLIED)
        release = revised
        previousHash = decision.commandHash
    }

    private fun order(
        side: Side,
        sequence: Long,
        index: Int,
    ) {
        val token = RequestToken(if (side == Side.SELL) seller else buyer, 0, 1, sequence)
        val intent =
            OrderIntent(
                market.marketId,
                7,
                side,
                OrderType.LIMIT,
                TimeInForce.GTC,
                Price(100),
                Quantity(1),
                expectedMarketRevision = if (managed) release.markets.single().marketRevision else null,
                expectedMemberRevision = if (managed) 0 else null,
            )
        val before = System.nanoTime()
        val reply = funds.admit(token, intent, at, ++position)
        val admissionNs = System.nanoTime() - before
        check(reply is AdmissionReply.Recorded && reply.receipt.code == AdmissionCode.ACCEPTED && reply.newlyRecorded) { reply }
        check(reply.receipt.stamp?.policyVersion == release.version.takeIf { managed })
        val next = checkNotNull(reply.receipt.marketAdmissionSequence)
        val dispatch = funds.pendingDispatch(stream, next, 1, 1_048_576).entries.single()
        val send = System.nanoTime()
        val outbound = orders.encode(next, SplitOrderDeliveryCommand.Apply(dispatch))
        val input = (orders.decode(outbound).command as SplitOrderDeliveryCommand.Apply).input
        val arrival = System.nanoTime()
        val intake = matching.apply(input)
        val matched = System.nanoTime()
        check(intake.status == MatchingIntakeStatus.APPLIED)
        val orderAck = orders.encode(next, SplitOrderDeliveryCommand.RecordAck(checkNotNull(intake.ack)))
        val retired = funds.acknowledgeMatchingApplied((orders.decode(orderAck).command as SplitOrderDeliveryCommand.RecordAck).ack)
        check(retired.status == FundsDispatchAckStatus.ACKNOWLEDGED && retired.matchingAppliedThrough == next)
        val returning = System.nanoTime()
        val inbound = results.encode(next, SplitResultDeliveryCommand.Apply(checkNotNull(intake.result)))
        val result = (results.decode(inbound).command as SplitResultDeliveryCommand.Apply).result
        val start = System.nanoTime()
        val applied = funds.applyMatchingResult(result, at, settlement, ++position)
        val settlementNs = System.nanoTime() - start
        check(applied.status == FundsResultStatus.APPLIED && result.resultSequence == next)
        val ack = checkNotNull(funds.matchingSettlementAck(result.stream))
        val resultAck = results.encode(next, SplitResultDeliveryCommand.RecordAck(ack))
        val settled = matching.acknowledgeFundsSettled((results.decode(resultAck).command as SplitResultDeliveryCommand.RecordAck).ack)
        check(settled.status == MatchingResultAckStatus.ACKNOWLEDGED && settled.fundsSettledThrough == next)
        val confirmed = funds.acknowledgeReceipts(token.userId, 0, 1, sequence)
        check(confirmed.status == AckStatus.ACKNOWLEDGED && confirmed.retiredThrough == sequence)
        if (index >= 0) {
            measurements.admissionNs[index] = admissionNs
            measurements.settlementNs[index] = settlementNs
            measurements.toMatchingNs[index] = arrival - send
            measurements.matchingNs[index] = matched - arrival
            measurements.toFundsNs[index] = start - returning
            measurements.orderBytes += outbound.size
            measurements.resultBytes += inbound.size
            measurements.ackBytes += orderAck.size + resultAck.size
        }
    }

    private fun verify(
        owner: BoundedFundingState,
        book: ReservedMatchingState,
        open: Int,
    ) {
        fun balance(
            user: UserId,
            asset: AssetId,
            available: Long,
            held: Long,
        ) {
            val current = owner.currentBalance(user, asset)
            check(current.available == Amount(available) && current.hold == Amount(held)) { current }
        }
        balance(buyer, market.quoteAssetId, 0, 0)
        balance(buyer, market.baseAssetId, pairs.toLong(), 0)
        balance(seller, market.quoteAssetId, 99L * pairs, 0)
        balance(seller, market.baseAssetId, (RESTING - open).toLong(), open.toLong())
        check(book.restingOrders(market.marketId).size == open)
    }

    private fun checkpoint() {
        val fundsOutput = ByteArrayOutputStream()
        val matchingOutput = ByteArrayOutputStream()
        FundsRoleSnapshotCodec().write(funds.fundsRecoveryState(), position, fundsOutput)
        MatchingRoleSnapshotCodec().write(matching.recoveryState(), position, matchingOutput)
        val fundsBytes = fundsOutput.toByteArray()
        val matchingBytes = matchingOutput.toByteArray()
        measurements.fundsBytes = fundsBytes.size
        measurements.matchingBytes = matchingBytes.size
        val start = System.nanoTime()
        val owner = newFunds()
        val book = ReservedMatchingState(intake)
        owner.restoreFundsRecoveryState(FundsRoleSnapshotCodec().read(fundsBytes.inputStream(), configuration, position), settlement)
        book.restore(MatchingRoleSnapshotCodec().read(matchingBytes.inputStream(), intake, position))
        measurements.recoveryNs = System.nanoTime() - start
        verify(owner, book, RESTING)
        check(book.restingOrders(market.marketId) == matching.restingOrders(market.marketId))
        check(owner.fundsRecoveryState().financial.policySnapshot == funds.fundsRecoveryState().financial.policySnapshot)
    }
}

private class PolicyMeasurements(
    val managed: Boolean,
    val pairs: Int,
) {
    val admissionNs = LongArray(2 * pairs)
    val settlementNs = LongArray(2 * pairs)
    val toMatchingNs = LongArray(2 * pairs)
    val matchingNs = LongArray(2 * pairs)
    val toFundsNs = LongArray(2 * pairs)
    val changeNs = LongArray(CHANGES)
    var elapsed = 0L
    var orderBytes = 0L
    var resultBytes = 0L
    var ackBytes = 0L
    var fundsBytes = 0
    var matchingBytes = 0
    var recoveryNs = 0L
    var ledgerHash = ""
}

private fun List<PolicyMeasurements>.report(label: String) {
    fun p99(times: (PolicyMeasurements) -> LongArray): Long {
        val values = flatMap { times(it).toList() }.sorted()
        return values[(values.size * 99 - 1) / 100]
    }
    val approvals = 2L * sumOf { it.pairs }
    val order = sumOf { it.orderBytes }
    val result = sumOf { it.resultBytes }
    val ack = sumOf { it.ackBytes }
    println(
        listOf(
            "POLICY_BENCH",
            label,
            if (first().managed) "dynamic" else "static",
            approvals,
            approvals / 2,
            sumOf { it.elapsed },
            approvals * 1e9 / sumOf { it.elapsed },
            p99 { it.admissionNs },
            p99 { it.settlementNs },
            order,
            result,
            ack,
            (order + result + ack).toDouble() / approvals,
            maxOf { it.changeNs.max() },
            first().fundsBytes,
            first().matchingBytes,
            map { it.recoveryNs }.sorted()[(size - 1) / 2],
            p99 { it.toMatchingNs },
            p99 { it.matchingNs },
            p99 { it.toFundsNs },
            first().ledgerHash,
        ).joinToString(","),
    )
}

fun main(args: Array<String>) {
    val pairs = args[0].toInt()
    val rounds = args[1].toInt()
    require(pairs in CHANGES..50_000 && pairs % CHANGES == 0 && rounds in 2..12 && rounds % 2 == 0)
    val runs = mutableListOf<PolicyMeasurements>()
    println(
        "POLICY_BENCH,phase,path,approvals,fills,elapsed_ns,settled_per_s,admit_p99_ns,settle_p99_ns," +
            "order_bytes,result_bytes,ack_bytes,bytes_per_approval,change_max_ns,funds_bytes,matching_bytes,recovery_p50_ns," +
            "dispatch_codec_p99_ns,match_p99_ns,result_codec_p99_ns,ledger_sha256",
    )
    repeat(rounds + WARMUPS) { iteration ->
        val warmup = iteration < WARMUPS
        val size = if (warmup) minOf(pairs, 5_000) else pairs
        val sample = listOf(iteration % 2 != 0, iteration % 2 == 0).map { PolicyRoundTrip(it, size).run() }
        check(sample.first().ledgerHash == sample.last().ledgerHash)
        if (!warmup) {
            sample.forEach { listOf(it).report("run-${iteration - WARMUPS + 1}") }
            runs.addAll(sample)
        }
    }
    check(runs.map { it.ledgerHash }.distinct().size == 1)
    runs.groupBy { it.managed }.values.forEach { it.report("total") }
}
