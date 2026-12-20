package com.exchange.core.api.trading.api

import com.exchange.core.api.common.TradingOrderHttpExceptionHandler
import com.exchange.core.api.config.TradingHttpConfig
import com.exchange.core.api.order.application.BoundedTradingOrderUseCaseImpl
import com.exchange.core.api.order.application.port.BoundedTradingOrderGateway
import com.exchange.core.api.trading.infrastructure.aeron.gateway.access.AeronGatewaySettings
import com.exchange.core.api.trading.infrastructure.aeron.gateway.access.BoundedGatewayTransport
import com.exchange.core.api.trading.infrastructure.aeron.gateway.bounded.BoundedAeronGateway
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedCommandEnvelope
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingCodec
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingCommand
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingReply
import com.exchange.core.common.Amount
import com.exchange.core.common.OrderId
import com.exchange.core.common.Quantity
import com.exchange.core.trading.request.AdmissionCode
import com.exchange.core.trading.request.AdmissionReceipt
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** 실제 HTTP·JSON·유효성 검사 경계를 검증하며 실제 Aeron과 복구는 HA 픽스처에서 검증한다. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BoundedTradingOrderHttpTest {
    private lateinit var context: ConfigurableApplicationContext
    private lateinit var root: Path
    private lateinit var url: String
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()
    private val json = JsonMapper.builder().build()

    @BeforeAll fun start() {
        context =
            SpringApplicationBuilder(BoundedTradingHttpConfig::class.java)
                .run("--server.port=0", "--spring.main.banner-mode=off", "--logging.level.root=ERROR")
        root = context.getBean("boundedHttpRoot", Path::class.java)
        url = "http://127.0.0.1:${checkNotNull((context as ServletWebServerApplicationContext).webServer).port}"
    }

    @AfterAll fun stop() {
        if (::context.isInitialized) context.close()
        client.close()
        if (::root.isInitialized) Files.walk(root).use { it.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
    }

    @Test fun `시장가 예산 매수와 수량 매도는 실제 HTTP에서 구별하고 충돌 필드는 전송하지 않는다`() {
        val path = "/api/trading/v3/markets/BTC-USDT/orders"
        val common = "\"userId\":\"U1\",\"channel\":0,\"epoch\":1,\"sequence\":7,\"expectedConfigurationVersion\":1"
        val buy = "{$common,\"side\":\"BUY\",\"orderType\":\"MARKET\",\"timeInForce\":\"IOC\",\"quoteBudget\":300}"
        val sell = "{$common,\"side\":\"SELL\",\"orderType\":\"MARKET\",\"timeInForce\":\"IOC\",\"quantity\":3}"
        val probe = context.getBean(BoundedHttpProbe::class.java)
        assertEquals(202, post(path, buy).statusCode())
        val buyCommand = assertIs<BoundedTradingCommand.Admit>(probe.requests.last().command)
        assertEquals(Amount(300), buyCommand.intent.quoteBudget)
        assertEquals(null, buyCommand.intent.quantity)
        assertEquals(null, buyCommand.intent.price)
        assertEquals(202, post(path, sell).statusCode())
        val sellCommand = assertIs<BoundedTradingCommand.Admit>(probe.requests.last().command)
        assertEquals(Quantity(3), sellCommand.intent.quantity)
        assertEquals(null, sellCommand.intent.quoteBudget)
        val offers = probe.requests.size
        for (invalid in listOf(
            buy.replace("300}", "300,\"quantity\":1}"),
            buy.replace("300}", "300,\"price\":100}"),
            buy.replace("300", "0"),
            sell.replace("3}", "3,\"quoteBudget\":300}"),
        )) {
            assertEquals(400, post(path, invalid).statusCode())
        }
        assertEquals(offers, probe.requests.size)
    }

    @Test fun `GTD 마감 시각 누락이나 잘못된 정밀도의 주문은 HTTP에서 거절한다`() {
        val path = "/api/trading/v3/markets/BTC-USDT/orders"
        val probe = context.getBean(BoundedHttpProbe::class.java)
        val offers = probe.requests.size
        val gtd = order().replace("\"GTC\"", "\"GTD\"")
        for (invalid in listOf(
            gtd,
            gtd.dropLast(1) + ""","expiresAt":"2026-12-02T15:00:00"}""",
            gtd.dropLast(1) + ""","expiresAt":"2026-12-02T15:00:00.1234Z"}""",
            gtd.dropLast(1) + ""","expiresAt":1796248800000}""",
            order().dropLast(1) + ""","expiresAt":"2026-12-02T15:00:00Z"}""",
        )) {
            assertEquals(400, post(path, invalid).statusCode())
        }
        assertEquals(offers, probe.requests.size)
    }

    @Test fun `HTTP v3 preserves token and returns the server issued order identity`() {
        val response = post("/api/trading/v3/markets/BTC-USDT/orders", order())
        assertEquals(202, response.statusCode())
        val body = json.readTree(response.body())
        assertEquals("U1", body.path("userId").asString())
        assertEquals(7L, body.path("sequence").longValue())
        assertEquals("O2server", body.path("orderId").asString())
        assertEquals(4L, body.path("admissionSequence").longValue())
        assertEquals("LOCAL_QUORUM", body.path("protection").asString())
        val admitted = context.getBean(BoundedHttpProbe::class.java).requests.last { it.command is BoundedTradingCommand.Admit }
        val command = assertIs<BoundedTradingCommand.Admit>(admitted.command)
        assertEquals(7L, command.token.sequence)
    }

    @Test fun `invalid DTO is rejected before transmission and internal controls have no HTTP endpoint`() {
        val probe = context.getBean(BoundedHttpProbe::class.java)
        val initialOffers = probe.requests.size
        val invalidPrice = order().replace("\"price\":100", "\"price\":0")

        val response = post("/api/trading/v3/markets/BTC-USDT/orders", invalidPrice)
        assertEquals(400, response.statusCode(), response.body())
        val refusal = json.readTree(response.body())
        assertEquals("INVALID_INPUT", refusal.path("status").asString())
        assertEquals("INVALID_REQUEST", refusal.path("reason").asString())
        assertEquals(initialOffers, probe.requests.size)
        assertEquals(404, post("/api/trading/v3/initialize", "{}").statusCode())
    }

    @Test fun `UTF8 byte limit failures return 400 without disabling later HTTP requests`() {
        val user = "가".repeat(86)
        assertEquals(400, post("/api/trading/v3/channels/0/ack", """{"userId":"$user","epoch":1,"through":0}""").statusCode())
        assertEquals(400, post("/api/trading/v3/channels/0/epoch", """{"userId":"$user","expectedEpoch":0}""").statusCode())
        assertEquals(202, post("/api/trading/v3/markets/BTC-USDT/orders", order()).statusCode())
    }

    @Test fun `취소 대상과 토큰 형식을 검사하고 취소를 지원하지 않는 연결에는 보내지 않는다`() {
        val orders = "/api/trading/v3/markets/BTC-USDT/orders"
        val cancelPath = "$orders/O2${"A".repeat(32)}/cancel"
        val request = """{"userId":"U1","channel":0,"epoch":1,"sequence":8,"expectedConfigurationVersion":1}"""
        val probe = context.getBean(BoundedHttpProbe::class.java)
        val initialOffers = probe.requests.size

        assertEquals(400, post("$orders/invalid/cancel", request).statusCode())
        assertEquals(400, post(cancelPath, request.replace("\"channel\":0,", "")).statusCode())
        val unsupported = post(cancelPath, request)
        assertEquals(503, unsupported.statusCode())
        assertEquals("UNSUPPORTED_COMMAND", json.readTree(unsupported.body()).path("status").asString())
        assertEquals(initialOffers, probe.requests.size)
    }

    private fun post(
        path: String,
        body: String,
    ) = client.send(
        HttpRequest
            .newBuilder(URI.create(url + path))
            .timeout(Duration.ofSeconds(5))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build(),
        HttpResponse.BodyHandlers.ofString(),
    )

    private fun order() =
        """{"userId":"U1","channel":0,"epoch":1,"sequence":7,"expectedConfigurationVersion":1,""" +
            """"side":"BUY","orderType":"LIMIT","timeInForce":"GTC","price":100,"quantity":100000000}"""
}

@TestConfiguration(proxyBeanMethods = false)
@EnableAutoConfiguration(
    excludeName = [
        "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration",
        "org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration",
        "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration",
    ],
)
@Import(BoundedTradingOrderController::class, TradingOrderHttpExceptionHandler::class)
internal class BoundedTradingHttpConfig {
    @Bean fun boundedHttpUseCase(gateway: BoundedTradingOrderGateway) = BoundedTradingOrderUseCaseImpl(gateway)

    @Bean fun boundedHttpRoot(): Path = Files.createTempDirectory("bounded-http-")

    @Bean fun boundedHttpProbe() = BoundedHttpProbe()

    @Bean(destroyMethod = "close")
    fun boundedHttpGateway(
        boundedHttpRoot: Path,
        probe: BoundedHttpProbe,
    ) = BoundedAeronGateway(
        AeronGatewaySettings(boundedHttpRoot.resolve("edge"), "0=127.0.0.1:19700", "127.0.0.1:19707"),
    ) { receive -> probe.open(receive) }

    @Bean fun boundedJson() = TradingHttpConfig().tradingJsonMapperBuilderCustomizer()

    @Bean fun boundedAsync() = TradingHttpConfig().tradingAsyncSupport()
}

internal class BoundedHttpProbe {
    val requests = ConcurrentLinkedQueue<BoundedCommandEnvelope>()

    fun open(receive: (BoundedTradingReply) -> Unit): BoundedGatewayTransport =
        object : BoundedGatewayTransport {
            private val codec = BoundedTradingCodec()
            private val responses = ArrayDeque<BoundedTradingReply>()

            override fun offer(bytes: ByteArray): Long {
                val request = codec.decode(bytes)
                requests.add(request)
                responses.addLast(
                    BoundedTradingReply(
                        request.correlationId,
                        "ACCEPTED",
                        640,
                        AdmissionReceipt(AdmissionCode.ACCEPTED, OrderId("O2server"), 4, 2),
                    ),
                )
                return 1
            }

            override fun poll(): Int {
                val r = responses.removeFirstOrNull() ?: return 0
                receive(r)
                return 1
            }

            override fun close() = Unit
        }
}
