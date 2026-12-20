package com.exchange.core.api.market.infrastructure.persistence

import com.exchange.core.api.market.api.PolicyAdminController
import com.exchange.core.api.market.api.PolicyAdminTestConfig
import com.exchange.core.api.market.api.PolicyDocument
import com.exchange.core.api.market.application.model.PolicyApproval
import com.exchange.core.api.market.application.model.PolicyCommandKey
import com.exchange.core.api.market.application.model.PolicyConfiguration
import com.exchange.core.api.market.application.model.PolicyConflict
import com.exchange.core.api.market.application.model.PolicyDraft
import com.exchange.core.api.market.application.model.PolicyReview
import com.exchange.core.api.market.application.port.PolicyDelivery
import com.exchange.core.api.trading.infrastructure.aeron.MarketConfigurationDatabase
import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.common.UserId
import com.exchange.core.fee.FeeRate
import com.exchange.core.fee.MakerTakerFeeRates
import com.exchange.core.market.PriceTickBand
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.trading.policy.PolicyAsset
import com.exchange.core.trading.policy.PolicyAssignment
import com.exchange.core.trading.policy.PolicyCodec
import com.exchange.core.trading.policy.PolicyDecision
import com.exchange.core.trading.policy.PolicyLimit
import com.exchange.core.trading.policy.PolicyMarket
import com.exchange.core.trading.policy.PolicyMarketStatus
import com.exchange.core.trading.policy.PolicyMemberChange
import com.exchange.core.trading.policy.PolicyOutcome
import com.exchange.core.trading.policy.PolicyTier
import com.exchange.core.trading.policy.TradingPolicyChange
import com.exchange.core.trading.policy.TradingPolicyRelease
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.TestInstance
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.mock.env.MockEnvironment
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.sql.SQLException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PostgresPolicyStoreTest {
    private val database = MarketConfigurationDatabase()
    private val settings = MarketConfigurationDatabaseSettings.from(database.environment(1, ""))
    private val market = MarketId("BTC-KRW")
    private val pair = PolicyAssignment(market, 0, "3:4", 1)
    private val btc = AssetId("BTC")
    private val krw = AssetId("KRW")
    private val rates = MakerTakerFeeRates(FeeRate(300), FeeRate(500))
    private val seed =
        TradingPolicyRelease(
            0,
            0,
            1,
            "1".repeat(64),
            "BASIC",
            listOf(PolicyAsset(btc, 0, "BTC", true), PolicyAsset(krw, 0, "KRW", true)),
            listOf(PolicyTier("BASIC", "Basic", true), PolicyTier("VIP5", "Fifth", true)),
            listOf(
                PolicyMarket(
                    market,
                    btc,
                    krw,
                    1,
                    1,
                    null,
                    PolicyMarketStatus.OPEN,
                    0,
                    listOf(PriceTickBand(1, 1)),
                    Side.entries.map { PolicyLimit(OrderType.LIMIT, it, 1, 1000000, setOf(TimeInForce.GTC)) },
                    "DEFAULT",
                    1,
                    mapOf("BASIC" to rates, "VIP5" to MakerTakerFeeRates(FeeRate.ZERO, FeeRate.ZERO)),
                ),
            ),
        )
    private val draft =
        PolicyDraft(
            0,
            1,
            0,
            "Change tick",
            seed.copy(version = 1, markets = listOf(seed.markets.single().copy(bands = listOf(PriceTickBand(10, 10))))),
            listOf(PolicyMemberChange(UserId("member"), 0, "VIP5")),
        )

    @AfterAll
    fun close() = database.close()

    private fun store(venue: String = UUID.randomUUID().toString()) =
        PostgresPolicyStore(settings, venue, "1:2").apply { initialize(seed, listOf(pair)) }

    private fun PolicyReview.approval() = PolicyApproval(draftId, revision, sha256)

    private fun PolicyReview.request() =
        PolicyCommandKey(draftId, revision, sha256, draft.expectedConfigurationVersion, draft.expectedPolicyVersion, kind)

    private fun TradingPolicyChange.decision(outcome: PolicyOutcome = PolicyOutcome.APPLIED) =
        PolicyDecision(
            changeSeq,
            changeId,
            PolicyCodec.hash(PolicyCodec.encodeChange(this)),
            outcome,
            changeSeq * 10,
            expectedConfigurationVersion,
            release?.version?.takeIf { outcome == PolicyOutcome.APPLIED } ?: expectedPolicyVersion,
        )

    @Test
    fun `새 구성은 준비·취소 뒤에는 보이지 않고 확정된 계획만 순서대로 재구성된다`() {
        val venue = UUID.randomUUID().toString()
        val canonical = "next-config".toByteArray()
        val nextMarket = MarketId("ETH-KRW")
        val nextAsset = AssetId("ETH")
        val store = store(venue)
        val managed =
            PostgresPolicyStore(settings, venue, "1:2", planner = { applied, candidate ->
                assertTrue(applied.isEmpty())
                assertEquals(2L, candidate?.release?.configurationVersion)
                PolicyConfiguration(canonical, mapOf(market to 1L, nextMarket to 2L))
            })
        val extra = seed.markets.single().copy(marketId = nextMarket, baseAssetId = nextAsset, status = PolicyMarketStatus.PREPARING)
        val release =
            seed.copy(
                configurationVersion = 2,
                version = 1,
                assets = seed.assets + seed.assets.first().copy(assetId = nextAsset),
                markets = seed.markets + extra,
            )
        val proposal =
            draft.copy(
                release = release,
                members = emptyList(),
                addedMarkets = listOf(PolicyAssignment(nextMarket, 1, "3:4", 1)),
            )
        val review = managed.edit("new", proposal, "editor")
        assertEquals(PolicyCodec.hash(canonical), review.draft.release?.configurationHash)
        managed.approve(1, review.approval(), "approver")
        managed.request("first", review.request(), "approver")
        assertTrue(store.appliedChanges().isEmpty())
        managed.relay { change, _ -> change.decision(PolicyOutcome.ABORTED) }
        assertTrue(store.appliedChanges().isEmpty())
        managed.request("second", review.request(), "approver")
        managed.relay { change, _ -> change.decision().copy(configurationVersion = 2) }
        assertEquals("second", store.appliedChanges().single().changeId)
        database.connection().use { db ->
            db.createStatement().use { s ->
                assertFailsWith<SQLException> {
                    s.execute("insert into trading_policy.market_assignment values ('$venue', 1, 'ETH-KRW', 1, '3:4', 1, 1)")
                }
                assertFailsWith<SQLException> {
                    s.execute("update trading_policy.policy_outbox set command='broken' where venue_id='$venue' and change_seq=2")
                }
                s.execute("update trading_policy.policy_head set last_seq=0 where venue_id='$venue'")
                assertFailsWith<IllegalStateException> { store.appliedChanges() }
            }
        }
    }

    @Test
    fun `승인 지문이나 기준이 바뀌면 재검토하고 봉인 뒤 자식 행 추가를 막는다`() {
        val venue = UUID.randomUUID().toString()
        val store = store(venue)
        val first = store.edit("draft", draft, "editor")
        assertEquals(first, store.validate("draft"))
        assertFailsWith<PolicyConflict> { store.approve(1, first.approval(), "editor") }
        val other = draft.copy(reason = "New reason")
        assertFailsWith<PolicyConflict> { store.edit("draft", other, "editor") }
        val second = store.edit("draft", other.copy(expectedRevision = 1), "editor")
        assertFailsWith<PolicyConflict> { store.approve(1, first.approval(), "approver") }
        assertFailsWith<PolicyConflict> { store.approve(1, second.approval().copy(sha256 = first.sha256), "approver") }
        store.approve(1, second.approval(), "approver")
        store.approve(1, second.approval(), "approver")
        database.connection().use { db ->
            db.createStatement().use { s ->
                assertFailsWith<SQLException> {
                    s.execute(
                        "insert into trading_policy.tick_band select venue_id,p,table_id,100,10 from trading_policy.tick_table where p=1 and venue_id='$venue'",
                    )
                }
            }
        }
        assertEquals(0, store.active().version)
    }

    @Test
    fun `응답 유실과 재시작 후 같은 확정 결과로만 회원과 공개 위치를 전진시킨다`() {
        val venue = UUID.randomUUID().toString()
        val store = store(venue)
        val review = store.edit("draft", draft, "editor")
        store.approve(1, review.approval(), "approver")
        val request = review.request()
        val registered = store.request("id", request, "deploy")
        assertEquals(registered, store.request("id", request, "deploy"))
        assertFailsWith<PolicyConflict> { store.request("id", request.copy(expectedPolicyVersion = 1), "deploy") }
        assertFailsWith<PolicyConflict> { store.request("other", request, "deploy") }
        store.publishCurrentOrSeed { proof, previous ->
            assertEquals(0L, proof.release.version)
            assertNull(previous)
            "1".repeat(64)
        }
        store.publishCurrentOrSeed { _, previous -> checkNotNull(previous) }
        lateinit var decision: PolicyDecision
        store.relay(
            PolicyDelivery { change, _ ->
                decision = change.decision()
                null
            },
        )
        assertEquals("UNCONFIRMED", store.status("id").stage)
        assertNull(store.current("member").tierId)
        assertEquals(0, store.active().version)
        val resumed = store(venue)
        resumed.relay(
            PolicyDelivery { change, _ ->
                assertEquals(decision, change.decision())
                decision
            },
        )
        assertEquals("APPLIED", resumed.status("id").stage)
        val replaced = seed.copy(markets = listOf(seed.markets.single().copy(bands = listOf(PriceTickBand(10, 10)))))
        val conflict = assertFailsWith<PolicyConflict> { resumed.initialize(replaced, listOf(pair)) }
        assertEquals("WRONG_SEED", conflict.code)
        assertEquals(1L, store(venue).active().version)
        assertEquals(10L, resumed.applied().logPosition)
        assertEquals("VIP5", resumed.current("member").tierId)
        assertEquals(1L, resumed.current("member").memberRevision)
        assertEquals(0L, resumed.current("other").memberRevision)
        assertFailsWith<PolicyConflict> { resumed.request("late", request, "deploy") }
        resumed.publishCurrent { "2".repeat(64) }
        assertEquals("PUBLISHED", resumed.status("id").stage)
        assertFailsWith<PolicyConflict> { resumed.published(resumed.applied(), "3".repeat(64)) }
        val back = PolicyMemberChange(UserId("member"), 1, null)
        val revert = resumed.edit("revert", draft.copy(expectedPolicyVersion = 1, release = null, members = listOf(back)), "editor")
        resumed.approve(null, revert.approval(), "approver")
        resumed.request("back", revert.request(), "deploy")
        resumed.relay(
            PolicyDelivery { change, _ ->
                assertEquals(decision.commandHash, change.previousHash)
                change.decision()
            },
        )
        assertEquals(2L, resumed.current("member").memberRevision)
        assertNull(resumed.current("member").tierId)
        assertEquals(1L, resumed.active().version)
        assertEquals("PUBLISHED", resumed.status("back").stage)
        database.connection().use { db ->
            db.createStatement().use { s ->
                assertFailsWith<SQLException> {
                    s.execute(
                        """insert into trading_policy.member_assignment
                        select venue_id,user_id,3,tier_id,change_id,p,log_position from trading_policy.member_assignment
                        where venue_id='$venue' and change_id='back'""",
                    )
                }
                s.execute("delete from trading_policy.member_current where venue_id='$venue' and user_id='member'")
            }
        }
        assertFailsWith<IllegalStateException> { resumed.current("member") }
        assertFailsWith<IllegalStateException> {
            resumed.edit("rewind", draft.copy(expectedPolicyVersion = 1, release = null), "editor")
        }
    }

    @Test
    fun `본문 지문만 맞는 미승인 실행 명령은 작업자가 서명하지 않는다`() {
        val venue = UUID.randomUUID().toString()
        val store = store(venue)
        val review = store.edit("draft", draft.copy(members = emptyList()), "editor")
        store.approve(1, review.approval(), "approver")
        val approved = requireNotNull(review.draft.release)
        val changed = approved.copy(markets = listOf(approved.markets.single().copy(bands = listOf(PriceTickBand(5, 5)))))
        val body = PolicyCodec.encodeChange(TradingPolicyChange("1:2", 1, "manual", "", 1, 0, changed))
        database.connection().use { db ->
            db.createStatement().use { s ->
                s.execute(
                    """insert into trading_policy.change_request
                    (venue_id,change_id,kind,draft_id,revision,sha256,expected_c,expected_p,requester)
                    values ('$venue','manual','POLICY','draft',1,'${review.sha256}',1,0,'direct')""",
                )
            }
            db
                .prepareStatement(
                    """insert into trading_policy.policy_outbox
                (venue_id,lineage,change_seq,change_id,previous_hash,command_hash,command)
                values (?,'1:2',1,'manual','',?,?)""",
                ).use {
                    it.setString(1, venue)
                    it.setString(2, PolicyCodec.hash(body))
                    it.setBytes(3, body)
                    it.executeUpdate()
                }
        }
        var sent = false
        assertFailsWith<IllegalStateException> {
            store.relay { _, _ ->
                sent = true
                null
            }
        }
        assertFalse(sent)
        assertEquals(0L, store.active().version)
    }

    @Test
    fun `만료된 임대의 지연 실패가 새 작업자의 결과를 되돌리지 않고 발송 중 편집은 이후 승인에만 쓰인다`() {
        val venue = UUID.randomUUID().toString()
        val first = store(venue)
        val second = store(venue)
        val review = first.edit("draft", draft, "editor")
        first.approve(1, review.approval(), "approver")
        first.request("id", review.request(), "deployer")
        first.edit("draft", draft.copy(expectedRevision = 1, reason = "revision two", members = emptyList()), "editor")
        first.relay { original, _ ->
            assertEquals(draft.members, original.members)
            database.connection().use { db ->
                db.createStatement().use {
                    it.execute("update trading_policy.policy_outbox set lease_until=clock_timestamp() where venue_id='$venue'")
                }
            }
            second.relay { retry, _ ->
                assertEquals(original, retry)
                retry.decision()
            }
            null
        }
        val confirmed = first.status("id")
        assertEquals("APPLIED", confirmed.stage)
        assertEquals(2L, confirmed.attempts)
        assertEquals(1L, first.current("member").memberRevision)
        assertEquals(confirmed, first.request("id", review.request(), "deployer"))
    }

    @Test
    fun `한 회원의 잘못된 식별자로 배치 전체를 승인 전에 거절한다`() {
        val store = store()
        for (invalid in listOf("client:other", "client\u0000other", "가".repeat(86))) {
            val invalidMember = PolicyMemberChange(UserId(invalid), 0, "VIP5")
            assertFailsWith<IllegalArgumentException> {
                store.edit("wrong-member", draft.copy(members = draft.members + invalidMember), "editor")
            }
        }
        assertEquals(1L, store.edit("wrong-member", draft, "editor").revision)
    }

    @Test
    fun `전송 중 DB 잠금을 풀고 두 번째 작업자의 중복 발송과 틀린 결과를 차단한다`() {
        val venue = UUID.randomUUID().toString()
        val store = store(venue)
        val second = store(venue)
        val review = store.edit("draft", draft, "editor")
        store.approve(1, review.approval(), "approver")
        store.request("id", review.request(), "deploy")
        val sending = CountDownLatch(1)
        val complete = CountDownLatch(1)
        Executors.newSingleThreadExecutor().use { executor ->
            val first =
                executor.submit {
                    store.relay(
                        PolicyDelivery { _, _ ->
                            sending.countDown()
                            complete.await(5, TimeUnit.SECONDS)
                            null
                        },
                    )
                }
            assertTrue(sending.await(5, TimeUnit.SECONDS))
            assertFalse(second.relay(PolicyDelivery { _, _ -> error("duplicate lease") }))
            assertTrue(second.abort("id", "operator").abortRequested)
            complete.countDown()
            first.get()
        }
        assertFailsWith<PolicyConflict> {
            second.relay(PolicyDelivery { change, _ -> change.decision().copy(commandHash = "0".repeat(64)) })
        }
        store.relay(
            PolicyDelivery { change, abort ->
                assertTrue(abort)
                change.decision(PolicyOutcome.ABORTED)
            },
        )
        assertEquals("ABORTED", store.status("id").stage)
        assertNull(store.current("member").tierId)
        assertEquals(0, store.active().version)
    }

    @Test
    fun `거래 WAS 관리 설정으로 인증과 역할을 검사하고 승인한 초안을 실제 DB에서 발송한다`() {
        val json = jacksonObjectMapper()
        val operators =
            listOf("editor" to "EDIT+READ", "reviewer" to "APPROVE+READ", "distributor" to "DEPLOY+MEMBERS+READ")
                .joinToString(",") { (user, roles) -> "$user:${PolicyCodec.hash(user.toByteArray())}:$roles" }
        AnnotationConfigApplicationContext().use { context ->
            val environment = MockEnvironment()
            database.environment(1, "").forEach { (key, value) -> environment.setProperty(key, value) }
            environment.setProperty("exchange.policy-admin.enabled", "true")
            environment.setProperty("exchange.policy-admin.operators", operators)
            context.environment = environment
            context.beanFactory.registerSingleton("seed", seed)
            context.register(PolicyAdminTestConfig::class.java)
            context.refresh()
            val http = MockMvcBuilders.standaloneSetup(context.getBean(PolicyAdminController::class.java)).build()
            val active = "/api/admin/policy-releases/active"
            val drafts = "/api/admin/policy-drafts/demo"
            val releases = "/api/admin/policy-releases/1"
            val changes = "/api/admin/policy-changes/run"

            fun send(
                path: String,
                token: String,
                body: String,
            ) = http.perform(put(path).header("Authorization", "Bearer $token").contentType("application/json").content(body))
            http.perform(get(active)).andExpect(status().isUnauthorized)
            http.perform(get(active).header("Authorization", "Bearer invalid")).andExpect(status().isUnauthorized)
            val initial =
                http
                    .perform(get(active).header("Authorization", "Bearer editor"))
                    .andExpect(status().isOk)
                    .andReturn()
                    .response.contentAsString
            assertTrue(initial.contains("\"tick\":\"1\""))
            val release = initial.replace("\"version\":0", "\"version\":1")
            val document =
                """{"expectedRevision":0,"expectedConfigurationVersion":1,"expectedPolicyVersion":0,
                   "reason":"tier change","release":$release,
                   "members":[{"userId":"member","expectedRevision":0,"tierId":"VIP5"}]}"""
            send(drafts, "reviewer", document).andExpect(status().isForbidden)
            send(drafts, "editor", document.replace("\"tick\":\"1\"", "\"tick\":1.0")).andExpect(status().isBadRequest)

            fun invalidAmountCode(amount: Long): String {
                val terms = seed.markets.single()
                val narrowed =
                    terms.copy(
                        bands = listOf(PriceTickBand(2, 1), PriceTickBand(50_000, 50_000)),
                        limits = terms.limits.map { it.copy(minimumAmount = amount, maximumAmount = amount) },
                    )
                val candidate = PolicyDocument.write(seed.copy(version = 1, markets = listOf(narrowed)))
                val rejected =
                    send(drafts, "editor", document.replace(release, candidate.toString()))
                        .andExpect(status().isBadRequest)
                        .andReturn()
                        .response.contentAsString
                return json.readTree(rejected).path("code").asString()
            }
            assertEquals("INVALID_POLICY", invalidAmountCode(50_021))
            assertEquals("ORDER_VALIDATION_BUDGET_EXCEEDED", invalidAmountCode(10_007L * 20_011L))
            send(drafts, "editor", document).andExpect(status().isOk)
            val check =
                http
                    .perform(post("$drafts/validate").header("Authorization", "Bearer reviewer"))
                    .andExpect(status().isOk)
                    .andReturn()
                    .response.contentAsString
            val approval = """{"draftId":"demo","revision":1,"sha256":"${json.readTree(check).path("sha256").asString()}"}"""
            send(releases, "editor", approval).andExpect(status().isForbidden)
            send(releases, "reviewer", approval).andExpect(status().isOk)
            val change =
                approval.dropLast(1) + ""","kind":"POLICY_WITH_MEMBERS","expectedConfigurationVersion":1,"expectedPolicyVersion":0}"""
            send(changes, "distributor", change).andExpect(status().isAccepted)
            val store = context.getBean(PostgresPolicyStore::class.java)
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (store.status("run").stage != "APPLIED" && System.nanoTime() < end) Thread.sleep(100)
            assertEquals(91L, store.status("run").logPosition)
            assertEquals("VIP5", store.current("member").tierId)
        }
    }
}
