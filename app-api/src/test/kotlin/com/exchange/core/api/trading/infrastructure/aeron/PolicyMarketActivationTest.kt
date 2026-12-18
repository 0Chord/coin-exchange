package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.trading.infrastructure.aeron.configuration.PolicyExpansion
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitOrderDeliveryClient
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitOrderDeliveryEndpoint
import com.exchange.core.api.trading.infrastructure.codec.admission.DevelopmentBalanceCommandPayload
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingCommand
import com.exchange.core.api.trading.infrastructure.codec.order.PolicySignature
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCommand
import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.ledger.opening.OpeningBalance
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.trading.policy.PolicyAction
import com.exchange.core.trading.policy.PolicyFrame
import com.exchange.core.trading.policy.PolicyOutcome
import com.exchange.core.trading.policy.PolicyTransfer
import com.exchange.core.trading.request.CancelIntent
import com.exchange.core.trading.request.OrderIntent
import com.exchange.core.trading.request.RequestToken
import com.exchange.core.trading.request.topology.TradingServiceRole
import io.aeron.cluster.ClusterControl
import io.aeron.driver.MediaDriver
import io.aeron.driver.ThreadingMode
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PolicyMarketActivationTest {
    @TempDir lateinit var directory: Path
    private lateinit var f: PolicyExpansionFixture
    private lateinit var funds: SplitOrderDeliveryEndpoint
    private lateinit var matching: SplitOrderDeliveryEndpoint
    private val buyer = UserId("buyer")
    private val initial = MarketId("BTC-USDT")

    @Test
    fun `기존 스트림이 동작하는 동안 신규 마켓을 준비하고 양쪽 스냅샷 복원 뒤 같은 계획만 이어서 연다`() {
        f = PolicyExpansionFixture(directory, ArchiveReplayCluster.additionalPortOffsets)
        val media =
            MediaDriver
                .Context()
                .aeronDirectoryName(directory.resolve("expansion").toString())
                .dirDeleteOnShutdown(true)
                .threadingMode(ThreadingMode.SHARED)
        MediaDriver.launch(media).use { driver ->
            val (owner, matcher) = ArchiveReplayCluster.startBoth(f.node(TradingServiceRole.FUNDS), f.node(TradingServiceRole.MATCHING))
            owner.use {
                matcher.use {
                    funds = endpoint(driver, owner, owner.settings.fundsIngressEndpoints)
                    matching = endpoint(driver, matcher, matcher.settings.matchingIngressEndpoints)
                    val oldFunds = owner.awaitLeader()
                    val oldMatching = matcher.awaitLeader()
                    val install = PolicyExpansion.install(f.original, f.second)
                    val maker = initializeAndRest()
                    val installed = stage(install)
                    assertSame(oldFunds.node, owner.awaitLeader().node)
                    assertSame(oldMatching.node, matcher.awaitLeader().node)
                    val second = buy(initial, 2, 1, 1)
                    assertEquals("ACCEPTED", client(funds).use { it.request(second).code })
                    awaitDispatch(initial, 2)
                    snapshot(owner, funds)
                    snapshot(matcher, matching)
                    owner.close()
                    matcher.close()
                    owner.reopen().use { afterLock ->
                        matcher.reopen().use { afterInstall ->
                            val fundsLeader = afterLock.awaitLeader()
                            val matchingLeader = afterInstall.awaitLeader()
                            assertEquals(installed, client(matching).use { it.send(install) })
                            val proof = assertNotNull(installed.decision).logPosition
                            val commit = PolicyExpansion.commit(f.original, f.second, mapOf(f.original.matchingLineage to proof))
                            val addition = buy(f.added.marketId, 3, 2, 3)
                            activate(commit)
                            val receipt = client(funds).use { it.request(addition).control?.admission }
                            assertEquals(3L, assertNotNull(receipt).stamp?.policyVersion)
                            awaitDispatch(f.added.marketId, 1)
                            val cancel =
                                SplitOrderDeliveryCommand.Cancel(
                                    RequestToken(buyer, 0, 1, 4),
                                    CancelIntent(initial, assertNotNull(maker.orderId), 1),
                                )
                            val prior = client(funds).use { it.request(cancel) }
                            assertEquals("ACCEPTED", prior.code)
                            awaitDispatch(initial, 3)
                            assertSame(fundsLeader.node, afterLock.awaitLeader().node)
                            assertSame(matchingLeader.node, afterInstall.awaitLeader().node)
                            snapshot(afterLock, funds)
                            snapshot(afterInstall, matching)
                            afterLock.close()
                            afterInstall.close()
                            afterLock.reopen().use { restoredFunds ->
                                afterInstall.reopen().use { restoredMatching ->
                                    restoredFunds.awaitLeader()
                                    restoredMatching.awaitLeader()
                                    client(funds).use {
                                        assertEquals(receipt, it.request(addition).control?.admission)
                                        assertEquals(prior.cancellation, it.request(cancel).cancellation)
                                        assertEquals(maker, it.request(buy(initial, 1, 1, 1)).control?.admission)
                                        assertEquals("ACCEPTED", it.request(buy(f.added.marketId, 5, 2, 3)).code)
                                    }
                                    awaitDispatch(initial, 3)
                                    awaitDispatch(f.added.marketId, 2)
                                    restoredFunds.assertHealthy()
                                    restoredMatching.assertHealthy()
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun initializeAndRest() =
        client(funds).use { control ->
            val init = SplitOrderDeliveryCommand.InitializeRole(f.original.topologySha256)
            assertEquals("INITIALIZED", client(matching).use { it.request(init).code })
            assertEquals("INITIALIZED", control.request(init).code)
            val balance = OpeningBalance("opening", buyer, AssetId("USDT"), Amount(1_000_000))
            val payload = DevelopmentBalanceCommandPayload(balance, "opening", Instant.EPOCH)
            assertEquals("PREPARED", control.request(SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Funding(payload))).code)
            assertEquals("ISSUED", control.request(SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Rotate(buyer, 0, 0))).code)
            val result = PolicyTransfer.transfer(f.first).map { control.send(it) }.last()
            assertEquals(PolicyOutcome.APPLIED, result.decision?.outcome)
            val maker = control.request(buy(initial, 1, 1, 1))
            assertEquals("ACCEPTED", maker.code)
            awaitDispatch(initial, 1)
            assertNotNull(maker.control?.admission)
        }

    private fun stage(install: PolicyFrame) =
        client(matching).use { engine ->
            client(funds).use { control ->
                for (frame in PolicyTransfer.transfer(f.second).dropLast(1)) assertEquals("READY", control.send(frame).status)
                assertEquals("READY", engine.send(PolicyExpansion.probe(f.original, f.second)).status)
                assertEquals("READY", control.send(PolicyExpansion.lock(f.second)).status)
                assertEquals("LOCKED", control.send(PolicyTransfer.transfer(f.second, true).last()).status)
                val result = engine.send(install)
                assertEquals(PolicyOutcome.APPLIED, result.decision?.outcome)
                result
            }
        }

    private fun activate(commit: PolicyFrame) {
        client(funds).use { control ->
            val malformed =
                PolicyFrame(
                    PolicyAction.COMMIT_MARKETS,
                    commit.lineage,
                    commit.changeSeq,
                    commit.changeId,
                    commit.previousHash,
                    commit.commandHash,
                    commit.totalBytes,
                    payload = commit.payload.dropLast(1).toByteArray(),
                )
            assertEquals("INVALID", control.send(malformed).status)
            val decision = control.send(commit)
            assertEquals(PolicyOutcome.APPLIED, decision.decision?.outcome)
            assertEquals(decision, control.send(commit))
            assertEquals("MARKET_PREPARING", control.request(buy(f.added.marketId, 3, 2, 2)).code)
            val frames = PolicyTransfer.transfer(f.third)
            for (frame in frames.dropLast(1)) assertEquals("READY", control.send(frame).status)
            assertEquals("INVALID_PHASE", control.send(frames.last()).status)
            val next = PolicyExpansion.next(f.original, f.second)
            assertEquals(PolicyOutcome.APPLIED, control.send(PolicyExpansion.open(next, f.third)).decision?.outcome)
        }
    }

    private fun buy(
        market: MarketId,
        sequence: Long,
        version: Long,
        revision: Long,
    ): SplitOrderDeliveryCommand.Control {
        val intent =
            OrderIntent(
                market,
                version,
                Side.BUY,
                OrderType.LIMIT,
                TimeInForce.GTC,
                Price(500),
                Quantity(2),
                expectedMarketRevision = revision,
                expectedMemberRevision = 0,
            )
        return SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Admit(RequestToken(buyer, 0, 1, sequence), intent))
    }

    private fun SplitOrderDeliveryClient.send(frame: PolicyFrame) =
        request(SplitOrderDeliveryCommand.ApplyPolicy(frame, PolicySignature.sign(frame, f.privateKey))).let {
            assertEquals("POLICY", it.code)
            assertNotNull(it.policy)
        }

    private fun endpoint(
        driver: MediaDriver,
        cluster: ArchiveReplayCluster,
        ingress: String,
    ) = SplitOrderDeliveryEndpoint(driver.aeronDirectoryName(), ingress, "127.0.0.1:0", cluster.settings.clusterId, 2)

    private fun client(endpoint: SplitOrderDeliveryEndpoint) = SplitOrderDeliveryClient(endpoint, 10_000)

    private fun awaitDispatch(
        market: MarketId,
        through: Long,
    ) {
        client(funds).use { control ->
            await("settlement ${market.value} $through") {
                val progress = control.request(SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Progress)).control
                val latest = progress?.markets?.singleOrNull { it.marketId == market.value }
                latest?.settledDispatchThrough == through && latest.settledResultThrough == through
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
            await("snapshot ${cluster.settings.role}") {
                control.poll()
                cluster.assertHealthy()
                context.snapshotCounter().get() > before &&
                    ClusterControl.ToggleState.get(context.controlToggleCounter()) == ClusterControl.ToggleState.NEUTRAL
            }
        }
    }

    private fun await(
        label: String,
        condition: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(20)
        }
        error("Timed out waiting for $label")
    }
}
