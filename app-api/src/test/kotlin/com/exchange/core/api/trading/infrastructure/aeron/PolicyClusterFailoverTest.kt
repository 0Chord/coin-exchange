package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.market.infrastructure.configuration.MarketSettingsLoader
import com.exchange.core.api.trading.infrastructure.aeron.feed.OrderQuerySourceClient
import com.exchange.core.api.trading.infrastructure.aeron.market.initialMarketManifest
import com.exchange.core.api.trading.infrastructure.aeron.settings.SplitClusterSettings
import com.exchange.core.api.trading.infrastructure.aeron.settings.SplitTradingNodeSettings
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitOrderDeliveryClient
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitOrderDeliveryEndpoint
import com.exchange.core.api.trading.infrastructure.codec.admission.DevelopmentBalanceCommandPayload
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingCommand
import com.exchange.core.api.trading.infrastructure.codec.order.PolicySignature
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCommand
import com.exchange.core.api.trading.infrastructure.codec.query.OrderQuerySourceCommand
import com.exchange.core.api.trading.infrastructure.history.snapshot.BoundedTradingStateCodec
import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.fee.FeeRate
import com.exchange.core.fee.MakerTakerFeeRates
import com.exchange.core.ledger.balance.Balance
import com.exchange.core.ledger.opening.OpeningBalance
import com.exchange.core.market.OrderRules
import com.exchange.core.market.PriceTickBand
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.trading.policy.PolicyFrame
import com.exchange.core.trading.policy.PolicyMemberChange
import com.exchange.core.trading.policy.PolicyOutcome
import com.exchange.core.trading.policy.PolicyTier
import com.exchange.core.trading.policy.PolicyTopology
import com.exchange.core.trading.policy.PolicyTransfer
import com.exchange.core.trading.policy.PolicyValidation
import com.exchange.core.trading.policy.TradingPolicyChange
import com.exchange.core.trading.request.AdmissionReceipt
import com.exchange.core.trading.request.CancelIntent
import com.exchange.core.trading.request.OrderIntent
import com.exchange.core.trading.request.RequestToken
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingClusterManifest
import com.exchange.core.trading.request.topology.TradingServiceRole
import io.aeron.cluster.ClusterControl
import io.aeron.driver.MediaDriver
import io.aeron.driver.ThreadingMode
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestReporter
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.time.Instant
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** 실제 자금 3멤버와 매칭 3멤버가 합의한 정책, 최초 주문, 체결과 원장을 같은 기록에서 다시 읽는다. */
class PolicyClusterFailoverTest {
    @TempDir lateinit var directory: Path
    private val lineage = ClusterLineage(41, 42)
    private val market = MarketId("BTC-USDT")
    private val base = AssetId("BTC")
    private val quote = AssetId("USDT")
    private val buyer = UserId("buyer")
    private val seller = UserId("seller")
    private val consumer = "policy-proof"
    private val keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    private val privateKey = Base64.getEncoder().encodeToString(keys.private.encoded)
    private val publicKey = Base64.getEncoder().encodeToString(keys.public.encoded)
    private val sell = order(seller, Side.SELL, 1_050, 5, 1, 0)
    private val buy = order(buyer, Side.BUY, 1_100, 2, 2, 1)
    private val oldPrice = order(seller, Side.SELL, 1_050, 2, 2, 0, sequence = 2)
    private val oldQuantity = order(seller, Side.SELL, 1_100, 3, 2, 0, sequence = 3)
    private lateinit var fundsEndpoint: SplitOrderDeliveryEndpoint
    private lateinit var matchingEndpoint: SplitOrderDeliveryEndpoint

    @Test
    fun `재기동 없는 발행과 리더 교체 및 스냅샷 이후 로그 복구에서 최초 체결 수수료와 취소 반환을 유지한다`(reporter: TestReporter) {
        val settings = SplitTradingHttpTestSettings(directory, lineage)
        recoverFromSnapshot(reporter, settings, manifest(settings), sell)
    }

