package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.trading.infrastructure.aeron.configuration.PolicyExpansion
import com.exchange.core.api.trading.infrastructure.aeron.recording.RecordedApplicationFrame
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitOrderDeliveryClient
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingCommand
import com.exchange.core.api.trading.infrastructure.codec.order.PolicySignature
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCommand
import com.exchange.core.api.trading.infrastructure.recovery.backup.SingleMarketRecoveryReplay
import com.exchange.core.api.trading.infrastructure.recovery.gate.SplitRemoteRecoveryFiles
import com.exchange.core.api.trading.infrastructure.recovery.gate.SplitRemoteRecoveryProgress
import com.exchange.core.api.trading.infrastructure.recovery.promotion.SplitRemoteRecoveryPromotion
import com.exchange.core.api.trading.infrastructure.recovery.run.PrimaryProcessFence
import com.exchange.core.common.MarketId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.fee.FeeRate
import com.exchange.core.fee.MakerTakerFeeRates
import com.exchange.core.market.PriceTickBand
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.trading.policy.PolicyFrame
import com.exchange.core.trading.policy.PolicyOutcome
import com.exchange.core.trading.policy.PolicyTransfer
import com.exchange.core.trading.policy.PolicyValidation
import com.exchange.core.trading.policy.TradingPolicyChange
import com.exchange.core.trading.request.CancelIntent
import com.exchange.core.trading.request.OrderIntent
import com.exchange.core.trading.request.RequestToken
import com.exchange.core.trading.request.topology.TradingServiceRole
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestReporter
import org.junit.jupiter.api.io.TempDir
import tools.jackson.databind.JsonNode
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PolicyRemoteRecoveryTest {
    @TempDir lateinit var directory: Path

    @Test
    fun `단일 마켓 복구는 자금 잠금 또는 매칭 신규 배치 적용 직후 새 보호 위치를 발행하지 않는다`() {
        val fixture = PolicyExpansionFixture(directory)
        val old = fixture.original
        val order = SplitOrderDeliveryCodec(2)
        var sequence = 0L

        fun frame(command: SplitOrderDeliveryCommand): RecordedApplicationFrame {
            val next = ++sequence
            return RecordedApplicationFrame(order.encode(next, command), 128 * next, 0, 1, next)
        }

        fun signed(policy: PolicyFrame) =
            frame(SplitOrderDeliveryCommand.ApplyPolicy(policy, PolicySignature.sign(policy, fixture.privateKey)))

        val funds = SingleMarketRecoveryReplay(TradingServiceRole.FUNDS, old)
        val matching = SingleMarketRecoveryReplay(TradingServiceRole.MATCHING, old)
        val init = SplitOrderDeliveryCommand.InitializeRole(old.topologySha256)
        funds.apply(frame(init))
        matching.apply(frame(init))
        for (part in PolicyTransfer.transfer(fixture.first)) funds.apply(signed(part))
        for (part in PolicyTransfer.transfer(fixture.second).dropLast(1)) funds.apply(signed(part))
        assertTrue(funds.isReady && matching.isReady)
        assertFailsWith<IllegalStateException> { funds.apply(signed(PolicyExpansion.lock(fixture.second))) }
        assertFailsWith<IllegalStateException> { matching.apply(signed(PolicyExpansion.install(old, fixture.second))) }
        val successor = PolicyExpansion.next(old, fixture.second)
        assertFailsWith<IllegalArgumentException> { SingleMarketRecoveryReplay(TradingServiceRole.FUNDS, successor) }
    }

    private val seller = UserId("seller")
    private val buyer = UserId("buyer")
    private val market = MarketId("BTC-USDT")

    @Test
    fun `정책 교체 뒤 미정산 체결을 외부 백업하고 원본 두 볼륨을 잃어도 최초 수수료로 정산하고 잔량만 반환한다`(reporter: TestReporter) {
        val fixture = PolicyExpansionFixture(directory)
        val cluster = GtcRestartCluster(directory, null, null, true, policyPublicKey = fixture.publicKey)
        cluster.use {
            it.startEngines(fixture.original.topology.fundsManifest)
            val (first, second) = releases(fixture)
            val sell = order(seller, Side.SELL, 105, 3, 1)
            val buy = order(buyer, Side.BUY, 110, 1, 2)
            val maker =
                cluster.connectFunds().use { client ->
                    for (user in listOf(buyer, seller)) {
                        val rotate = SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Rotate(user, 0, 0))
                        assertEquals("ISSUED", client.request(rotate).code)
                    }
                    client.publish(first, fixture.privateKey)
                    assertNotNull(client.request(sell).control?.admission)
                }
            assertEquals(1L, maker.stamp?.policyVersion)
            cluster.awaitMatchingResultState(1, 1)
            cluster.snapshot()
            val targets = cluster.recoveryTargets(directory.resolve("replacement"))
            val fenceFile = directory.resolve("primary-fence")
            val hostKey = "a".repeat(64)
            val backup = GtcExternalRecoveryBackup.start(directory.resolve("backup"), directory.resolve("copy"), cluster, 1)
            val taker =
                backup.use {
                    backup.awaitSaved()
                    cluster.capturePrimaryFence(backup.root).saveSplit(fenceFile, hostKey)
                    cluster.allowFundsResultsThrough(1)
                    val receipt =
                        cluster.connectFunds().use { client ->
                            client.publish(second, fixture.privateKey)
                            assertNotNull(client.request(buy).control?.admission)
                        }
                    assertEquals(2L, receipt.stamp?.policyVersion)
                    cluster.awaitMatchingResultState(2, 1)
                    // 110에 P2의 높은 쪽 요율(5%)을 올림한 6을 더해 예약한다.
                    checkBalance(cluster.fundsState(), buyer, "USDT", 884, 116)
                    val saved =
                        backup.awaitSaved(
                            cluster.confirmedPosition(TradingServiceRole.FUNDS),
                            cluster.confirmedPosition(TradingServiceRole.MATCHING),
                        )
                    assertEquals(SplitRemoteRecoveryProgress(2, 2, 1, 5), saved.progress)
                    reporter.publishEntry("before-loss", saved.progress.toString())
                    cluster.discardAllPrimaryStorage()
                    receipt
                }
            val cut = SplitRemoteRecoveryFiles.read(backup.root)
            SplitRemoteRecoveryPromotion.prepare(
                backup.root,
                backup.fundsRoot,
                backup.matchingRoot,
                cut,
                targets.single { it.role == TradingServiceRole.FUNDS },
                targets.single { it.role == TradingServiceRole.MATCHING },
                PrimaryProcessFence.loadSplit(fenceFile, hostKey),
            )
            cluster.startRecoveryNodes(targets)
            cluster.awaitMatchingResultState(2, 1)
            val pending = cluster.fundsState()
            checkBalance(pending, buyer, "USDT", 884, 116)
            checkBalance(pending, seller, "BTC", 0, 3)
            cluster.connectFunds().use { client ->
                assertEquals(maker, client.request(sell).control?.admission)
                assertEquals(taker, client.request(buy).control?.admission)
            }
            cluster.allowFundsResultsThrough(Long.MAX_VALUE)
            cluster.awaitMatchingResultState(2, 2)
            val settled = cluster.fundsState()
            checkBalance(settled, seller, "USDT", 104, 0)
            checkBalance(settled, seller, "BTC", 0, 2)
            checkBalance(settled, buyer, "USDT", 893, 0)
            checkBalance(settled, buyer, "BTC", 1, 0)
            val cancel = CancelIntent(market, assertNotNull(maker.orderId), 1)
            val command = SplitOrderDeliveryCommand.Cancel(RequestToken(seller, 0, 1, 2), cancel)
            cluster.connectFunds().use { client ->
                val original = assertNotNull(client.request(command).cancellation)
                assertEquals(original, client.request(command).cancellation)
            }
            cluster.awaitMatchingResultState(3, 3)
            val returned = cluster.fundsState()
            checkBalance(returned, seller, "BTC", 2, 0)
            assertTrue(returned.path("reservations").values().isEmpty())
            cluster.snapshot()
            GtcExternalRecoveryBackup.start(directory.resolve("resumed"), directory.resolve("resumed-copy"), cluster, 2).use { resumed ->
                val saved =
                    resumed.awaitSaved(
                        cluster.confirmedPosition(TradingServiceRole.FUNDS),
                        cluster.confirmedPosition(TradingServiceRole.MATCHING),
                    )
                assertEquals(SplitRemoteRecoveryProgress(2, 3, 3, 7), saved.progress)
                reporter.publishEntry("after-takeover", saved.progress.toString())
            }
        }
    }

    private fun checkBalance(
        state: JsonNode,
        user: UserId,
        asset: String,
        available: Long,
        held: Long,
    ) {
        val balances = state.path("balances").values()
        val balance = balances.single { it.path("userId").asString() == user.value && it.path("assetId").asString() == asset }
        assertEquals(available, balance.path("available").longValue())
        assertEquals(held, balance.path("hold").longValue())
    }

    private fun order(
        user: UserId,
        side: Side,
        price: Long,
        quantity: Long,
        revision: Long,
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
                expectedMarketRevision = revision,
                expectedMemberRevision = 0,
            )
        return SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Admit(RequestToken(user, 0, 1, 1), intent))
    }

    private fun releases(fixture: PolicyExpansionFixture): Pair<List<PolicyFrame>, List<PolicyFrame>> {
        val seed = fixture.seed
        val rates = MakerTakerFeeRates(FeeRate(10_000), FeeRate(15_000))
        val old = seed.markets.single().copy(scheduleVersion = 2, rates = mapOf("NORMAL" to rates))
        val first = PolicyValidation.revise(seed, seed.copy(version = 1, markets = listOf(old)))
        val next =
            old.copy(
                scheduleVersion = 3,
                bands = listOf(PriceTickBand(10, 10)),
                rates = mapOf("NORMAL" to MakerTakerFeeRates(FeeRate(50_000), FeeRate(20_000))),
            )
        val second = PolicyValidation.revise(first, first.copy(version = 2, parentVersion = 1, markets = listOf(next)))
        val start = PolicyTransfer.transfer(TradingPolicyChange(fixture.lineage, 1, "first", "", 1, 0, first))
        val change = TradingPolicyChange(fixture.lineage, 2, "second", start.last().commandHash, 1, 1, second)
        return start to PolicyTransfer.transfer(change)
    }

    private fun SplitOrderDeliveryClient.publish(
        policy: List<PolicyFrame>,
        key: String,
    ) {
        val result = policy.map { request(SplitOrderDeliveryCommand.ApplyPolicy(it, PolicySignature.sign(it, key))) }
        assertEquals(
            PolicyOutcome.APPLIED,
            result
                .last()
                .policy
                ?.decision
                ?.outcome,
        )
    }
}
