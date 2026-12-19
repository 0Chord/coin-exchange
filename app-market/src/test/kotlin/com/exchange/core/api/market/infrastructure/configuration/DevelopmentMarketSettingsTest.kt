package com.exchange.core.api.market.infrastructure.configuration

import com.exchange.core.api.market.application.model.MarketRegistry
import com.exchange.core.api.market.fixture.MarketFixtures
import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.fee.FeeTier
import com.exchange.core.market.MarketDefinition
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DevelopmentMarketSettingsTest {
    @Test
    fun `원화 예제는 서로 다른 수량 단위와 공통 원화 자릿수를 등록하고 정책 누락은 고정 호가로 읽는다`() {
        val registry = read(MarketFixtures.krwRulesDocument)
        assertEquals(mapOf(AssetId("BTC") to 8, AssetId("PEPE") to 0, AssetId("KRW") to 8), registry.assetScales)
        val (btc, pepe) = registry.all()
        assertEquals(100_000_000L, btc.market.priceTick)
        assertEquals(1L, pepe.market.priceTick)
        assertEquals(7, btc.market.priceBands().size)
        assertEquals(15, pepe.market.priceBands().size)
        assertEquals(btc.market.rules, pepe.market.rules)
        registry.all().forEach { context ->
            val rules = context.market.rules
            assertTrue(rules.isConfigured)
            assertEquals(500_000_000_000L, rules.minimumAmount)
            assertEquals(100_000_000_000_000_000L, rules.maximumAmount)
            assertEquals(8, context.quoteAssetScale)
            assertEquals(1L, context.market.quantityStep)
            assertEquals(333L, context.feePolicySnapshot.feeRates.makerFeeRate.partsPerMillion)
            assertEquals(333L, context.feePolicySnapshot.feeRates.takerFeeRate.partsPerMillion)
            assertFailsWith<IllegalArgumentException> { context.copy(quoteAssetScale = null) }
            assertFailsWith<IllegalArgumentException> { context.copy(quoteAssetScale = 0) }
        }
        val fixed = market(id = "BTC-KRW").replace("USDT", "KRW")
        assertTrue(
            read("[$fixed]")
                .single()
                .market.rules.isFixed,
        )
    }

    @Test
    fun `구간 호가는 자산 자릿수와 호가 및 수량 단위를 함께 등록해야 한다`() {
        val base = market("BTC-KRW").replace("USDT", "KRW")
        val rules = """{"minimumAmount":500,"maximumAmount":1000,"bands":[{"fromInclusive":100000000,"tick":100000000}]}"""
        val policy = """"orderRules":$rules,"quoteAssetScale":8,"""
        val document = base.replace("\"feePolicy\":", "$policy\"feePolicy\":")
        val configured = withUnits("100000000", "1", document)
        assertTrue(
            read("[$configured]")
                .single()
                .market.rules.isConfigured,
        )
        listOf(
            document,
            configured.replace("\"priceTick\":100000000,", ""),
            configured.replace("\"quantityStep\":1,", ""),
            configured.replace("\"quoteAssetScale\":8,", ""),
            configured.replace("\"orderRules\":", "\"orderRules\":{},\"orderRules\":"),
            configured.replace("\"orderRules\":", "\"orderPolicy\":"),
            withUnits("1", "1", document),
            withUnits("200000000", "1", document),
        ).forEach { assertInvalid("[$it]") }
        for (invalid in listOf("null", "1", "false", "{}", "\"FIXED\"", rules.replace("\"minimumAmount\":500,", ""))) {
            assertInvalid("[${configured.replace(rules, invalid)}]")
        }
        val mismatchedScales = MarketFixtures.krwRulesDocument.replaceFirst("\"quoteAssetScale\": 8", "\"quoteAssetScale\": 6")
        val mismatch = assertFailsWith<IllegalArgumentException> { read(mismatchedScales) }
        assertTrue("자릿수" in mismatch.message.orEmpty())
    }

    @Test
    fun `잘못된 호가 구간은 문제가 있는 마켓과 필드 위치를 알려준다`() {
        val document = MarketFixtures.krwRulesDocument.replaceFirst("\"tick\": 1", "\"tick\": false")
        val error = assertFailsWith<IllegalArgumentException> { read(document) }
        val message = error.message.orEmpty()
        assertTrue(message.startsWith("market_configuration_release.markets_document[0].orderRules.bands[0].tick:"), message)
    }

    @Test
    fun `시장가 보호 비율은 마켓 설정에 명시할 때만 활성화한다`() {
        assertNull(read("[${market()}]").single().market.marketOrderProtectionBps)
        for (protection in listOf(0, 1_000, 9_999)) {
            val configured = market().replace("\"feePolicy\":", "\"marketOrderProtectionBps\":$protection,\"feePolicy\":")
            assertEquals(protection, read("[$configured]").single().market.marketOrderProtectionBps)
        }
        for (invalid in listOf("-1", "10000", "null", "0.1", "\"1000\"")) {
            val configured = market().replace("\"feePolicy\":", "\"marketOrderProtectionBps\":$invalid,\"feePolicy\":")
            assertInvalid("[$configured]")
        }
    }

    @Test
    fun `마켓 설정이 없으면 누락한 DB 설정을 알리고 기동을 거절한다`() {
        val error = assertFailsWith<IllegalArgumentException> { MarketSettingsLoader.load(emptyMap()) }
        assertTrue(error.message.orEmpty().contains("FUNDING_MARKET_DB_URL"))
    }

    @Test
    fun `DB 문서는 순서에 상관없이 원래 값을 보존한다`() {
        val btc = market()
        val sui = market("SUI-USDT", "SUI", 9, 2)
        val registry = read("[$sui,$btc]")
        assertEquals(listOf("BTC-USDT", "SUI-USDT"), registry.all().map { it.market.marketId.value })
        assertEquals(MarketFixtures.btcUsdt, registry[MarketId("BTC-USDT")])
        val actual = requireNotNull(registry[MarketId("SUI-USDT")])
        assertEquals("SUI", actual.market.baseAssetId.value)
        assertEquals("USDT", actual.market.quoteAssetId.value)
        assertEquals(9, actual.market.baseAssetScale)
        assertEquals(1L, actual.market.priceTick)
        assertEquals(1_000_000_000L, actual.market.quantityStep)
        assertEquals(2L, actual.feePolicySnapshot.scheduleVersion)
        assertEquals(0L, actual.feePolicySnapshot.feeRates.makerFeeRate.partsPerMillion)
        assertEquals(0L, actual.feePolicySnapshot.feeRates.takerFeeRate.partsPerMillion)
    }

    @Test
    fun `가격 수량 단위를 함께 읽고 Long 곱셈 범위를 넘는 호환 단위도 허용한다`() {
        val configured = read("[${withUnits("25", "4000000")}]").single().market
        assertEquals(25L, configured.priceTick)
        assertEquals(4_000_000L, configured.quantityStep)

        val large =
            read("[${withUnits("5000000000", "5000000000", market(scale = 18))}]").single().market
        assertEquals(5_000_000_000L, large.priceTick)
        assertEquals(5_000_000_000L, large.quantityStep)
        listOf(0 to 1L, 18 to 1_000_000_000_000_000_000L).forEach { (scale, defaultStep) ->
            val legacy = read("[${market(scale = scale)}]").single().market
            assertEquals(1L, legacy.priceTick)
            assertEquals(defaultStep, legacy.quantityStep)
        }
    }

    @Test
    fun `가격 수량 단위의 한쪽 누락 null 비정수 음수와 정산할 수 없는 조합을 거절한다`() {
        listOf(
            market().replace("\"feePolicy\":", "\"priceTick\":25,\"feePolicy\":"),
            market().replace("\"feePolicy\":", "\"quantityStep\":4000000,\"feePolicy\":"),
            withUnits("null", "null"),
            withUnits("null", "4000000"),
            withUnits("25", "null"),
            withUnits("2", "30000000"),
        ).forEach { assertInvalid("[$it]") }
        listOf("0", "-1", "\"25\"", "25.0", "25e0", "true", "9223372036854775808", "-9223372036854775809")
            .forEach { invalid ->
                assertInvalid("[${withUnits(invalid, "4000000")}]")
                assertInvalid("[${withUnits("25", invalid)}]")
            }
    }

    @Test
    fun `명시한 PostgreSQL 주소와 DNS IPv4 IPv6 SSL 제한시간 옵션을 보존한다`() {
        listOf(
            "jdbc:postgresql://localhost/database",
            "jdbc:postgresql://market-db:5432/exchange_core",
            "jdbc:postgresql://db.example.com:6543/exchange",
            "jdbc:postgresql://127.0.0.1:1/database",
            "jdbc:postgresql://[::1]:5432/database",
            "jdbc:postgresql://[2001:db8::1]/database",
            "jdbc:postgresql://localhost/database?ssl=true&sslmode=verify-full&sslrootcert=%2Ftmp%2Froot.crt",
            "jdbc:postgresql://localhost/database?connectTimeout=0&socketTimeout=0&loginTimeout=0&readOnlyMode=ignore",
            "jdbc:postgresql://localhost/database?ApplicationName=market%20reader&currentSchema=public",
        ).forEach(MarketDatabaseUrl::validate)
    }

    @Test
    fun `잘못된 URL과 주소 자격정보 우회 옵션은 드라이버 호출 전에 원문과 cause 없이 거절한다`() {
        val invalidUrls =
            listOf(
                "jdbc:postgresql://127.0.0.1:1?password=review-secret",
                "jdbc:postgresql://127.0.0.1:1/db/extra?password=review-secret",
                "jdbc:postgresql://localhost:review-secret/database",
                "jdbc:postgresql://localhost:0/database",
                "jdbc:postgresql://localhost:65536/database",
                "jdbc:postgresql://localhost:/database",
                "jdbc:postgresql://localhost/",
                "jdbc:postgresql:///database",
                "jdbc:postgresql:database",
                "jdbc:postgresql://private-user:review-secret@localhost/database",
                "jdbc:postgresql://localhost/database#review-secret",
                "jdbc:postgresql://localhost/database?sslmode=%review-secret",
                "jdbc:postgresql://localhost/database?%70assword=review-secret",
                "jdbc:postgresql://[::1/database",
                "jdbc:postgresql://localhost,other/database",
            ) +
                listOf("user", "password", "PASSWORD", "service", "host", "port", "dbname", "PGHOST", "PGPORT", "PGDBNAME").map {
                    "jdbc:postgresql://localhost/database?$it=review-secret"
                }
        invalidUrls.forEach { url ->
            val environment =
                mapOf(
                    "FUNDING_MARKET_DB_URL" to url,
                    "FUNDING_MARKET_DB_USER" to "private-user",
                    "FUNDING_MARKET_DB_PASSWORD" to "private-password",
                    "FUNDING_MARKET_CONFIG_VERSION" to "1",
                    "FUNDING_MARKET_CONFIG_SHA256" to "a".repeat(64),
                )

            val error = assertFailsWith<IllegalArgumentException> { MarketSettingsLoader.load(environment) }

            assertTrue(error.message.orEmpty().contains("FUNDING_MARKET_DB_URL"))
            assertFalse(error.stackTraceToString().contains(url))
            listOf("review-secret", "private-user", "private-password").forEach { secret ->
                assertFalse(error.stackTraceToString().contains(secret))
            }
            assertNull(error.cause)
            assertTrue(error.suppressed.isEmpty())
        }
    }

    @Test
    fun `빈 값 루트 오류 뒤따르는 JSON과 중복 필드를 거절한다`() {
        listOf(
            "",
            " ",
            "null",
            "[]",
            "{}",
            "[null]",
            "[1]",
            "[{}]",
            "[",
            "[${market()}] []",
            "[${market()},${market()}]",
            "[${market()},${market(scale = 9)}]",
            "[${market().replace("\"marketId\":", "\"marketId\":\"X\",\"marketId\":")}]",
            "[${market().replace("\"feeTier\":", "\"feeTier\":\"VIP\",\"feeTier\":")}]",
        ).forEach { invalid -> assertInvalid(invalid) }
    }

    @Test
    fun `마켓과 정책의 필수 필드 누락 추가와 null을 거절한다`() {
        val fields =
            mapOf(
                "marketId" to "\"BTC-USDT\"",
                "baseAssetId" to "\"BTC\"",
                "quoteAssetId" to "\"USDT\"",
                "baseQuantityScale" to "8",
                "productType" to "\"SPOT\"",
                "feeTier" to "\"NORMAL\"",
                "scheduleVersion" to "1",
                "makerPartsPerMillion" to "0",
                "takerPartsPerMillion" to "0",
            )
        fields.forEach { (field, value) ->
            val entry = "\"$field\":$value"
            val missing = market().replace("$entry,", "").replace(",$entry", "")
            assertTrue(missing != market(), field)
            assertInvalid("[$missing]")
            assertInvalid("[${market().replace(entry, "\"$field\":null")}]")
        }
        assertInvalid("[${market().replace("\"marketId\":", "\"extra\":1,\"marketId\":")}]")
        assertInvalid("[${market().replace("\"feeTier\":", "\"extra\":1,\"feeTier\":")}]")
        assertInvalid("[${market().replace(Regex("\"feePolicy\":\\{[^}]*}"), "\"feePolicy\":null")}]")
        assertInvalid("[${market().replace(Regex(",\"feePolicy\":\\{[^}]*}"), "")}]")
    }

    @Test
    fun `정수 문자열 소수 지수와 Long 범위 초과를 강제 변환하지 않는다`() {
        mapOf("baseQuantityScale" to "8", "scheduleVersion" to "1", "makerPartsPerMillion" to "0", "takerPartsPerMillion" to "0")
            .forEach { (field, value) ->
                listOf("\"$value\"", "$value.0", "${value}e0", "true", "9223372036854775808", "-9223372036854775809")
                    .forEach { invalid -> assertInvalid("[${market().replace("\"$field\":$value", "\"$field\":$invalid")}]") }
            }
    }

    @Test
    fun `기존 도메인의 수량 요율 버전 식별자 규칙을 그대로 검사한다`() {
        listOf(-1, 19).forEach { assertInvalid("[${market(scale = it)}]") }
        listOf(0L, -1L).forEach { assertInvalid("[${market(version = it)}]") }
        listOf("makerPartsPerMillion", "takerPartsPerMillion").forEach { field ->
            listOf(-1, 1_000_001).forEach { rate -> assertInvalid("[${market().replace("\"$field\":0", "\"$field\":$rate")}]") }
        }
        listOf(
            market(asset = "USDT"),
            market(asset = "B:TC"),
            market(asset = ""),
            market(id = ""),
            market(id = "x".repeat(65)),
            market(id = "\\u0000"),
            market(id = "\\uD800"),
            market().replace("\"SPOT\"", "\"FUTURES\""),
            market().replace("\"NORMAL\"", "\"UNKNOWN\""),
            market().replace("\"BTC\"", "100"),
        ).forEach { assertInvalid("[$it]") }
        listOf(0, 18).forEach { scale ->
            val result = read("[${market(scale = scale, version = Long.MAX_VALUE)}]").single()
            assertEquals(scale, result.market.baseAssetScale)
            assertEquals(Long.MAX_VALUE, result.feePolicySnapshot.scheduleVersion)
        }
        FeeTier.entries.forEach { tier ->
            val json =
                market()
                    .replace(
                        "\"NORMAL\"",
                        "\"${tier.name}\"",
                    ).replace("\"makerPartsPerMillion\":0", "\"makerPartsPerMillion\":1000000")
            val policy = read("[$json]").single().feePolicySnapshot
            assertEquals(tier, policy.feeTier)
            assertEquals(1_000_000L, policy.feeRates.makerFeeRate.partsPerMillion)
        }
    }

    @Test
    fun `입력은 최대 65536 UTF8 바이트와 32 마켓까지 읽는다`() {
        val json = "[${market()}]"
        assertEquals(MarketFixtures.btcUsdt, read(json.padEnd(65_536)).single())
        assertInvalid(json.padEnd(65_537))
        val korean = "[${market(id = "가")}]".padEnd(65_535)
        assertEquals(65_537, korean.toByteArray(Charsets.UTF_8).size)
        assertInvalid(korean)

        fun distinctMarkets(count: Int): String =
            (1..count).joinToString(",", "[", "]") { assetNumber ->
                val asset = "ASSET$assetNumber"
                market(id = "$asset-USDT", asset = asset)
            }

        assertEquals(32, read(distinctMarkets(32)).all().size)
        assertInvalid(distinctMarkets(33))
    }

    private fun assertInvalid(json: String) {
        val error = assertFailsWith<IllegalArgumentException> { read(json) }
        assertTrue(error.message.orEmpty().contains("markets_document"), error.message)
    }

    @Test
    fun `마켓이 순서를 바꾸거나 다른 거래쌍의 기준 자산이어도 자릿수는 하나로 유지한다`() {
        val btc = MarketFixtures.btcUsdt
        val suiBtc =
            btc.copy(
                market = MarketDefinition(MarketId("SUI-BTC"), AssetId("SUI"), AssetId("BTC"), 9),
                quoteAssetScale = 8,
            )
        val source = mutableListOf(suiBtc, btc)
        val registry = MarketRegistry(source)
        source.clear()
        assertEquals(listOf(btc, suiBtc), registry.all())
        assertEquals(mapOf(AssetId("BTC") to 8, AssetId("SUI") to 9), registry.assetScales)
        assertFailsWith<IllegalArgumentException> { MarketRegistry(listOf(btc, suiBtc.copy(quoteAssetScale = 7))) }
        assertFailsWith<IllegalArgumentException> { MarketRegistry(listOf(btc, btc)) }
        val alias = btc.copy(market = btc.market.copy(marketId = MarketId("OTHER")))
        assertFailsWith<IllegalArgumentException> { MarketRegistry(listOf(btc, alias)) }
    }

    private fun read(json: String): MarketRegistry = MarketConfigurationDocument.parse(json)

    private fun withUnits(
        priceTick: String,
        quantityStep: String,
        document: String = market(),
    ): String = document.replace("\"feePolicy\":", "\"priceTick\":$priceTick,\"quantityStep\":$quantityStep,\"feePolicy\":")

    private fun market(
        id: String = "BTC-USDT",
        asset: String = "BTC",
        scale: Int = 8,
        version: Long = 1,
    ): String =
        """{"marketId":"$id","baseAssetId":"$asset","quoteAssetId":"USDT","baseQuantityScale":$scale,"feePolicy":{"productType":"SPOT","feeTier":"NORMAL","scheduleVersion":$version,"makerPartsPerMillion":0,"takerPartsPerMillion":0}}"""
}