    @Test
    fun `등록 DB를 닫고 최초 주문을 받은 뒤 정책 발행과 두 리더 교체 후에도 원래 호가와 수수료로 복원한다`(reporter: TestReporter) {
        val document =
            """
            [{"marketId":"BTC-USDT","baseAssetId":"BTC","quoteAssetId":"USDT",
              "baseQuantityScale":0,"quoteAssetScale":0,"priceTick":5,"quantityStep":1,
              "feePolicy":{"productType":"SPOT","feeTier":"NORMAL","scheduleVersion":1,
                  "makerPartsPerMillion":10000,"takerPartsPerMillion":10000},
              "orderRules":{"minimumAmount":2000,"maximumAmount":100000,
                  "bands":[{"fromInclusive":5,"tick":5},{"fromInclusive":2000,"tick":20}]}}]
            """.trimIndent()
        val settings = SplitTradingHttpTestSettings(directory, lineage)
        val template = manifest(settings)
        val configured =
            MarketConfigurationDatabase().use { database ->
                val registry = MarketSettingsLoader.load(database.register(document))
                initialMarketManifest(registry, lineage, template.algorithmId, template.limits)
            }
        assertTrue(
            configured.markets
                .single()
                .market.rules.isConfigured,
        )
        recoverFromSnapshot(reporter, settings, configured, order(seller, Side.SELL, 1_050, 5, null, null))
    }

    private fun recoverFromSnapshot(
        reporter: TestReporter,
        settings: SplitTradingHttpTestSettings,
        configured: TradingClusterManifest,
        originalSell: SplitOrderDeliveryCommand.Control,
    ) {
        val port = settings.availablePorts(ArchiveReplayCluster.additionalPortOffsets)
        val initialRules =
            configured.markets
                .single()
                .market.rules
                .takeIf { it.isConfigured }
        val path = directory.resolve("policy.bin")
        Files.write(path, BoundedTradingStateCodec().encodeManifest(configured))

        fun node(role: TradingServiceRole): SplitTradingNodeSettings {
            val environment = settings.settingsEnvironment(path, role, port, consumer, persistSettlements = true)
            return SplitClusterSettings(environment + ("TRADING_POLICY_PUBLIC_KEY" to publicKey)).node()
        }
        val fundsSettings = node(TradingServiceRole.FUNDS)
        val matchingSettings = node(TradingServiceRole.MATCHING)
        val (first, second) = changes(configured, fundsSettings)
        val media =
            MediaDriver
                .Context()
                .aeronDirectoryName(directory.resolve("policy-client").toString())
                .dirDeleteOnShutdown(true)
                .threadingMode(ThreadingMode.SHARED)
        MediaDriver.launch(media).use { driver ->
            val (funds, matching) = ArchiveReplayCluster.startBoth(fundsSettings, matchingSettings)
            funds.use {
                matching.use {
                    fundsEndpoint = endpoint(driver, funds, funds.settings.fundsIngressEndpoints)
                    matchingEndpoint = endpoint(driver, matching, matching.settings.matchingIngressEndpoints)
                    initialize(fundsSettings.configuration.topologySha256)
                    val oldFundsLeader = funds.awaitLeader()
                    val oldMatchingLeader = matching.awaitLeader()
                    val maker = activateAndRest(first, originalSell.takeIf { initialRules != null })
                    // 스냅샷에는 봉인까지 넣고 실제 적용과 체결은 이후 로그로만 복원한다.
                    client(fundsEndpoint).use { client ->
                        for (frame in second.dropLast(1)) assertEquals("READY", client.send(frame).status)
                    }
                    snapshot(funds, fundsEndpoint)
                    snapshot(matching, matchingEndpoint)
                    val decision =
                        client(fundsEndpoint).use { client ->
                            val decision = assertNotNull(client.send(second.last()).decision)
                            assertEquals(PolicyOutcome.APPLIED, decision.outcome)
                            assertEquals(2L, decision.policyVersion)
                            assertEquals(maker, client.request(originalSell).control?.admission)
                            val stale = order(buyer, Side.BUY, 1_100, 2, 1, 0)
                            assertEquals("POLICY_CHANGED", client.request(stale).code)
                            decision
                        }
                    val refused = rejectOldTerms()
                    assertSame(oldFundsLeader.node, funds.awaitLeader().node)
                    assertSame(oldMatchingLeader.node, matching.awaitLeader().node)
                    failover(funds, reporter)
                    client(fundsEndpoint).use { client ->
                        for (frame in second) assertEquals(decision, client.send(frame).decision)
                        assertEquals(maker, client.request(originalSell).control?.admission)
                    }
                    failover(matching, reporter)
                    val taker = client(fundsEndpoint).use { it.admit(buy) }
                    assertEquals("PARTNER", taker.stamp?.tierId)
                    awaitSettlement(2)
                    val digest = verifyFill(maker, taker, initialRules)
                    funds.assertHealthy()
                    matching.assertHealthy()
                    funds.close()
                    matching.close()
                    funds.reopen().use { restoredFunds ->
                        matching.reopen().use { restoredMatching ->
                            restoredFunds.awaitLeader()
                            restoredMatching.awaitLeader()
                            awaitSettlement(2)
                            client(fundsEndpoint).use { client ->
                                assertEquals(decision, client.send(second.last()).decision)
                                assertEquals(maker, client.request(originalSell).control?.admission)
                                assertEquals(taker, client.request(buy).control?.admission)
                            }
                            assertEquals(refused, rejectOldTerms())
                            assertEquals(digest, verifyFill(maker, taker, initialRules))
                            cancelAndVerify(maker)
                            restoredFunds.assertHealthy()
                            restoredMatching.assertHealthy()
                            reporter.publishEntry("restored-ledger", digest)
                        }
                    }
                }
            }
        }
    }

