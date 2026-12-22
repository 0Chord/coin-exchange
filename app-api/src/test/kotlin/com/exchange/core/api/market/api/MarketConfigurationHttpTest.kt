package com.exchange.core.api.market.api

import com.exchange.core.api.market.fixture.MarketFixtures
import com.exchange.core.api.market.infrastructure.configuration.MarketSettingsLoader
import com.exchange.core.api.trading.infrastructure.aeron.MarketConfigurationDatabase
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import tools.jackson.databind.JsonNode
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MarketConfigurationHttpTest {
    private lateinit var database: MarketConfigurationDatabase
    private lateinit var server: MarketConfigurationHttpProcess
    private val mapper = jacksonObjectMapper()

    @BeforeAll
    fun start() {
        database = MarketConfigurationDatabase(password = DATABASE_PASSWORD)
        server = MarketConfigurationHttpProcess(environment())
        server.awaitReady()
    }

    @AfterAll
    fun stop() {
        if (::server.isInitialized) server.close()
        if (::database.isInitialized) database.close()
    }

    @Test
    fun `원화 주문 정책은 관리 HTTP와 DB 원문 및 노드 설정에서 유지되고 같은 버전에서 제거할 수 없다`() {
        val markets = mapper.readTree(MarketFixtures.krwRulesDocument)
        val request = """{"markets":$markets}"""
        val created = server.put("5900", request)
        assertEquals(200, created.statusCode(), created.body())
        val detail = json(server.get("/5900"))
        val document = detail.path("document").asString()
        assertEquals(markets, mapper.readTree(document))
        val settings = MarketSettingsLoader.load(database.environment(5900, document))
        assertEquals(json(created).path("sha256").asString(), settings.contentSha256)
        assertEquals(listOf("BTC-KRW", "PEPE-KRW"), settings.all().map { it.market.marketId.value })
        for (context in settings.all()) {
            val rules = context.market.rules
            assertTrue(rules.isConfigured)
            assertEquals(15, rules.bands.size)
            assertEquals(500_000_000_000L, rules.minimumAmount)
            assertEquals(100_000_000_000_000_000L, rules.maximumAmount)
            assertEquals(8, context.quoteAssetScale)
        }
        assertEquals(200, server.put("5900", request).statusCode())
        val changed = request.replace("\"minimumAmount\":500000000000", "\"minimumAmount\":700000000000")
        assertEquals(409, server.put("5900", changed).statusCode())
        assertEquals(detail, json(server.get("/5900")))
        assertEquals(200, server.put("5905", changed).statusCode())
        val next = json(server.get("/5905")).path("document").asString()
        val updated = MarketSettingsLoader.load(database.environment(5905, next))
        assertTrue(updated.all().all { it.market.rules.minimumAmount == 700_000_000_000L })
        assertInvalidRequest(5904, request.replace("\"quoteAssetScale\":8,", "").toByteArray(), expectedStage = "document")
        assertInvalidRequest(
            5906,
            request.replace("\"orderRules\":", "\"orderPolicy\":1,\"orderRules\":").toByteArray(),
        )
        assertInvalidRequest(
            5907,
            request.replace("\"tick\":10,", "\"tick\":13,").replace("\"tick\":10}", "\"tick\":13}").toByteArray(),
            "document",
        )
    }

    @Test
    fun `호가표 대신 식별자를 보내거나 한도와 구간을 빠뜨린 요청은 등록하지 않는다`() {
        val markets = mapper.readTree(MarketFixtures.krwRulesDocument)
        val rules = markets.path(0).path("orderRules")
        val request = """{"markets":$markets}"""
        assertInvalidRequest(5901, request.replace("\"orderRules\":", "\"orderPolicy\":").toByteArray())
        assertInvalidRequest(5902, request.replace("\"minimumAmount\":500000000000,", "").toByteArray())
        assertInvalidRequest(5903, request.replaceFirst(rules.path("bands").toString(), "[]").toByteArray())
        assertInvalidRequest(5908, request.replaceFirst(rules.toString(), "1").toByteArray())
    }

    @Test
    fun `시장가 보호 비율은 관리 HTTP 버전 등록과 저장 원문 및 노드 복원에서 유지된다`() {
        val configured = REQUEST.replace("\"feePolicy\":", "\"marketOrderProtectionBps\":1000,\"feePolicy\":")
        val created = server.put("5800", configured)
        assertEquals(200, created.statusCode(), created.body())
        val detail = json(server.get("/5800"))
        val document = detail.path("document").asString()
        assertEquals(
            1_000,
            mapper
                .readTree(document)
                .first()
                .path("marketOrderProtectionBps")
                .asInt(),
        )
        assertEquals(
            1_000,
            MarketSettingsLoader
                .load(database.environment(5800, document))
                .single()
                .market.marketOrderProtectionBps,
        )
        assertEquals(json(created).path("sha256"), detail.path("sha256"))
        assertEquals(1, rowCount(5800))
        assertEquals(200, server.put("5800", configured).statusCode())
        assertEquals(409, server.put("5800", configured.replace("1000", "2000")).statusCode())
        assertEquals(detail, json(server.get("/5800")))
        assertInvalidRequest(5801, configured.replace("1000", "10000").toByteArray())
    }

    @Test
    fun `관리 DTO의 가격 수량 단위는 DB와 노드에서 그대로 읽고 예전 문서의 기본 단위 재등록은 원문을 유지한다`() {
        val configured = REQUEST.replace("\"feePolicy\":", "\"priceTick\":25,\"quantityStep\":4000000,\"feePolicy\":")
        val created = server.put("5400", configured)
        assertEquals(200, created.statusCode())
        val detail = json(server.get("/5400"))
        val document = detail.path("document").asString()
        val stored = mapper.readTree(document).first()
        assertEquals(25L, stored.path("priceTick").asLong())
        assertEquals(4_000_000L, stored.path("quantityStep").asLong())
        val market = MarketSettingsLoader.load(database.environment(5400, document)).single().market
        assertEquals(25L, market.priceTick)
        assertEquals(4_000_000L, market.quantityStep)
        assertEquals(json(created).path("sha256"), detail.path("sha256"))
        assertEquals(1, rowCount(5400))

        assertEquals(200, server.put("5401", REQUEST).statusCode())
        val legacy = json(server.get("/5401"))
        val explicitDefaults = REQUEST.replace("\"feePolicy\":", "\"priceTick\":1,\"quantityStep\":100000000,\"feePolicy\":")
        assertEquals(200, server.put("5401", explicitDefaults).statusCode())
        assertEquals(legacy, json(server.get("/5401")))
        assertEquals(DOCUMENT, legacy.path("document").asString())
        assertEquals(DOCUMENT_SHA256, legacy.path("sha256").asString())

        val changed = configured.replace("\"quantityStep\":4000000", "\"quantityStep\":8000000")
        val conflict = server.put("5400", changed)
        assertEquals(409, conflict.statusCode())
        assertEquals("CONTENT_CONFLICT", json(conflict).path("code").asString())
        assertEquals(detail, json(server.get("/5400")))
    }

    @Test
    fun `관리 DTO는 단위 한쪽 누락 null 비정수와 양수 범위 오류를 등록 전에 거절한다`() {
        val invalidUnits =
            listOf(
                "\"priceTick\":25,",
                "\"quantityStep\":4000000,",
                "\"priceTick\":null,\"quantityStep\":null,",
                "\"priceTick\":null,\"quantityStep\":4000000,",
                "\"priceTick\":25,\"quantityStep\":null,",
                "\"priceTick\":0,\"quantityStep\":4000000,",
                "\"priceTick\":25,\"quantityStep\":0,",
                "\"priceTick\":-1,\"quantityStep\":4000000,",
                "\"priceTick\":25,\"quantityStep\":-1,",
                "\"priceTick\":\"25\",\"quantityStep\":4000000,",
                "\"priceTick\":25,\"quantityStep\":\"4000000\",",
                "\"priceTick\":25.0,\"quantityStep\":4000000,",
                "\"priceTick\":25,\"quantityStep\":4000000e0,",
                "\"priceTick\":true,\"quantityStep\":4000000,",
                "\"priceTick\":25,\"quantityStep\":false,",
                "\"priceTick\":9223372036854775808,\"quantityStep\":4000000,",
                "\"priceTick\":25,\"quantityStep\":9223372036854775808,",
            )
        invalidUnits.forEachIndexed { index, units ->
            val request = REQUEST.replace("\"feePolicy\":", "$units\"feePolicy\":")
            assertInvalidRequest(5500L + index, request.toByteArray())
        }
        val incompatible = REQUEST.replace("\"feePolicy\":", "\"priceTick\":2,\"quantityStep\":30000000,\"feePolicy\":")
        val response = server.put("5600", incompatible)
        assertEquals(400, response.statusCode())
        assertEquals("INVALID_INPUT", json(response).path("code").asString())
        assertEquals(0, rowCount(5600))
        assertSanitized(response.body())
    }

    @Test
    fun `마켓 ID가 달라도 같은 거래쌍의 설정은 등록하지 않는다`() {
        val market = DOCUMENT.removeSurrounding("[", "]")
        val alias = market.replace("\"marketId\":\"BTC-USDT\"", "\"marketId\":\"BTC-USDT-ALIAS\"")
        assertInvalidRequest(5802, """{"markets":[$market,$alias]}""".toByteArray(), expectedStage = "document")
    }

    @Test
    fun `실제 DTO 등록은 설정 내용이 같으면 최초 지문과 시각을 보존하고 실제 변경만 충돌한다`() {
        val created = server.put("100", REQUEST)
        assertEquals(200, created.statusCode())
        assertFalse(created.headers().firstValue("Set-Cookie").isPresent)
        val expected = mapper.readTree("""{"configVersion":100,"sha256":"$DOCUMENT_SHA256"}""")
        assertEquals(expected, json(created))
        val detail = server.get("/100")
        assertEquals(200, detail.statusCode())
        assertEquals(setOf("configVersion", "sha256", "document", "createdAt"), json(detail).properties().map { it.key }.toSet())
        assertEquals(DOCUMENT, json(detail).path("document").asString())
        assertEquals(DOCUMENT_SHA256, json(detail).path("sha256").asString())
        Instant.parse(json(detail).path("createdAt").asString())
        assertEquals(expected, json(server.put("100", REQUEST)))
        assertEquals(json(detail), json(server.get("/100")))

        val reformatted = mapper.writerWithDefaultPrettyPrinter().writeValueAsString(mapper.readTree(REQUEST))
        assertEquals(expected, json(server.put("100", reformatted)))
        val reordered =
            REQUEST.replace(
                "\"marketId\":\"BTC-USDT\",\"baseAssetId\":\"BTC\"",
                "\"baseAssetId\":\"BTC\",\"marketId\":\"BTC-USDT\"",
            )
        assertEquals(expected, json(server.put("100", reordered)))
        assertEquals(json(detail), json(server.get("/100")))

        val changed = REQUEST.replace("\"baseQuantityScale\":8", "\"baseQuantityScale\":7")
        val conflict = server.put("100", changed)
        assertEquals(409, conflict.statusCode())
        assertEquals("CONTENT_CONFLICT", json(conflict).path("code").asString())
        assertEquals(json(detail), json(server.get("/100")))
        assertEquals(1, rowCount(100))
        assertEquals(200, server.put("101", changed).statusCode())
        assertEquals(404, server.get("/999999").statusCode())
        assertEquals(405, server.request("DELETE", "/100").statusCode())
    }

    @Test
    fun `목록은 버전 역순이며 마지막 꽉 찬 페이지의 cursor 다음은 빈 페이지다`() {
        assertEquals(200, server.put("10", REQUEST).statusCode())
        assertEquals(200, server.put("20", REQUEST).statusCode())
        val first = json(server.get("?beforeVersion=21&limit=1"))
        assertEquals(setOf("items", "nextBeforeVersion"), first.properties().map { it.key }.toSet())
        assertEquals(
            setOf("configVersion", "sha256", "createdAt"),
            first
                .path("items")
                .first()
                .properties()
                .map { it.key }
                .toSet(),
        )
        assertEquals(
            listOf(20L),
            first
                .path("items")
                .asSequence()
                .map { it.path("configVersion").asLong() }
                .toList(),
        )
        assertEquals(20L, first.path("nextBeforeVersion").asLong())
        assertFalse(first.path("items").first().has("document"))
        val second = json(server.get("?beforeVersion=20&limit=1"))
        assertEquals(
            listOf(10L),
            second
                .path("items")
                .asSequence()
                .map { it.path("configVersion").asLong() }
                .toList(),
        )
        assertEquals(10L, second.path("nextBeforeVersion").asLong())
        val last = json(server.get("?beforeVersion=10&limit=1"))
        assertEquals(0, last.path("items").size())
        assertTrue(last.path("nextBeforeVersion").isNull)
        assertEquals(200, server.get("?limit=100").statusCode())
        assertEquals(200, server.get("").statusCode())
        assertEquals(200, server.get("?limit=").statusCode())
        assertEquals(200, server.get("?beforeVersion=").statusCode())
        listOf("?limit=0", "?limit=101", "?limit=bad", "?beforeVersion=0", "?beforeVersion=9223372036854775808")
            .forEach { assertEquals(400, server.get(it).statusCode(), it) }
    }

    @Test
    fun `정의하지 않은 조회 키는 무시하고 명시한 조회 조건만 사용한다`() {
        assertEquals(200, server.put("700", REQUEST).statusCode())
        assertEquals(200, server.put("701", REQUEST).statusCode())
        val defaultPage = json(server.get(""))
        val singleItemPage = json(server.get("?limit=1"))
        assertTrue(defaultPage.path("items").size() >= 2)
        assertEquals(1, singleItemPage.path("items").size())

        listOf(
            "?limit%5B0%5D=1",
            "?beforeVersion%5B0%5D=1",
            "?limit.value=1",
            "?beforeVersion.value=1",
            "?pageLimit%5B0%5D=1",
            "?pageLimit=1",
            "?%21limit=1",
            "?%21beforeVersion=1",
            "?_limit=1",
            "?_beforeVersion=1",
        ).forEach { suffix ->
            val response = server.get(suffix)
            assertEquals(200, response.statusCode(), suffix)
            assertEquals(defaultPage, json(response), suffix)
        }
        val explicitLimit = server.get("?limit=1&limit%5B0%5D=1")
        assertEquals(200, explicitLimit.statusCode())
        assertEquals(singleItemPage, json(explicitLimit))
        val arrayLimit = server.get("?limit%5B%5D=1")
        assertEquals(200, arrayLimit.statusCode())
        assertEquals(singleItemPage, json(arrayLimit))
    }

    @Test
    fun `JSON이 아닌 본문 형식은 Spring이 저장 전에 거절하며 JSON은 등록된다`() {
        listOf(null, "text/plain", "not-a-media-type", "application/*").forEach { contentType ->
            val response = server.request("PUT", "/250", REQUEST.toByteArray(), contentType = contentType)
            assertEquals(415, response.statusCode(), contentType)
            assertEquals(0, rowCount(250))
        }
        listOf("application/json", "application/json; charset=UTF-8").forEach { contentType ->
            assertEquals(200, server.request("PUT", "/250", REQUEST.toByteArray(), contentType = contentType).statusCode())
        }
        assertEquals(1, rowCount(250))
        assertEquals(DOCUMENT, json(server.get("/250")).path("document").asString())
    }

    @Test
    fun `JSON 응답을 받지 않는 요청은 저장 전에 거절하며 JSON 응답 요청은 등록된다`() {
        val rejected =
            listOf(
                "text/plain",
                "application/json;q=0",
                "*/*;q=0",
                "application/json;q=0, */*;q=1",
                "application/json;q=0, text/plain;q=1",
                "application/*;q=0, */*;q=1",
            )
        rejected.forEach { accept ->
            assertEquals(406, server.request("PUT", "/260", REQUEST.toByteArray(), accept = accept).statusCode(), accept)
            assertEquals(0, rowCount(260))
        }
        listOf("application/json", "application/json;q=0.5", "application/*", "*/*", "application/json;q=1, */*;q=0")
            .forEach { accept ->
                assertEquals(200, server.request("PUT", "/260", REQUEST.toByteArray(), accept = accept).statusCode(), accept)
            }
        rejected.forEach { accept ->
            assertEquals(406, server.request("GET", "/260", accept = accept).statusCode(), accept)
            assertEquals(406, server.request("GET", "", accept = accept).statusCode(), accept)
        }
        assertEquals(1, rowCount(260))
        assertEquals(DOCUMENT, json(server.get("/260")).path("document").asString())
    }

    @Test
    fun `DTO 본문 최대 바이트는 허용하고 초과 손상 UTF8 잘못된 문서 버전은 저장하지 않는다`() {
        val boundary = REQUEST + " ".repeat(65_536 - REQUEST.toByteArray().size)
        assertEquals(200, server.put("300", boundary).statusCode())
        assertEquals(DOCUMENT, json(server.get("/300")).path("document").asString())
        val invalid =
            listOf((boundary + " ").toByteArray(), byteArrayOf(0xC3.toByte(), 0x28), byteArrayOf(), "{\"markets\":[]}".toByteArray())
        invalid.forEachIndexed { index, bytes ->
            val version = 301L + index
            val response = server.request("PUT", "/$version", bytes)
            assertEquals(400, response.statusCode())
            assertEquals("INVALID_INPUT", json(response).path("code").asString())
            if (index == 0 || index == 2) assertEquals("request", json(response).path("stage").asString())
            assertEquals(0, rowCount(version))
            assertSanitized(response.body())
        }
        listOf("0", "-1", "bad", "9223372036854775808").forEach {
            assertEquals(400, server.put(it, REQUEST).statusCode())
            assertEquals(400, server.get("/$it").statusCode())
        }
    }

    @Test
    fun `숫자 변환과 Bean Validation 오류는 저장 전에 정제한 입력 오류로 반환한다`() {
        listOf("0", "-1", "bad", "9223372036854775808").forEach { version ->
            listOf(server.put(version, REQUEST), server.get("/$version")).forEach { response ->
                assertEquals(400, response.statusCode(), version)
                assertEquals("INVALID_INPUT", json(response).path("code").asString())
                assertEquals("request", json(response).path("stage").asString())
                assertEquals(setOf("code", "stage", "configVersion"), json(response).properties().map { it.key }.toSet())
            }
        }
        listOf("?beforeVersion=0", "?beforeVersion=-1", "?beforeVersion=bad", "?limit=0", "?limit=101", "?limit=bad")
            .forEach { suffix ->
                val response = server.get(suffix)
                assertEquals(400, response.statusCode(), suffix)
                assertEquals("INVALID_INPUT", json(response).path("code").asString())
                assertEquals("request", json(response).path("stage").asString())
                assertEquals(setOf("code", "stage", "configVersion"), json(response).properties().map { it.key }.toSet())
            }
    }

    @Test
    fun `마켓과 수수료의 필드 제약은 중첩 DTO의 Bean Validation으로 저장 전에 거절한다`() {
        val invalid =
            listOf(
                REQUEST.replace("\"marketId\":\"BTC-USDT\"", "\"marketId\":\" \""),
                REQUEST.replace("\"baseAssetId\":\"BTC\"", "\"baseAssetId\":\"\""),
                REQUEST.replace("\"quoteAssetId\":\"USDT\"", "\"quoteAssetId\":\" \""),
                REQUEST.replace("\"baseQuantityScale\":8", "\"baseQuantityScale\":-1"),
                REQUEST.replace("\"baseQuantityScale\":8", "\"baseQuantityScale\":19"),
                REQUEST.replace("\"productType\":\"SPOT\"", "\"productType\":\"PERPETUAL_FUTURES\""),
                REQUEST.replace("\"feeTier\":\"NORMAL\"", "\"feeTier\":\"UNKNOWN\""),
                REQUEST.replace("\"scheduleVersion\":1", "\"scheduleVersion\":0"),
                REQUEST.replace("\"makerPartsPerMillion\":0", "\"makerPartsPerMillion\":-1"),
                REQUEST.replace("\"takerPartsPerMillion\":0", "\"takerPartsPerMillion\":1000001"),
                "{\"markets\":[${List(33) { DOCUMENT.removePrefix("[").removeSuffix("]") }.joinToString(",")}]}",
            )
        invalid.forEachIndexed { index, body ->
            assertInvalidRequest(5000L + index, body.toByteArray())
        }
    }

    @Test
    fun `잘못된 JSON 구조와 중복 필드 및 자동 형변환이 필요한 값은 저장 전에 거절한다`() {
        val invalid =
            listOf(
                DOCUMENT,
                "null",
                "{}",
                "{\"markets\":null}",
                "{\"markets\":[null]}",
                "{\"markets\":$DOCUMENT,\"markets\":$DOCUMENT}",
                "{\"markets\":$DOCUMENT,\"extra\":true}",
                REQUEST.replace("\"marketId\":", "\"extra\":true,\"marketId\":"),
                REQUEST.replace("\"marketId\":\"BTC-USDT\"", "\"marketId\":\"BTC-USDT\",\"marketId\":\"SUI-USDT\""),
                REQUEST.replace("\"feeTier\":\"NORMAL\"", "\"feeTier\":\"NORMAL\",\"feeTier\":\"VIP\""),
                REQUEST.replace("\"baseQuantityScale\":8", "\"baseQuantityScale\":\"8\""),
                REQUEST.replace("\"baseQuantityScale\":8", "\"baseQuantityScale\":8.0"),
                REQUEST.replace("\"baseQuantityScale\":8", "\"baseQuantityScale\":true"),
                REQUEST.replace("\"marketId\":\"BTC-USDT\"", "\"marketId\":1"),
                REQUEST.replace("\"baseAssetId\":\"BTC\"", "\"baseAssetId\":false"),
                REQUEST.replace("\"productType\":\"SPOT\"", "\"productType\":0"),
                REQUEST.replace("\"marketId\":\"BTC-USDT\"", "\"marketId\":null"),
                REQUEST.replace("\"scheduleVersion\":1", "\"scheduleVersion\":null"),
                REQUEST.replace("\"scheduleVersion\":1", "\"scheduleVersion\":9223372036854775808"),
                REQUEST.replace("\"baseQuantityScale\":8,", ""),
                REQUEST.replace("\"makerPartsPerMillion\":0,", ""),
                REQUEST.replace("\"feePolicy\":{", "\"feePolicy\":{\"extra\":1,"),
                "$REQUEST {}",
            )
        invalid.forEachIndexed { index, body ->
            assertInvalidRequest(5100L + index, body.toByteArray())
        }
    }

    @Test
    fun `DTO는 마켓 서른두 개와 수량 단위 및 수수료율의 허용 경계를 등록한다`() {
        val markets =
            List(32) { index ->
                DOCUMENT
                    .removePrefix("[")
                    .removeSuffix("]")
                    .replace("BTC-USDT", "ASSET$index-USDT")
                    .replace("\"baseAssetId\":\"BTC\"", "\"baseAssetId\":\"ASSET$index\"")
                    .replace("\"baseQuantityScale\":8", "\"baseQuantityScale\":${if (index == 0) 0 else 18}")
                    .replace("\"makerPartsPerMillion\":0", "\"makerPartsPerMillion\":1000000")
                    .replace("\"takerPartsPerMillion\":0", "\"takerPartsPerMillion\":1000000")
            }
        val response = server.put("5200", "{\"markets\":[${markets.joinToString(",")}]}")
        assertEquals(200, response.statusCode())
        val stored = mapper.readTree(json(server.get("/5200")).path("document").asString())
        assertEquals(32, stored.size())
        assertEquals(0, stored.first().path("baseQuantityScale").asInt())
        assertEquals(18, stored.last().path("baseQuantityScale").asInt())
        assertEquals(1, rowCount(5200))
    }

    @Test
    fun `DTO 변환은 비ASCII 식별자를 보존하고 잘못된 유니코드 escape는 저장하지 않는다`() {
        val unicode =
            REQUEST
                .replace("BTC-USDT", "비트코인-USDT")
                .replace("\"baseAssetId\":\"BTC\"", "\"baseAssetId\":\"비트코인\"")
        assertEquals(200, server.put("5300", unicode).statusCode())
        val stored = mapper.readTree(json(server.get("/5300")).path("document").asString()).first()
        assertEquals("비트코인-USDT", stored.path("marketId").asString())
        assertEquals("비트코인", stored.path("baseAssetId").asString())
        listOf("\\uD800", "\\uDC00").forEachIndexed { index, escape ->
            val version = 5301L + index
            val response = server.put(version.toString(), REQUEST.replace("BTC-USDT", escape))
            assertEquals(400, response.statusCode())
            assertEquals("INVALID_INPUT", json(response).path("code").asString())
            assertEquals(0, rowCount(version))
            assertSanitized(response.body())
        }
    }

    @Test
    fun `본문 전체가 도착하지 않아도 상한 초과를 거절하고 저장하지 않는다`() {
        listOf(false, true).forEach { chunked ->
            server.sendIncompleteOversizedBody(chunked)
            assertEquals(0, rowCount(350))
        }
    }

    @Test
    fun `원문 SELECT 권한 실패는 등록과 조회 오류로 구분하고 INSERT를 롤백한다`() {
        database.connection().use { connection ->
            connection.createStatement().use { sql ->
                sql.execute("create role market_http_limited login password '$LIMITED_PASSWORD'")
                sql.execute("grant usage on schema public to market_http_limited")
                sql.execute("grant insert on market_configuration_release to market_http_limited")
                sql.execute("grant select (config_version) on market_configuration_release to market_http_limited")
            }
        }
        val restricted =
            environment() + mapOf("FUNDING_MARKET_DB_USER" to "market_http_limited", "FUNDING_MARKET_DB_PASSWORD" to LIMITED_PASSWORD)
        MarketConfigurationHttpProcess(restricted).use { limited ->
            limited.awaitReady()
            val registration = limited.put("400", REQUEST)
            assertEquals(503, registration.statusCode())
            assertEquals("REGISTRATION_FAILED", json(registration).path("code").asString())
            assertEquals("compare", json(registration).path("stage").asString())
            assertEquals(0, rowCount(400))
            val lookup = limited.get("/400")
            assertEquals(503, lookup.statusCode())
            assertEquals("LOOKUP_FAILED", json(lookup).path("code").asString())
            assertSanitized(registration.body() + lookup.body() + limited.output())
        }
    }

    @Test
    fun `쓰기 도중 실제 DB 연결 단절은 확정 실패와 다른 미확인 코드다`() {
        database.connection().use { connection ->
            connection.createStatement().use { sql ->
                sql.execute(
                    """
                    create function interrupt_market_http_registration() returns trigger language plpgsql as ${'$'}${'$'}
                    begin
                        if new.config_version = 450 then perform pg_terminate_backend(pg_backend_pid()); end if;
                        return new;
                    end;
                    ${'$'}${'$'}
                    """.trimIndent(),
                )
                sql.execute(
                    "create trigger interrupt_market_http_registration after insert on market_configuration_release " +
                        "for each row execute function interrupt_market_http_registration()",
                )
            }
        }
        try {
            val response = server.put("450", REQUEST)
            assertEquals(503, response.statusCode())
            assertEquals("RESULT_UNCONFIRMED", json(response).path("code").asString())
            assertEquals("insert", json(response).path("stage").asString())
            assertSanitized(response.body())
        } finally {
            database.connection().use { connection ->
                connection.createStatement().use { sql ->
                    sql.execute("drop trigger interrupt_market_http_registration on market_configuration_release")
                    sql.execute("drop function interrupt_market_http_registration()")
                }
            }
        }
        // 이 장애는 INSERT 연결 단절이다. COMMIT 응답 유실을 재현했다는 뜻은 아니다.
        assertEquals(0, rowCount(450))
        assertEquals(200, server.put("450", REQUEST).statusCode())
    }

    @Test
    fun `기본 비활성화는 DB 설정 없이 시작되며 관리 경로는 404다`() {
        MarketConfigurationHttpProcess(emptyMap()).use { disabled ->
            disabled.awaitReady()
            assertEquals(404, disabled.get("").statusCode())
            assertEquals(404, disabled.put("500", REQUEST).statusCode())
            assertEquals(404, disabled.get("/500").statusCode())
            assertEquals(0, rowCount(500))
        }
    }

    private fun environment(): Map<String, String> = database.environment(1, DOCUMENT) + mapOf("EXCHANGE_MARKET_ADMIN_ENABLED" to "true")

    private fun rowCount(version: Long): Int =
        database.connection().use { connection ->
            connection.prepareStatement("select count(*) from market_configuration_release where config_version = ?").use { statement ->
                statement.setLong(1, version)
                statement.executeQuery().use { rows ->
                    rows.next()
                    rows.getInt(1)
                }
            }
        }

    private fun json(response: HttpResponse<String>): JsonNode = mapper.readTree(response.body())

    private fun assertInvalidRequest(
        version: Long,
        body: ByteArray,
        expectedStage: String = "request",
    ) {
        val response = server.request("PUT", "/$version", body)
        assertEquals(400, response.statusCode(), "version=$version")
        assertEquals("INVALID_INPUT", json(response).path("code").asString())
        assertEquals(expectedStage, json(response).path("stage").asString())
        assertEquals(0, rowCount(version))
        assertSanitized(response.body())
    }

    private fun assertSanitized(output: String) {
        listOf(DATABASE_PASSWORD, LIMITED_PASSWORD, DOCUMENT, database.environment(1, DOCUMENT).getValue("FUNDING_MARKET_DB_URL"))
            .forEach { assertFalse(output.contains(it), "응답과 로그에 비밀·문서·DB 주소를 노출하면 안 됩니다") }
    }

    companion object {
        private const val DATABASE_PASSWORD = "market-http-database-secret"
        private const val LIMITED_PASSWORD = "limited-http-database-secret"
        private const val DOCUMENT =
            "[{\"marketId\":\"BTC-USDT\",\"baseAssetId\":\"BTC\",\"quoteAssetId\":\"USDT\",\"baseQuantityScale\":8," +
                "\"feePolicy\":{\"productType\":\"SPOT\",\"feeTier\":\"NORMAL\",\"scheduleVersion\":1," +
                "\"makerPartsPerMillion\":0,\"takerPartsPerMillion\":0}}]"
        private const val REQUEST = "{\"markets\":$DOCUMENT}"
        private const val DOCUMENT_SHA256 = "a01e6f92204d886b5f75f803484333d506ce1155045ef3efe54128e0c62bfcbe"
    }
}

