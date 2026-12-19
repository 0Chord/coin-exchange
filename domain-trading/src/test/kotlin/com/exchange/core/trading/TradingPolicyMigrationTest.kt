package com.exchange.core.trading

import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.fee.FeeRate
import com.exchange.core.fee.MakerTakerFeeRates
import com.exchange.core.market.MarketDefinition
import com.exchange.core.market.OrderRules
import com.exchange.core.market.PriceTickBand
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.trading.funding.state.FundsResultStatus
import com.exchange.core.trading.history.checkpoint.BoundedFundingRecoveryState
import com.exchange.core.trading.matching.ReservedMatchingState
import com.exchange.core.trading.policy.PolicyCodec
import com.exchange.core.trading.policy.PolicyMemberChange
import com.exchange.core.trading.policy.PolicyOutcome
import com.exchange.core.trading.policy.PolicySnapshot
import com.exchange.core.trading.policy.PolicyTier
import com.exchange.core.trading.policy.PolicyTopology
import com.exchange.core.trading.policy.PolicyTransfer
import com.exchange.core.trading.policy.PolicyValidation
import com.exchange.core.trading.policy.TradingPolicyChange
import com.exchange.core.trading.policy.TradingPolicyRelease
import com.exchange.core.trading.request.AdmissionCode
import com.exchange.core.trading.request.AdmissionReply
import com.exchange.core.trading.request.CancelIntent
import com.exchange.core.trading.request.CancelReply
import com.exchange.core.trading.request.OrderIntent
import com.exchange.core.trading.request.RequestToken
import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class TradingPolicyMigrationTest {
    private val f = FundsResultTestFixture(1_000, 2_000, inputContractVersion = 2, quoteAssetScale = 0)
    private var funds = f.owner()
    private var matching = f.matching()
    private val genesis = PolicyTopology.seed(f.manifest, f.configuration.assignments)
    private var release = genesis
    private var parent = ""
    private var sequence = 0L
    private var position = 100L
    private val market = f.a.marketId
    private val key = RequestToken(f.seller, 0, 1, 1)
    private val old = OrderIntent(market, 7, Side.SELL, OrderType.LIMIT, TimeInForce.GTC, Price(1_005), Quantity(5))

    init {
        f.fund(funds, f.buyer, f.quote, 100_000)
        f.fund(funds, f.seller, f.a.baseAssetId, 20)
        funds.rotateEpoch(f.buyer, 0, 0)
        funds.rotateEpoch(f.seller, 0, 0)
    }

    private fun publish(
        next: TradingPolicyRelease?,
        assignments: List<PolicyMemberChange> = emptyList(),
        expected: PolicyOutcome = PolicyOutcome.APPLIED,
    ) {
        val change = TradingPolicyChange("1:2", ++sequence, "request-$sequence", parent, 7, release.version, next, assignments)
        val frames = PolicyTransfer.transfer(change)
        val decision = assertNotNull(frames.map { funds.policy(it, position++) }.last().decision)
        assertEquals(expected, decision.outcome)
        parent = PolicyCodec.hash(PolicyCodec.encodeChange(change))
        if (next != null && expected == PolicyOutcome.APPLIED) release = next
    }

    private fun first() =
        PolicyValidation.revise(
            genesis,
            genesis.copy(
                version = 1,
                tiers = genesis.tiers + PolicyTier("PLATINUM", "우대", true),
                markets =
                    genesis.markets.map {
                        it.copy(
                            bands = listOf(PriceTickBand(10, 10)),
                            scheduleVersion = 2,
                            rates = it.rates + ("PLATINUM" to MakerTakerFeeRates(FeeRate.ZERO, FeeRate.ZERO)),
                        )
                    },
            ),
        )

    private fun execute(seq: Long) {
        val dispatch = funds.pendingDispatch(f.configuration.stream(market), seq, 1, 65_536).entries.single()
        val result = f.match(matching, dispatch)
        assertEquals(FundsResultStatus.APPLIED, f.apply(funds, result).status)
    }

    private fun restart() {
        val saved = matching.recoveryState()
        matching = ReservedMatchingState(saved.configuration).also { it.restore(saved) }
        funds = f.owner(false).also { it.restoreFundsRecoveryState(funds.fundsRecoveryState(), f.calculator) }
    }

    private fun buy(
        user: UserId,
        seq: Long,
        revision: Long,
    ) = funds.admit(
        RequestToken(user, 0, 1, seq),
        OrderIntent(
            market,
            7,
            Side.BUY,
            OrderType.LIMIT,
            TimeInForce.GTC,
            Price(1_010),
            Quantity(2),
            expectedMarketRevision = 1,
            expectedMemberRevision = revision,
        ),
        f.at,
    )

    @Test
    fun `등록한 원화 호가표 전체를 초기 정책에 포함하되 BTC와 PEPE의 유효 가격은 각각 유지한다`() {
        val krw = AssetId("KRW")
        val initialRules =
            OrderRules.initial(krw, 8, listOf(PriceTickBand(1, 1), PriceTickBand(10_000_000_000, 100_000_000)), 100, 500_000_000_000)
        val btc = MarketDefinition(MarketId("BTC-KRW"), AssetId("BTC"), krw, 8, 100_000_000, 1, 500, initialRules)
        val pepe = MarketDefinition(MarketId("PEPE-KRW"), AssetId("PEPE"), krw, 0, 1, 1, 500, initialRules)
        val original = FundsResultTestFixture(firstMarket = btc, secondMarket = pepe, inputContractVersion = 2)
        val seed = PolicyTopology.seed(original.manifest, original.configuration.assignments)
        val published = PolicyValidation.revise(seed, seed.copy(version = 1))
        for (rules in published.markets) {
            assertEquals(initialRules.bands, rules.bands)
            val market = original.contexts.single { it.market.marketId == rules.marketId }.market
            for (limit in rules.limits) {
                val definition = PolicyValidation.definition(rules, limit, market.baseAssetScale)
                assertEquals(market.priceBands(), definition.priceBands())
            }
        }
    }

    @Test
    fun `복구 시 같은 버전에서 등급이 사라지거나 요율 원본이 바뀌면 주문을 다시 열지 않는다`() {
        publish(first(), listOf(PolicyMemberChange(f.buyer, 0, "PLATINUM")))
        val approved = assertIs<AdmissionReply.Recorded>(buy(f.buyer, 1, 1))
        assertEquals(AdmissionCode.ACCEPTED, approved.receipt.code)
        val financial = funds.fundsRecoveryState().financial
        val snapshot = assertNotNull(financial.policySnapshot)

        fun load(value: PolicySnapshot) {
            val state =
                with(financial) {
                    BoundedFundingRecoveryState(
                        manifest,
                        lifecycle,
                        balances,
                        feeRevenueByAsset,
                        usedBalances,
                        preparations,
                        accounts,
                        liveOrders,
                        markets,
                        inbox,
                        lastAdmissionSequence,
                        lastPreparationSequence,
                        preparationCanonicalBytes,
                        incident,
                        value,
                    )
                }
            f.owner(false).restoreRecoveryState(state, f.calculator, restoreActiveDispatchBytes = true, allowImmediateLimit = true)
        }
        load(snapshot)
        assertFailsWith<IllegalArgumentException> { load(snapshot.copy(members = emptyList())) }
        val normal = snapshot.members.single().copy(tierId = "NORMAL")
        assertFailsWith<IllegalArgumentException> { load(snapshot.copy(members = listOf(normal))) }
        val changed = release.copy(markets = release.markets.map { it.copy(scheduleVersion = it.scheduleVersion + 1) })
        assertFailsWith<IllegalArgumentException> { load(snapshot.copy(release = changed)) }
    }

    @Test
    fun `첫 발행 전 대기하던 승인도 최초 지정가로 체결하고 정지된 자산의 취소와 반환을 유지한다`() {
        val maker = assertIs<AdmissionReply.Recorded>(funds.admit(key, old, f.at))
        assertNull(maker.receipt.stamp)
        publish(first(), listOf(PolicyMemberChange(f.buyer, 0, "PLATINUM")))
        restart()
        assertEquals(maker.copy(newlyRecorded = false), funds.admit(key, old, f.at))
        assertEquals(AdmissionReply.Refused("REQUEST_CONTENT_CONFLICT"), funds.admit(key, old.copy(quantity = Quantity(4)), f.at))
        assertEquals(AdmissionReply.Refused("POLICY_CHANGED"), funds.admit(key.copy(sequence = 2), old, f.at))
        execute(1)
        assertEquals(AdmissionReply.Refused("POLICY_CHANGED"), buy(f.buyer, 1, 0))
        val taker = assertIs<AdmissionReply.Recorded>(buy(f.buyer, 1, 1))
        assertEquals("PLATINUM", taker.receipt.stamp?.tierId)
        execute(2)
        f.assertBalance(funds, f.seller, f.quote, 2_008)
        f.assertBalance(funds, f.buyer, f.quote, 97_990)
        assertEquals(BigInteger.TWO, funds.fundsRecoveryState().financial.feeRevenueByAsset[f.quote])
        val stopped =
            release.copy(
                parentVersion = 1,
                version = 2,
                assets = release.assets.map { if (it.assetId == f.quote) it.copy(enabled = false) else it },
            )
        publish(PolicyValidation.revise(release, stopped))
        restart()
        assertEquals(taker.copy(newlyRecorded = false), buy(f.buyer, 1, 1))
        assertEquals(AdmissionReply.Refused("POLICY_CHANGED"), buy(f.buyer, 2, 1))
        val stoppedIntent = old.copy(price = Price(1_020), expectedMarketRevision = 2, expectedMemberRevision = 0)
        val denied = assertIs<AdmissionReply.Recorded>(funds.admit(key.copy(sequence = 2), stoppedIntent, f.at))
        assertEquals(AdmissionCode.REJECTED, denied.receipt.code)
        assertEquals("MARKET_CLOSED", denied.receipt.reason?.name)
        val cancel = CancelIntent(market, assertNotNull(maker.receipt.orderId), 7)
        val token = key.copy(sequence = 3)
        val result = assertIs<CancelReply.Recorded>(funds.admitCancel(token, cancel))
        execute(3)
        restart()
        assertEquals(result.copy(newlyRecorded = false), funds.admitCancel(token, cancel))
        assertEquals(denied.copy(newlyRecorded = false), funds.admit(key.copy(sequence = 2), stoppedIntent, f.at))
        f.assertBalance(funds, f.seller, f.a.baseAssetId, 18)
        f.assertConserved(funds)
    }

    @Test
    fun `기본 등급 복귀는 미배정과 구분하고 다른 회원의 배정이나 이름 변경은 기존 주문 기대값을 무효화하지 않는다`() {
        publish(first(), listOf(PolicyMemberChange(f.buyer, 0, "PLATINUM")))
        val approved = assertIs<AdmissionReply.Recorded>(buy(f.buyer, 1, 1))
        execute(1)
        publish(null, listOf(PolicyMemberChange(f.seller, 0, "NORMAL")))
        val renamed =
            release.copy(
                parentVersion = 1,
                version = 2,
                assets = release.assets.map { it.copy(displayName = "자산 ${it.assetId.value}") },
            )
        publish(PolicyValidation.revise(release, renamed))
        val next = assertIs<AdmissionReply.Recorded>(buy(f.buyer, 2, 1))
        assertEquals(2L, next.receipt.stamp?.policyVersion)
        assertEquals(1L, next.receipt.stamp?.marketRevision)
        val remove =
            PolicyValidation.revise(
                release,
                release.copy(
                    version = 3,
                    parentVersion = 2,
                    tiers = genesis.tiers,
                    markets = release.markets.map { it.copy(scheduleVersion = 3, rates = it.rates - "PLATINUM") },
                ),
            )
        publish(remove, expected = PolicyOutcome.REJECTED)
        restart()
        publish(null, listOf(PolicyMemberChange(f.buyer, 1, null)))
        restart()
        assertEquals(approved.copy(newlyRecorded = false), buy(f.buyer, 1, 1))
        assertEquals(AdmissionReply.Refused("POLICY_CHANGED"), buy(f.buyer, 3, 0))
        val normal = assertIs<AdmissionReply.Recorded>(buy(f.buyer, 3, 2))
        assertEquals(false, normal.receipt.stamp?.assigned)
        assertEquals("NORMAL", normal.receipt.stamp?.tierId)
        publish(remove)
        restart()
        execute(2)
        execute(3)
        assertEquals(normal.copy(newlyRecorded = false), buy(f.buyer, 3, 2))
    }
}