    private fun manifest(settings: SplitTradingHttpTestSettings): TradingClusterManifest {
        val manifest = settings.manifest(MakerTakerFeeRates(FeeRate.ZERO, FeeRate.ZERO), 8)
        return TradingClusterManifest(
            lineage,
            manifest.algorithmId,
            manifest.executionArtifactSha256,
            manifest.schemaSha256,
            manifest.configurationVersion,
            manifest.markets,
            manifest.limits,
            configuredAssetScales = mapOf(quote to 0),
        )
    }

    @Test
    fun `SIGKILL 이후 독립 JVM 과반에서 정책을 확정하고 전체 로그를 복구한 뒤에도 기존 매도를 한 번만 정산하고 취소한다`(reporter: TestReporter) {
        val settings = SplitTradingHttpTestSettings(directory, lineage)
        val port = settings.availablePorts(ArchiveReplayCluster.additionalPortOffsets)
        val configured = manifest(settings)
        val path = directory.resolve("policy.bin")
        Files.write(path, BoundedTradingStateCodec().encodeManifest(configured))

        fun environment(role: TradingServiceRole) =
            settings.settingsEnvironment(path, role, port, consumer, persistSettlements = true) + ("TRADING_POLICY_PUBLIC_KEY" to publicKey)
        val fundsEnvironment = environment(TradingServiceRole.FUNDS)
        val fundsSettings = SplitClusterSettings(fundsEnvironment).node()
        val (first, second) = changes(configured, fundsSettings)
        val media =
            MediaDriver
                .Context()
                .aeronDirectoryName(
                    directory.resolve("client").toString(),
                ).dirDeleteOnShutdown(true)
                .threadingMode(ThreadingMode.SHARED)
        MediaDriver.launch(media).use { driver ->
            PolicyProcessCluster(directory, TradingServiceRole.FUNDS, fundsEnvironment, port).use { funds ->
                val matchingEnv = environment(TradingServiceRole.MATCHING)
                PolicyProcessCluster(directory, TradingServiceRole.MATCHING, matchingEnv, port).use { matching ->
                    funds.start(false)
                    matching.start(false)
                    fundsEndpoint = funds.endpoint(driver.aeronDirectoryName())
                    matchingEndpoint = matching.endpoint(driver.aeronDirectoryName())
                    initialize(fundsSettings.configuration.topologySha256)
                    val maker = activateAndRest(first)
                    client(fundsEndpoint).use { client ->
                        for (frame in second.dropLast(1)) assertEquals("READY", client.send(frame).status)
                    }
                    funds.killLeader(reporter)
                    val decision =
                        client(fundsEndpoint).use { client ->
                            val applied = assertNotNull(client.send(second.last()).decision)
                            assertEquals(PolicyOutcome.APPLIED, applied.outcome)
                            assertEquals(maker, client.request(sell).control?.admission)
                            applied
                        }
                    val rejections = rejectOldTerms()
                    val taker = client(fundsEndpoint).use { it.admit(buy) }
                    matching.killLeader(reporter)
                    awaitSettlement(2)
                    val digest = verifyFill(maker, taker)
                    funds.close()
                    matching.close()
                    funds.start(true)
                    matching.start(true)
                    awaitSettlement(2)
                    client(fundsEndpoint).use { client ->
                        assertEquals(decision, client.send(second.last()).decision)
                        assertEquals(maker, client.request(sell).control?.admission)
                        assertEquals(taker, client.request(buy).control?.admission)
                    }
                    assertEquals(rejections, rejectOldTerms())
                    assertEquals(digest, verifyFill(maker, taker))
                    cancelAndVerify(maker)
                    reporter.publishEntry("restored-ledger", digest)
                }
            }
        }
    }

