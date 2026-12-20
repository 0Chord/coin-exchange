package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.ExchangeCoreApplication
import com.exchange.core.api.market.infrastructure.configuration.MarketSettingsLoader
import com.exchange.core.api.trading.infrastructure.aeron.market.TradingConfigurationPlanner
import com.exchange.core.api.trading.infrastructure.aeron.settings.SplitClusterSettings
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitOrderDeliveryClient
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitOrderDeliveryEndpoint
import com.exchange.core.api.trading.infrastructure.codec.admission.DevelopmentBalanceCommandPayload
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingCommand
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCommand
import com.exchange.core.api.trading.infrastructure.history.snapshot.BoundedTradingStateCodec
import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.UserId
import com.exchange.core.fee.FeeRate
import com.exchange.core.fee.MakerTakerFeeRates
import com.exchange.core.ledger.opening.OpeningBalance
import com.exchange.core.market.MarketDefinition
import com.exchange.core.support.OrderQueryTestDatabase
import com.exchange.core.trading.policy.PolicyCodec
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingClusterManifest
import com.exchange.core.trading.request.topology.TradingServiceRole
import io.aeron.driver.MediaDriver
import io.aeron.driver.ThreadingMode
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestReporter
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import org.springframework.context.ConfigurableApplicationContext
import org.testcontainers.containers.GenericContainer
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.sql.DriverManager
import java.sql.SQLException
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.Properties
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PolicyManagementHttpTest {
    @TempDir lateinit var directory: Path
    private val keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    private val tokens = listOf("alice", "bob", "editor", "approver", "deploy").associateWith { UUID.randomUUID().toString() }
    private val json = jacksonObjectMapper()
    private val market = "/api/trading/v3/markets/BTC-USDT"
    private val terms = "/api/trading/v3/me/markets/BTC-USDT/terms"
    private lateinit var redis: GenericContainer<Nothing>
    private var administration = emptyMap<String, String>()
    private val fixedMarket =
        """
        [{"marketId":"BTC-USDT","baseAssetId":"BTC","quoteAssetId":"USDT",
          "baseQuantityScale":0,"quoteAssetScale":0,"priceTick":1,"quantityStep":1,
          "feePolicy":{"productType":"SPOT","feeTier":"NORMAL","scheduleVersion":1,
              "makerPartsPerMillion":500,"takerPartsPerMillion":500}}]
        """.trimIndent()
    private lateinit var redisUrl: String
    private lateinit var http: HttpClient

    @Test
    fun `두 WAS가 운영자 정책과 회원 변경을 재기동 없이 반영하고 이전 주문의 체결과 취소를 한 번만 기록한다`(reporter: TestReporter) {
        cluster { first, second, database -> verify(first, second, database, reporter) }
    }

    @Test
    fun `두 WAS가 같은 DB 최초 정책을 사용하고 정책 변경 전 주문을 원래 호가로 체결한 뒤 잔량을 한 번만 반환한다`() {
        val document =
            """
            [{"marketId":"BTC-USDT","baseAssetId":"BTC","quoteAssetId":"USDT",
              "baseQuantityScale":0,"quoteAssetScale":0,"priceTick":2,"quantityStep":1,
              "feePolicy":{"productType":"SPOT","feeTier":"NORMAL","scheduleVersion":1,
                  "makerPartsPerMillion":500,"takerPartsPerMillion":500},
              "orderRules":{"minimumAmount":8000,"maximumAmount":100000,
                  "bands":[{"fromInclusive":2,"tick":2},{"fromInclusive":10000,"tick":20}]}}]
            """.trimIndent()
        MarketConfigurationDatabase().use { admin ->
            administration = admin.register(document)
            val configured = MarketSettingsLoader.load(administration).single()
            admin.register(document.replace("8000", "99000"))
            cluster(initialMarket = configured.market) { first, second, database ->
                val release = request("$first/api/admin/policy-releases/active", "editor")
                assertEquals(0, release.path("version").asInt())
                assertEquals("8000", release.at("/markets/0/limits/0/minimumAmount").asString())
                assertEquals("2", release.at("/markets/0/bands/0/tick").asString())
                assertEquals("20", release.at("/markets/0/bands/1/tick").asString())
                admin.connection().use { db ->
                    db.createStatement().use { statement ->
                        statement.executeQuery("select tick_atoms from trading_policy.tick_band where p=0 order by from_atoms").use {
                            assertEquals(listOf(2L, 20L), buildList { while (it.next()) add(it.getLong(1)) })
                        }
                        val sql = "select count(*) from trading_policy.order_limit where p=0 and min_amount=8000 and max_amount=100000"
                        statement.executeQuery(sql).use {
                            assertTrue(it.next())
                            assertEquals(2, it.getInt(1))
                        }
                    }
                }
                verifyInitialOrder(first, second, database)
            }
        }
    }

    private fun verifyInitialOrder(
        first: String,
        second: String,
        database: OrderQueryTestDatabase,
    ) {
        for (user in listOf("alice", "bob")) {
            request("$first/api/trading/v3/channels/0/epoch", user, "POST", """{"userId":"$user","expectedEpoch":0}""")
        }
        val sell = """{"userId":"alice","channel":0,"epoch":1,"sequence":1,"expectedConfigurationVersion":1,
            "side":"SELL","orderType":"LIMIT","timeInForce":"GTC","price":5006,"quantity":3}"""
        val id = request("$first$market/orders", "alice", "POST", sell, 202).path("orderId").asString()

        fun waitFor(state: String) {
            poll({ request("$second$market/orders/$id?minAdmissionSequence=0", "alice", pending = true) }) {
                it.path("state").asString() == state && it.path("financialStatus").asString() == "APPLIED"
            }
        }
        waitFor("RESTING")
        applyPolicy(first, second, 1)
        assertEquals(id, request("$second$market/orders", "alice", "POST", sell, 202).path("orderId").asString())
        request("$second$market/orders", "bob", "POST", order("bob", 1, "BUY", 5010, 2), 202)
        waitFor("PARTIALLY_FILLED")
        applyPolicy(second, first, 2)
        val path = "$market/orders/$id/cancel"
        val cancel = """{"userId":"alice","channel":0,"epoch":1,"sequence":2,"expectedConfigurationVersion":1}"""
        val receipt = request(first + path, "alice", "POST", cancel, 202)
        val retry = request(second + path, "alice", "POST", cancel, 202)
        assertEquals(receipt.path("cancelId"), retry.path("cancelId"))
        waitFor("CANCELLED")
        val jdbc = database.jdbc()
        val settlement = jdbc.queryForMap("select price,quantity,maker_fee,taker_fee from order_query.settlement_transaction")
        assertEquals(listOf(5006L, 2L, 5L, 5L), settlement.values.toList())
        verifyFinalBalances(first, second, database, ledgerThrough = 6L, buyerUsdt = 19_983L, sellerUsdt = 10_007L)
    }

    @Test
    fun `신규 마켓은 새 구성과 공개 자료를 준비하고 개시한 뒤에만 같은 WAS에서 주문을 받는다`(reporter: TestReporter) {
        cluster(reserveMarkets = true) { first, second, database -> verifyAddition(first, second, database, reporter) }
    }

    @Test
    fun `단일 마켓 외부 복구 보호에서는 운영 API와 미전달 구성 모두 확장할 수 없다`() {
        val fixture = PolicyExpansionFixture(directory)
        val planner = TradingConfigurationPlanner(fixture.original, splitRemote = true)
        assertEquals(fixture.seed.configurationHash, planner.plan(emptyList(), null).hash)
        assertFailsWith<IllegalArgumentException> { planner.plan(emptyList(), fixture.second) }
        assertFailsWith<IllegalArgumentException> { planner.next(fixture.original, fixture.second) }
    }

    @Test
    fun `관리 DB와 Redis 장애 중에도 거래를 유지하고 지연된 확정 결과를 두 WAS에 한 번만 반영한다`(reporter: TestReporter) {
        MarketConfigurationDatabase().use { admin ->
            val password = UUID.randomUUID().toString()
            val relay = UUID.randomUUID().toString()
            val url = admin.register(fixedMarket).getValue("FUNDING_MARKET_DB_URL")
            administration =
                mapOf(
                    "FUNDING_MARKET_DB_URL" to url,
                    "FUNDING_MARKET_DB_USER" to "policy_editor",
                    "FUNDING_MARKET_DB_PASSWORD" to password,
                    "exchange.policy-admin.relay-user" to "policy_relay",
                    "exchange.policy-admin.relay-password" to relay,
                    "exchange.market-admin.enabled" to "true",
                )
            admin.connection().use { db ->
                db.createStatement().use { s ->
                    s.execute("create role policy_editor login password '$password'")
                    s.execute("create role policy_relay login password '$relay'")
                    s.execute("grant select on public.market_configuration_release to policy_editor")
                    s.execute("set search_path=trading_policy")
                    s.execute("grant usage on schema trading_policy to policy_editor,policy_relay")
                    s.execute("grant select on all tables in schema trading_policy to policy_editor,policy_relay")
                    s.execute(
                        """grant insert on asset,market,topology_release,market_assignment,tier,fee_schedule,fee_rate,policy_release,
                        tier_rule,asset_rule,tick_table,tick_band,limit_table,order_limit,market_rule,allowed_order,policy_draft,
                        draft_approval,policy_head,change_request,member_change,policy_outbox to policy_editor""",
                    )
                    s.execute("grant update(venue_id) on policy_head to policy_editor")
                    s.execute("grant update(abort_by) on policy_outbox to policy_editor")
                    s.execute("grant update(stage,lease_until,attempts) on policy_outbox to policy_relay")
                    s.execute("grant update(c,p,last_seq,last_hash,log_position) on policy_head to policy_relay")
                    s.execute("grant insert on policy_decision,member_assignment to policy_relay")
                    s.execute("grant insert,update on member_current,publication_progress to policy_relay")
                }
            }

            fun forbidden(
                user: String,
                key: String,
                operation: String,
            ) {
                DriverManager.getConnection(url, user, key).use { db ->
                    db.createStatement().use { s ->
                        assertEquals("42501", assertFailsWith<SQLException> { s.execute(operation) }.sqlState)
                    }
                }
            }
            forbidden("policy_editor", password, "update trading_policy.policy_head set last_seq=0")
            forbidden("policy_editor", password, "insert into trading_policy.policy_decision default values")
            forbidden("policy_relay", relay, "update trading_policy.policy_outbox set command='broken'")
            forbidden("policy_relay", relay, "insert into trading_policy.policy_release default values")
            cluster { first, second, orders -> outage(first, second, orders, admin, reporter) }
        }
    }

    private fun outage(
        first: String,
        second: String,
        orders: OrderQueryTestDatabase,
        admin: MarketConfigurationDatabase,
        reporter: TestReporter,
    ) {
        val legacy = "$first/api/admin/market-configurations/2"
        val oldMarket = """{"markets":[{"marketId":"BTC-USDT","baseAssetId":"BTC","quoteAssetId":"USDT","baseQuantityScale":0,
            "feePolicy":{"productType":"SPOT","feeTier":"NORMAL","scheduleVersion":1,"makerPartsPerMillion":0,"takerPartsPerMillion":0}}]}"""
        request(legacy, "approver", "PUT", oldMarket, 403)
        request("$legacy/activation", "approver", "PUT", """{"sha256":"${"1".repeat(64)}"}""", 403)
        request(first + terms, "alice", expected = 503)
        val premature = """{"expectedRevision":0,"expectedConfigurationVersion":1,"expectedPolicyVersion":0,
             "reason":"early","release":null,"members":[{"userId":"alice","expectedRevision":0,"tierId":"NORMAL"}]}"""
        request("$first/api/admin/policy-drafts/early", "editor", "PUT", premature, 400)
        assertEquals(0L, orders.jdbc().queryForObject("select count(*) from trading_policy.policy_head", Long::class.java))
        applyPolicy(first, second, 1)
        for (id in listOf("alice", "bob")) {
            request("$first/api/trading/v3/channels/0/epoch", id, "POST", """{"userId":"$id","expectedEpoch":0}""")
        }

        val release = request("$second/api/admin/policy-releases/active", "editor") as ObjectNode
        release.put("version", 2).put("parentVersion", 1)
        val marketRule = release.path("markets").path(0)
        (marketRule.path("bands").path(0) as ObjectNode).put("tick", "10").put("fromInclusive", "10")
        val draft = """{"expectedRevision":0,"expectedConfigurationVersion":1,"expectedPolicyVersion":1,
            "reason":"partition recovery","release":$release}"""
        request("$first/api/admin/policy-drafts/next", "editor", "PUT", draft)
        val digest = request("$second/api/admin/policy-drafts/next/validate", "approver", "POST").path("sha256").asString()
        val approval = """{"draftId":"next","revision":1,"sha256":"$digest"}"""
        val approve = "/api/admin/policy-releases/2"
        val sell = order("alice", 1, "SELL", 5005, 1)
        val docker = redis.dockerClient
        var maker: String
        docker.pauseContainerCmd(admin.containerId).exec()
        try {
            val unavailable = request(first + approve, "approver", "PUT", approval, 503)
            assertEquals("POLICY_STORE_UNAVAILABLE", unavailable.path("code").asString())
            maker = request("$second$market/orders", "alice", "POST", sell, 202).path("orderId").asString()
        } finally {
            docker.unpauseContainerCmd(admin.containerId).exec()
        }
        request(second + approve, "approver", "PUT", approval)
        val body = approval.dropLast(1) + ""","kind":"POLICY","expectedConfigurationVersion":1,"expectedPolicyVersion":1}"""
        val changes = "/api/admin/policy-changes/outage"

        fun status() = request(second + changes, "approver")

        fun permit(grant: Boolean) {
            admin.connection().use { db ->
                db.createStatement().use { s ->
                    val command = if (grant) "grant" else "revoke"
                    val recipient = if (grant) "to" else "from"
                    s.execute("$command insert on trading_policy.policy_decision $recipient policy_relay")
                }
            }
        }
        permit(false)
        try {
            request(first + changes, "approver", "PUT", body, 202)
            poll(::status) { it.path("stage").asString() == "UNCONFIRMED" }
            assertEquals("1", request(first + terms, "bob").path("policyVersion").asString())
            val stale = request("$first$market/orders", "bob", "POST", order("bob", 1, "BUY", 5010, 1), 409)
            assertTrue(stale.toString().contains("POLICY_CHANGED"))
            assertEquals(maker, request("$second$market/orders", "alice", "POST", sell, 202).path("orderId").asString())
        } finally {
            permit(true)
        }
        val recovered = poll(::status) { it.path("stage").asString() in setOf("APPLIED", "PUBLISHED") }
        assertTrue(recovered.path("attempts").asLong() >= 2)
        assertEquals("2", request(first + terms, "bob").path("policyVersion").asString())
        docker.pauseContainerCmd(redis.containerId).exec()
        try {
            request("$second$market/orders", "bob", "POST", order("bob", 1, "BUY", 5010, 1, 2, 0), 202)
            request("$first/api/trading/v3/markets", "bob", expected = 503)
        } finally {
            docker.unpauseContainerCmd(redis.containerId).exec()
        }
        assertEquals(0, redis.execInContainer("redis-cli", "flushdb").exitCode)
        poll(::status) { it.path("stage").asString() == "PUBLISHED" }
        poll({ request("$second/api/trading/v3/markets", "bob", pending = true) }) { it.path("policyVersion").asString() == "2" }
        poll({ request("$first$market/orders/$maker?minAdmissionSequence=0", "alice", pending = true) }) {
            it.path("state").asString() == "FILLED" && it.path("financialStatus").asString() == "APPLIED"
        }
        assertEquals(1L, orders.jdbc().queryForObject("select count(*) from order_query.settlement_transaction", Long::class.java))
        admin.connection().use { db ->
            db.createStatement().use { s ->
                s.executeQuery("select count(*) from trading_policy.policy_decision").use { rows ->
                    assertTrue(rows.next())
                    assertEquals(2L, rows.getLong(1))
                }
                s.executeQuery("select count(*) from order_query.settlement_transaction").use { rows ->
                    assertTrue(rows.next())
                    assertEquals(0L, rows.getLong(1))
                }
            }
        }
        reporter.publishEntry("relayAttempts", recovered.path("attempts").asString())
    }

    private fun cluster(
        reserveMarkets: Boolean = false,
        initialMarket: MarketDefinition? = null,
        run: (String, String, OrderQueryTestDatabase) -> Unit,
    ) {
        val lineage = ClusterLineage(41, 42)
        val settings = SplitTradingHttpTestSettings(directory, lineage)
        val port = settings.availablePorts(ArchiveReplayCluster.additionalPortOffsets + 34)
        val manifest = settings.manifest(MakerTakerFeeRates(FeeRate(500), FeeRate(500)), 8, initialMarket)
        val configured =
            TradingClusterManifest(
                lineage,
                manifest.algorithmId,
                manifest.executionArtifactSha256,
                manifest.schemaSha256,
                manifest.configurationVersion,
                manifest.markets,
                if (reserveMarkets) manifest.limits.copy(maxMarkets = 3, maxAssets = 4) else manifest.limits,
                configuredAssetScales = mapOf(AssetId("USDT") to 0),
            )
        val path = directory.resolve("policy.bin")
        Files.write(path, BoundedTradingStateCodec().encodeManifest(configured))

        fun environment(role: TradingServiceRole) =
            settings.settingsEnvironment(path, role, port, archiveQuery = true) +
                ("TRADING_POLICY_PUBLIC_KEY" to Base64.getEncoder().encodeToString(keys.public.encoded))
        val fundsEnvironment = environment(TradingServiceRole.FUNDS)
        val matchingEnvironment = environment(TradingServiceRole.MATCHING)
        val (funds, matching) =
            ArchiveReplayCluster.startBoth(
                SplitClusterSettings(fundsEnvironment).node(),
                SplitClusterSettings(matchingEnvironment).node(),
            )
        funds.use {
            matching.use {
                val files =
                    writeArchiveMemberProperties(funds, fundsEnvironment) + writeArchiveMemberProperties(matching, matchingEnvironment)
                val client =
                    MediaDriver
                        .Context()
                        .aeronDirectoryName(directory.resolve("client").toString())
                        .dirDeleteOnShutdown(true)
                        .threadingMode(ThreadingMode.SHARED)
                MediaDriver.launch(client).use { prepareArchiveTrading(it, funds, matching) }
                val initialFunds = funds.awaitLeader().node
                val initialMatching = matching.awaitLeader().node
                GenericContainer<Nothing>("redis:7.4-alpine").use { redis ->
                    this.redis = redis
                    redis.addExposedPort(6379)
                    redis.start()
                    redisUrl = "redis://${redis.host}:${redis.getMappedPort(6379)}/0"
                    OrderQueryTestDatabase().use { database ->
                        if (administration.isEmpty()) {
                            val jdbc = database.jdbc()
                            Flyway
                                .configure()
                                .dataSource(checkNotNull(jdbc.dataSource))
                                .load()
                                .migrate()
                            jdbc.update(
                                "insert into market_configuration_release(config_version, markets_document) values (?, ?)",
                                configured.configurationVersion,
                                fixedMarket,
                            )
                        }
                        startWas(database, files, funds, port, 1).use { first ->
                            startWas(database, files, funds, port, 2).use { second ->
                                HttpClient.newHttpClient().use {
                                    http = it
                                    run(wasUrl(first), wasUrl(second), database)
                                }
                                assertTrue(first.isActive && second.isActive)
                                assertSame(initialFunds, funds.awaitLeader().node)
                                assertSame(initialMatching, matching.awaitLeader().node)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun wasUrl(context: ConfigurableApplicationContext) =
        "http://127.0.0.1:${(context as ServletWebServerApplicationContext).webServer!!.port}"

    private fun startWas(
        database: OrderQueryTestDatabase,
        files: List<Path>,
        funds: ArchiveReplayCluster,
        port: Int,
        run: Int,
    ): ConfigurableApplicationContext {
        fun hash(id: String) = PolicyCodec.hash(tokens.getValue(id).toByteArray())
        val properties =
            database.properties +
                mapOf(
                    "exchange.order-query.supported-markets" to "BTC-USDT",
                    "exchange.order-query.source" to "archive",
                    "exchange.order-query.consumer-id" to "policy-http",
                    "exchange.order-query.archive-node-configs" to files.joinToString(","),
                    "exchange.order-query.order-book-enabled" to "true",
                    "TRADING_GATEWAY_RUN_ROOT" to directory.resolve("policy-gateway-$run").toString(),
                    "TRADING_GATEWAY_INGRESS_ENDPOINTS" to funds.settings.fundsIngressEndpoints,
                    "TRADING_GATEWAY_EGRESS_ENDPOINT" to "127.0.0.1:${port + 32 + run}",
                    "server.port" to "0",
                    "spring.main.banner-mode" to "off",
                    "logging.level.root" to "ERROR",
                    "FUNDING_MARKET_DB_URL" to database.properties.getValue("spring.datasource.url"),
                    "FUNDING_MARKET_DB_USER" to database.properties.getValue("spring.datasource.username"),
                    "FUNDING_MARKET_DB_PASSWORD" to database.properties.getValue("spring.datasource.password"),
                    "exchange.market-data.redis-url" to redisUrl,
                    "exchange.market-data.redis-publisher" to "true",
                    "exchange.policy-admin.enabled" to "true",
                    "exchange.policy-admin.operators" to
                        "editor:${hash(
                            "editor",
                        )}:EDIT+READ,approver:${hash("approver")}:APPROVE+DEPLOY+MEMBERS+READ,deploy:${hash("deploy")}:DEPLOY",
                    "TRADING_POLICY_PRIVATE_KEY" to Base64.getEncoder().encodeToString(keys.private.encoded),
                    "exchange.policy-users.tokens" to "alice:${hash("alice")},bob:${hash("bob")}",
                ) + administration
        return SpringApplicationBuilder(ExchangeCoreApplication::class.java)
            .run(*properties.map { "--${it.key}=${it.value}" }.toTypedArray())
    }

    private fun prepareArchiveTrading(
        driver: MediaDriver,
        funds: ArchiveReplayCluster,
        matching: ArchiveReplayCluster,
    ) {
        fun endpoint(
            cluster: ArchiveReplayCluster,
            ingress: String,
        ) = SplitOrderDeliveryEndpoint(driver.aeronDirectoryName(), ingress, "127.0.0.1:0", cluster.settings.clusterId, 2)
        val fundsEndpoint = endpoint(funds, funds.settings.fundsIngressEndpoints)
        val matchingEndpoint = endpoint(matching, matching.settings.matchingIngressEndpoints)
        val initialize = SplitOrderDeliveryCommand.InitializeRole(funds.settings.configuration.topologySha256)
        SplitOrderDeliveryClient(matchingEndpoint, 10_000).use { client ->
            assertEquals("INITIALIZED", client.request(initialize).code)
        }
        SplitOrderDeliveryClient(fundsEndpoint, 10_000).use { client ->
            assertEquals("INITIALIZED", client.request(initialize).code)
            val openingBalances =
                listOf(
                    Triple("bob", "USDT", 30_000L),
                    Triple("alice", "BTC", 3L),
                )
            for ((user, asset, amount) in openingBalances) {
                val opening = OpeningBalance("archive-mode-$user", UserId(user), AssetId(asset), Amount(amount))
                val payload = DevelopmentBalanceCommandPayload(opening, "archive-mode-$user", Instant.EPOCH)
                val command = SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Funding(payload))
                assertEquals("PREPARED", client.request(command).code)
            }
        }
    }

    private fun writeArchiveMemberProperties(
        cluster: ArchiveReplayCluster,
        environment: Map<String, String>,
    ): List<Path> =
        cluster.memberSettings.map { member ->
            val transport = member.transport
            val values =
                environment +
                    mapOf(
                        "SPLIT_FUNDS_INGRESS" to member.fundsIngressEndpoints,
                        "SPLIT_MATCHING_INGRESS" to member.matchingIngressEndpoints,
                        "FUNDING_RUN_ROOT" to transport.runRoot.toString(),
                        "FUNDING_BASE_PORT" to transport.basePort.toString(),
                        "FUNDING_MEMBER_ID" to transport.memberId.toString(),
                        "FUNDING_MEMBERS" to transport.members,
                    )
            val path = directory.resolve("archive-${member.role.name.lowercase()}-${transport.memberId}.properties")
            Files.newOutputStream(path).use { output -> Properties().apply { putAll(values) }.store(output, null) }
            path
        }

    private fun request(
        url: String,
        id: String,
        method: String = "GET",
        body: String = "",
        expected: Int = 200,
        pending: Boolean = false,
    ): JsonNode {
        val request =
            HttpRequest
                .newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(15))
                .header("Authorization", "Bearer ${tokens.getValue(id)}")
                .header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString(body))
                .build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        if (pending && response.statusCode() in setOf(202, 404, 503)) {
            return json.createObjectNode().put("pending", response.body())
        }
        assertEquals(expected, response.statusCode(), "$method $url ${response.body()}")
        if (response.body().isBlank() && expected >= 400) return json.createObjectNode()
        return json.readTree(response.body())
    }

    private fun poll(
        check: () -> JsonNode,
        ready: (JsonNode) -> Boolean,
    ): JsonNode {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25)
        while (true) {
            val result = check()
            if (ready(result)) return result
            check(System.nanoTime() < deadline) { "timeout: $result" }
            Thread.sleep(50)
        }
    }

    private fun applyPolicy(
        first: String,
        second: String,
        version: Int,
    ) {
        val release = request("$first/api/admin/policy-releases/active", "editor") as ObjectNode
        val previous = version - 1
        assertEquals(previous, release.path("version").asInt())
        release.put("version", version).put("parentVersion", previous)
        val market = release.path("markets").path(0) as ObjectNode
        val tick = if (version == 1) "5" else "10"
        (market.path("bands").path(0) as ObjectNode).put("fromInclusive", tick).put("tick", tick)
        for (limit in market.path("limits")) {
            (limit as ObjectNode).put("minimumAmount", if (version == 1) "5000" else "12000").put("maximumAmount", "100000000")
        }
        val members = json.createArrayNode()
        if (version == 2) {
            (release.path("tiers") as ArrayNode)
                .addObject()
                .put("tierId", "PARTNER")
                .put("displayName", "Partner")
                .put("assignable", true)
            market.put("scheduleVersion", 2)
            val rates = market.path("rates") as ObjectNode
            rates.putObject("NORMAL").put("makerFeeRate", 0).put("takerFeeRate", 0)
            rates.putObject("PARTNER").put("makerFeeRate", 300).put("takerFeeRate", 800)
            for (user in listOf("alice", "bob")) {
                members
                    .addObject()
                    .put("userId", user)
                    .put("expectedRevision", 0)
                    .put("tierId", "PARTNER")
            }
        }
        val kind = if (version == 1) "POLICY" else "POLICY_WITH_MEMBERS"
        val catalog = publish(first, second, release, 1, kind, members)
        val rules = catalog.path("markets").path(0).path("rules")
        assertEquals("$version", rules.path("marketRevision").asString())
        assertEquals(
            tick,
            rules
                .path("priceBands")
                .path(0)
                .path("tick")
                .asString(),
        )
        assertTrue(listOf("PARTNER", "makerFee", "takerFee", "alice", "bob").none { catalog.toString().contains(it) })
    }

    private fun publish(
        first: String,
        second: String,
        release: ObjectNode,
        configuration: Int,
        kind: String,
        members: ArrayNode = json.createArrayNode(),
        added: ArrayNode = json.createArrayNode(),
    ): JsonNode {
        val version = release.path("version").asInt()
        val previous = version - 1
        val draft = "/api/admin/policy-drafts/draft-$version"
        val body = """{"expectedRevision":0,"expectedConfigurationVersion":$configuration,"expectedPolicyVersion":$previous,
                   "reason":"market terms $version","release":$release,"members":$members,"addedMarkets":$added}"""
        request(first + draft, "editor", "PUT", body)
        val sha = request("$second$draft/validate", "approver", "POST").path("sha256").asString()
        val approval = """{"draftId":"draft-$version","revision":1,"sha256":"$sha"}"""
        request("$second/api/admin/policy-releases/$version", "approver", "PUT", approval)
        val change =
            approval.dropLast(1) + ""","kind":"$kind","expectedConfigurationVersion":$configuration,"expectedPolicyVersion":$previous}"""
        val changes = "/api/admin/policy-changes/change-$version"
        if (!members.isEmpty) request(first + changes, "deploy", "PUT", change, 403)
        request(first + changes, if (members.isEmpty) "deploy" else "approver", "PUT", change, 202)
        poll({ request(second + changes, "approver") }) { it.path("stage").asString() == "PUBLISHED" }
        val catalog = request("$second/api/trading/v3/markets", "bob")
        assertEquals("$version", catalog.path("policyVersion").asString(), catalog.toString())
        return catalog
    }

    private fun verifyAddition(
        first: String,
        second: String,
        database: OrderQueryTestDatabase,
        reporter: TestReporter,
    ) {
        applyPolicy(first, second, 1)
        for (user in listOf("alice", "bob")) {
            request("$first/api/trading/v3/channels/0/epoch", user, "POST", """{"userId":"$user","expectedEpoch":0}""")
        }
        val oldRequest = order("alice", 1, "SELL", 5005, 1)
        val oldOrder = request("$first$market/orders", "alice", "POST", oldRequest, 202)
        val original = oldOrder.path("orderId").asString()
        val release = request("$first/api/admin/policy-releases/active", "editor") as ObjectNode
        release.put("version", 2).put("parentVersion", 1).put("configurationVersion", 2)
        (
            release.path(
                "assets",
            ) as ArrayNode
        ).addObject().put("assetId", "SUI").put("scale", 0).put("displayName", "Sui").put("enabled", true)
        val markets = release.path("markets") as ArrayNode
        val sui = json.readTree(markets.path(0).toString()) as ObjectNode
        sui
            .put("marketId", "SUI-USDT")
            .put("baseAssetId", "SUI")
            .put("scheduleId", "sui")
            .put("status", "PREPARING")
        markets.add(sui)
        val added = json.createArrayNode()
        added
            .addObject()
            .put("marketId", "SUI-USDT")
            .put("ordinal", 1)
            .put("matchingLineage", "51:52")
            .put("ownershipEpoch", 1)

        fun rules(catalog: JsonNode): JsonNode {
            assertEquals("2", catalog.path("configurationVersion").asString())
            return catalog.path("markets").single { it.path("marketId").asString() == "SUI-USDT" }.path("rules")
        }
        val prepared = publish(first, second, release, 1, "ADD_MARKETS", added = added)
        assertEquals("PREPARING", rules(prepared).path("status").asString())
        val orders = "/api/trading/v3/markets/SUI-USDT/orders"
        val attempt = request("$second$orders", "bob", "POST", order("bob", 1, "BUY", 5005, 1, 2, 0, 2), 503)
        assertEquals("MARKET_PREPARING", attempt.path("reason").asString(), attempt.toString())
        val opening = request("$second/api/admin/policy-releases/active", "editor") as ObjectNode
        opening.put("version", 3).put("parentVersion", 2)
        val next = opening.path("markets").single { it.path("marketId").asString() == "SUI-USDT" } as ObjectNode
        next.put("status", "OPEN")
        val opened = publish(second, first, opening, 2, "POLICY")
        assertEquals("OPEN", rules(opened).path("status").asString())
        val offered = request("$first$orders", "bob", "POST", order("bob", 1, "BUY", 5005, 1, 3, 0, 2), 202)
        assertEquals("2", offered.path("configurationVersion").asString())
        assertEquals("3", offered.path("marketRevision").asString())
        val id = offered.path("orderId").asString()
        poll({ request("$second$orders/$id?minAdmissionSequence=0", "bob", pending = true) }) {
            it.path("state").asString() == "RESTING"
        }
        val replay = request("$second$market/orders", "alice", "POST", oldRequest, 202)
        assertEquals(original, replay.path("orderId").asString())
        val cancel = """{"userId":"alice","channel":0,"epoch":1,"sequence":2,"expectedConfigurationVersion":1}"""
        request("$first$market/orders/$original/cancel", "alice", "POST", cancel, 202)
        poll({ request("$second$market/orders/$original?minAdmissionSequence=0", "alice", pending = true) }) {
            it.path("state").asString() == "CANCELLED" && it.path("financialStatus").asString() == "APPLIED"
        }
        val versions =
            database.jdbc().queryForList(
                "select stream_version from trading_policy.market_assignment where c=2 order by ordinal",
                Long::class.java,
            )
        assertEquals(listOf(1L, 2L), versions)
        reporter.publishEntry("marketStreamVersions", versions.toString())
    }

    private fun order(
        user: String,
        sequence: Int,
        side: String,
        price: Int,
        quantity: Int,
        revision: Int = 1,
        memberRevision: Int = revision - 1,
        configuration: Int = 1,
    ) = """{"userId":"$user","channel":0,"epoch":1,"sequence":$sequence,"expectedConfigurationVersion":$configuration,
        "side":"$side","orderType":"LIMIT","timeInForce":"GTC","price":$price,"quantity":$quantity,
        "expectedMarketRevision":$revision,"expectedMemberRevision":$memberRevision}"""

    private fun verify(
        first: String,
        second: String,
        database: OrderQueryTestDatabase,
        reporter: TestReporter,
    ) {
        assertTrue(first != second)
        request(first + terms, "editor", expected = 401)
        request("$second/api/admin/policy-releases/active", "alice", expected = 401)
        applyPolicy(first, second, 1)
        for (user in listOf("alice", "bob")) {
            request("$first/api/trading/v3/channels/0/epoch", user, "POST", """{"userId":"$user","expectedEpoch":0}""")
        }

        fun termsFrom(
            url: String,
            user: String,
            revision: Int,
        ) {
            val conditions = request(url + terms, user)
            assertEquals(user, conditions.path("userId").asString())
            assertEquals(if (revision == 1) "NORMAL" else "PARTNER", conditions.path("tierId").asString())
            assertEquals(if (revision == 1) "500" else "300", conditions.path("makerFeePpm").asString())
            assertEquals(if (revision == 1) "500" else "800", conditions.path("takerFeePpm").asString())
            assertEquals("$revision", conditions.path("marketRevision").asString(), conditions.toString())
            assertEquals("${revision - 1}", conditions.path("memberRevision").asString())
        }
        termsFrom(second, "bob", 1)

        fun place(
            url: String,
            user: String,
            body: String,
        ) = request("$url$market/orders", user, "POST", body, 202).path("orderId").asString()

        fun awaitOrder(
            user: String,
            id: String,
            state: String,
        ) {
            poll({ request("$second$market/orders/$id?minAdmissionSequence=0", user, pending = true) }) {
                it.path("state").asString() == state && it.path("financialStatus").asString() == "APPLIED"
            }
        }
        val firstSell = order("alice", 1, "SELL", 5005, 2)
        request("$second$market/orders", "bob", "POST", firstSell, 403)
        val maker = place(first, "alice", firstSell)
        val resting = place(first, "alice", order("alice", 2, "SELL", 5025, 1))
        awaitOrder("alice", resting, "RESTING")
        applyPolicy(second, first, 2)
        termsFrom(first, "alice", 2)
        termsFrom(second, "bob", 2)
        assertEquals(maker, place(second, "alice", firstSell))
        val stale = request("$first$market/orders", "bob", "POST", order("bob", 1, "BUY", 5010, 3), 409)
        assertTrue(stale.toString().contains("POLICY_CHANGED"), stale.toString())
        val taker = place(second, "bob", order("bob", 1, "BUY", 5010, 3, 2))
        awaitOrder("alice", maker, "FILLED")
        awaitOrder("bob", taker, "PARTIALLY_FILLED")

        fun cancel(
            user: String,
            id: String,
            sequence: Int,
        ) {
            val path = "$market/orders/$id/cancel"
            val body = """{"userId":"$user","channel":0,"epoch":1,"sequence":$sequence,"expectedConfigurationVersion":1}"""
            val receipt = request(first + path, user, "POST", body, 202)
            val replay = request(second + path, user, "POST", body, 202)
            assertEquals(receipt.path("cancelId").asString(), replay.path("cancelId").asString())
            awaitOrder(user, id, "CANCELLED")
        }
        cancel("alice", resting, 3)
        cancel("bob", taker, 2)
        val invalid = request("$first$market/orders", "bob", "POST", order("bob", 3, "BUY", 5005, 3, 2), 422)
        assertEquals("UNREPRESENTABLE_RESERVATION", invalid.path("reason").asString())
        reporter.publishEntry("oldTick", invalid.path("reason").asString())
        val jdbc = database.jdbc()
        val settlement = jdbc.queryForMap("select price,quantity,maker_fee,taker_fee from order_query.settlement_transaction")
        assertEquals(listOf(5005L, 2L, 5L, 8L), settlement.values.toList())
        val versions =
            jdbc.queryForList(
                "select policy_version from order_query.order_policy_origin order by admission_sequence",
                Long::class.java,
            )
        assertEquals(listOf(1L, 1L, 2L), versions)
        assertEquals(2L, jdbc.queryForObject("select count(*) from trading_policy.policy_decision", Long::class.java))

        val ledgerThrough = 8L
        verifyFinalBalances(first, second, database, ledgerThrough, buyerUsdt = 19_982L, sellerUsdt = 10_005L)
        reporter.publishEntry("balanceLedgerSequence", ledgerThrough.toString())
        reporter.publishEntry("orderPolicies", versions.toString())
        reporter.publishEntry("settlement", settlement.toString())
    }

    private fun verifyFinalBalances(
        first: String,
        second: String,
        database: OrderQueryTestDatabase,
        ledgerThrough: Long,
        buyerUsdt: Long,
        sellerUsdt: Long,
    ) {
        val jdbc = database.jdbc()

        fun balance(
            user: String,
            asset: String,
            expected: Long,
        ) {
            val path = "/api/trading/v3/users/$user/balances/$asset"
            for (was in listOf(first, second)) {
                val snapshot =
                    poll({ request(was + path, user, pending = true) }) {
                        !it.has("pending") && it.path("asOfLedgerSequence").longValue() >= ledgerThrough
                    }
                assertEquals("BALANCE_FOUND", snapshot.path("code").asString())
                assertEquals(ledgerThrough, snapshot.path("asOfLedgerSequence").longValue())
                assertEquals(expected, snapshot.path("available").longValue())
                assertEquals(0L, snapshot.path("reserved").longValue())
            }
            val row =
                jdbc.queryForMap(
                    "select available,reserved from order_query.balance_projection where user_id=? and asset_id=?",
                    user,
                    asset,
                )
            assertEquals(listOf(expected, 0L), row.values.toList())
        }
        balance("bob", "USDT", buyerUsdt)
        balance("bob", "BTC", 2)
        balance("alice", "BTC", 1)
        balance("alice", "USDT", sellerUsdt)
        val sequences = jdbc.queryForList("select sequence from order_query.funds_ledger_batch order by sequence", Long::class.java)
        assertEquals((1L..ledgerThrough).toList(), sequences)
    }
}