private class MarketConfigurationHttpProcess(
    environment: Map<String, String>,
) : AutoCloseable {
    private val directory = Files.createTempDirectory("market-http-")
    private val ready = directory.resolve("ready")
    private val log = directory.resolve("server.log")
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
    private val process =
        ProcessBuilder(
            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-cp",
            System.getProperty("marketConfigurationHttpTestClasspath"),
            "com.exchange.core.api.market.api.MarketConfigurationHttpTestServerKt",
            ready.toString(),
        ).apply {
            environment().keys.removeIf { it.startsWith("FUNDING_") || it.startsWith("EXCHANGE_MARKET_ADMIN_") }
            environment().putAll(environment)
            redirectErrorStream(true)
            redirectOutput(log.toFile())
        }.start()

    private var port = 0

    fun awaitReady() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (!Files.exists(ready) && process.isAlive && System.nanoTime() < deadline) Thread.sleep(25)
        check(Files.exists(ready)) { "HTTP test server did not start: ${output()}" }
        port = Files.readString(ready).toInt()
    }

    fun put(
        version: String,
        document: String,
    ): HttpResponse<String> = request("PUT", "/$version", document.toByteArray(Charsets.UTF_8))

    fun get(suffix: String): HttpResponse<String> = request("GET", suffix)

    fun request(
        method: String,
        suffix: String,
        body: ByteArray? = null,
        contentType: String? = "application/json",
        accept: String? = null,
    ): HttpResponse<String> {
        val request =
            HttpRequest
                .newBuilder(URI("http://127.0.0.1:$port/api/admin/market-configurations$suffix"))
                .timeout(Duration.ofSeconds(15))
                .method(method, body?.let(HttpRequest.BodyPublishers::ofByteArray) ?: HttpRequest.BodyPublishers.noBody())
        contentType?.let { request.header("Content-Type", it) }
        accept?.let { request.header("Accept", it) }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString(Charsets.UTF_8))
    }

    fun sendIncompleteOversizedBody(chunked: Boolean) {
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 5_000
            val framing = if (chunked) "Transfer-Encoding: chunked" else "Content-Length: 10000000"
            val output = socket.getOutputStream()
            output.write(
                (
                    "PUT /api/admin/market-configurations/350 HTTP/1.1\r\n" +
                        "Host: 127.0.0.1\r\nContent-Type: application/json\r\n$framing\r\n\r\n"
                ).toByteArray(Charsets.US_ASCII),
            )
            if (chunked) output.write("10001\r\n".toByteArray(Charsets.US_ASCII))
            output.write(ByteArray(65_537) { ' '.code.toByte() })
            if (chunked) output.write("\r\n".toByteArray(Charsets.US_ASCII))
            output.flush()
            // 나머지 본문과 chunked 종료 표식을 보내지 않아도, 읽기 상한에서 응답해야 한다.
            val status = socket.getInputStream().bufferedReader(Charsets.US_ASCII).readLine()
            assertTrue(status.contains("400"), status)
        }
    }

    fun output(): String = Files.readString(log)

    override fun close() {
        client.close()
        process.destroy()
        if (!process.waitFor(5, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            check(process.waitFor(5, TimeUnit.SECONDS))
        }
        Files.walk(directory).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
    }
}