    private fun changes(
        manifest: TradingClusterManifest,
        settings: SplitTradingNodeSettings,
    ): Pair<List<PolicyFrame>, List<PolicyFrame>> {
        val seed = PolicyTopology.seed(manifest, settings.configuration.topology.assignments)
        val normal = MakerTakerFeeRates(FeeRate(10_000), FeeRate(15_000))
        val initial = seed.markets.single().copy(scheduleVersion = 2, rates = mapOf("NORMAL" to normal))
        val first = PolicyValidation.revise(seed, seed.copy(version = 1, markets = listOf(initial)))
        val changed =
            initial.copy(
                entryStep = 2,
                bands = listOf(PriceTickBand(100, 100)),
                scheduleVersion = 3,
                rates =
                    mapOf(
                        "NORMAL" to MakerTakerFeeRates(FeeRate(30_000), FeeRate(40_000)),
                        "PARTNER" to MakerTakerFeeRates(FeeRate(5_000), FeeRate(20_000)),
                    ),
            )
        val proposed =
            first.copy(
                version = 2,
                parentVersion = 1,
                markets = listOf(changed),
                tiers = first.tiers + PolicyTier("PARTNER", "Partner", true),
            )
        val second = PolicyValidation.revise(first, proposed)
        val source = PolicyTopology.lineage(lineage)
        val start = PolicyTransfer.transfer(TradingPolicyChange(source, 1, "first", "", 1, 0, first))
        val members = listOf(PolicyMemberChange(buyer, 0, "PARTNER"))
        val update = TradingPolicyChange(source, 2, "second", start.last().commandHash, 1, 1, second, members)
        return start to PolicyTransfer.transfer(update)
    }

    private fun endpoint(
        driver: MediaDriver,
        cluster: ArchiveReplayCluster,
        ingress: String,
    ) = SplitOrderDeliveryEndpoint(driver.aeronDirectoryName(), ingress, "127.0.0.1:0", cluster.settings.clusterId, 2)

    private fun client(endpoint: SplitOrderDeliveryEndpoint) = SplitOrderDeliveryClient(endpoint, 10_000)

    private fun initialize(hash: String) {
        val init = SplitOrderDeliveryCommand.InitializeRole(hash)
        client(matchingEndpoint).use { assertEquals("INITIALIZED", it.request(init).code) }
        client(fundsEndpoint).use { client ->
            assertEquals("INITIALIZED", client.request(init).code)
            for ((user, asset, amount) in listOf(Triple(buyer, quote, 100_000L), Triple(seller, base, 20L))) {
                val id = "open-" + user.value
                val opening = OpeningBalance(id, user, asset, Amount(amount))
                val payload = DevelopmentBalanceCommandPayload(opening, id, Instant.EPOCH)
                val funding = SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Funding(payload))
                assertEquals("PREPARED", client.request(funding).code)
                val rotate = SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Rotate(user, 0, 0))
                assertEquals("ISSUED", client.request(rotate).code)
            }
        }
    }

    private fun SplitOrderDeliveryClient.send(frame: PolicyFrame) =
        request(SplitOrderDeliveryCommand.ApplyPolicy(frame, PolicySignature.sign(frame, privateKey))).let {
            assertEquals("POLICY", it.code)
            assertNotNull(it.policy)
        }

    private fun activateAndRest(
        frames: List<PolicyFrame>,
        beforeActivation: SplitOrderDeliveryCommand.Control? = null,
    ): AdmissionReceipt {
        val initialMaker =
            beforeActivation?.let { command ->
                val recorded = client(fundsEndpoint).use { it.admit(command) }
                assertNull(recorded.stamp)
                awaitSettlement(1)
                recorded
            }
        val maker =
            client(fundsEndpoint).use { client ->
                val invalid = SplitOrderDeliveryCommand.ApplyPolicy(frames.first(), ByteArray(64))
                assertEquals("POLICY_FORBIDDEN", client.request(invalid).code)
                for (frame in frames.dropLast(1)) assertEquals("READY", client.send(frame).status)
                assertEquals(PolicyOutcome.APPLIED, client.send(frames.last()).decision?.outcome)
                initialMaker ?: client.admit(sell)
            }
        if (initialMaker == null) {
            assertEquals(1L, maker.stamp?.policyVersion)
            awaitSettlement(1)
        }
        return maker
    }

    private fun order(
        user: UserId,
        side: Side,
        price: Long,
        quantity: Long,
        policy: Long?,
        member: Long?,
        sequence: Long = 1,
    ): SplitOrderDeliveryCommand.Control {
        val intent =
            OrderIntent(
                market,
                1,
                side,
                OrderType.LIMIT,
                TimeInForce.GTC,
                Price(price),
                Quantity(quantity),
                expectedMarketRevision = policy,
                expectedMemberRevision = member,
            )
        return SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Admit(RequestToken(user, 0, 1, sequence), intent))
    }

    private fun SplitOrderDeliveryClient.admit(command: SplitOrderDeliveryCommand.Control): AdmissionReceipt {
        val reply = request(command)
        assertEquals("ACCEPTED", reply.code)
        return assertNotNull(reply.control?.admission)
    }

    private fun rejectOldTerms(): List<AdmissionReceipt> =
        client(fundsEndpoint).use { client ->
            listOf(oldPrice, oldQuantity).map { command ->
                val reply = client.request(command)
                assertEquals("REJECTED", reply.code)
                val receipt = assertNotNull(reply.control?.admission)
                assertEquals(2L, receipt.stamp?.policyVersion)
                assertEquals("UNREPRESENTABLE_RESERVATION", receipt.reason?.name)
                receipt
            }
        }

    private fun awaitSettlement(through: Long) {
        val progress = SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Progress)
        client(fundsEndpoint).use { control ->
            await("settlement " + through) {
                val reply = control.request(progress)
                val frontier = reply.control?.markets?.single()
                frontier?.settledDispatchThrough == through && frontier.settledResultThrough == through
            }
        }
    }

    private fun snapshot(
        cluster: ArchiveReplayCluster,
        endpoint: SplitOrderDeliveryEndpoint,
    ) {
        val node = cluster.awaitLeader().node
        val context = node.consensusContext
        val before = context.snapshotCounter().get()
        client(endpoint).use { control ->
            assertTrue(node.requestSnapshot())
            await("snapshot " + cluster.settings.role) {
                control.poll()
                cluster.assertHealthy()
                context.snapshotCounter().get() > before &&
                    ClusterControl.ToggleState.get(context.controlToggleCounter()) == ClusterControl.ToggleState.NEUTRAL
            }
        }
    }

    private fun failover(
        cluster: ArchiveReplayCluster,
        reporter: TestReporter,
    ) {
        val old = cluster.awaitLeader()
        cluster.stopLeader(old)
        val elected = cluster.awaitLeader(after = old)
        reporter.publishEntry(
            cluster.settings.role.name,
            "leader ${old.memberId} -> ${elected.memberId}, term ${old.term} -> ${elected.term}, " +
                "applied ${old.applied} -> ${elected.applied}",
        )
    }

    private fun verifyFill(
        maker: AdmissionReceipt,
        taker: AdmissionReceipt,
        initialRules: OrderRules? = null,
    ): String {
        OrderQuerySourceClient(matchingEndpoint, 10_000).use { source ->
            val result = assertNotNull(source.request(OrderQuerySourceCommand.Read(consumer, market.value, 2)).result)
            assertEquals(taker.stamp, result.input.context.stamp)
            val resting = result.effects[1]
            assertEquals(maker.stamp, resting.origin.context.stamp)
            if (initialRules != null) assertEquals(initialRules, resting.origin.context.market.rules)
            assertEquals(Quantity(3), resting.afterQuantity)
        }
        return OrderQuerySourceClient(fundsEndpoint, 10_000).use { source ->
            val command = OrderQuerySourceCommand.ReadSettlements(consumer, market.value, 2)
            val settled = assertNotNull(source.request(command).settlement).fills.single()
            assertEquals(maker.orderId, settled.trade.makerOrderId)
            assertEquals(taker.orderId, settled.trade.takerOrderId)
            assertEquals(Price(1_050), settled.trade.price)
            assertEquals(Quantity(2), settled.trade.quantity)
            assertEquals(Amount(21), settled.makerFee)
            assertEquals(Amount(42), settled.takerFee)
            val state = assertNotNull(source.request(OrderQuerySourceCommand.DescribeRecovery(consumer)).recovery)
            assertEquals(Amount(3), state.orders.single().hold)
            assertEquals(Quantity(3), state.orders.single().remainingQuantity)
            verifyBalances(state.balances, 3)
            assertNotNull(source.request(OrderQuerySourceCommand.Describe).ledgerProgress).digest
        }
    }

    private fun cancelAndVerify(maker: AdmissionReceipt) {
        val intent = CancelIntent(market, assertNotNull(maker.orderId), 1)
        val cancel = SplitOrderDeliveryCommand.Cancel(RequestToken(seller, 0, 1, 4), intent)
        client(fundsEndpoint).use { client ->
            val reply = client.request(cancel)
            assertEquals("ACCEPTED", reply.code)
            assertEquals(assertNotNull(reply.cancellation), client.request(cancel).cancellation)
        }
        awaitSettlement(3)
        OrderQuerySourceClient(fundsEndpoint, 10_000).use { source ->
            val state = assertNotNull(source.request(OrderQuerySourceCommand.DescribeRecovery(consumer)).recovery)
            assertTrue(state.orders.isEmpty())
            verifyBalances(state.balances, 0)
        }
        OrderQuerySourceClient(matchingEndpoint, 10_000).use { source ->
            val state = assertNotNull(source.request(OrderQuerySourceCommand.DescribeRecovery(consumer)).recovery)
            assertTrue(state.orders.isEmpty())
            val result = assertNotNull(source.request(OrderQuerySourceCommand.Read(consumer, market.value, 3)).result)
            assertEquals(maker.stamp, result.input.context.stamp)
            val cancelled = result.effects.single()
            assertEquals(maker.stamp, cancelled.origin.context.stamp)
        }
    }

    private fun verifyBalances(
        balances: List<Balance>,
        sellerHold: Long,
    ) {
        assertEquals(
            setOf(
                Balance(seller, base, Amount(18 - sellerHold), Amount(sellerHold)),
                Balance(seller, quote, Amount(2_079), Amount.ZERO),
                Balance(buyer, base, Amount(2), Amount.ZERO),
                Balance(buyer, quote, Amount(97_858), Amount.ZERO),
            ),
            balances.toSet(),
        )
    }

    private fun await(
        label: String,
        condition: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(20)
        }
        error("Timed out waiting for " + label)
    }
}
