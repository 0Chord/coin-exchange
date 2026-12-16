package com.exchange.core.api.market.infrastructure.configuration

import com.exchange.core.api.market.application.model.ConfiguredMarket
import com.exchange.core.api.market.application.model.MarketRegistry
import java.security.MessageDigest
import java.sql.DriverManager
import java.sql.SQLException
import java.util.HexFormat

object MarketSettingsLoader {
    private const val LEGACY_MARKETS_ENV = "FUNDING_MARKETS_JSON"
    private const val DATABASE_URL_ENV = "FUNDING_MARKET_DB_URL"
    private const val DATABASE_USER_ENV = "FUNDING_MARKET_DB_USER"
    private const val DATABASE_PASSWORD_ENV = "FUNDING_MARKET_DB_PASSWORD"
    private const val CONFIGURATION_VERSION_ENV = "FUNDING_MARKET_CONFIG_VERSION"
    private const val CONTENT_SHA256_ENV = "FUNDING_MARKET_CONFIG_SHA256"

    private const val DATABASE_TIMEOUT_SECONDS = 5
    private val databaseEnvironmentKeys =
        setOf(DATABASE_URL_ENV, DATABASE_USER_ENV, DATABASE_PASSWORD_ENV, CONFIGURATION_VERSION_ENV, CONTENT_SHA256_ENV)
    val environmentKeys: Set<String> = databaseEnvironmentKeys + LEGACY_MARKETS_ENV

    /** 시작 경계에서만 읽는다. 미설정만 BTC 기본값이며, 잘못된 설정은 자원 생성 전에 실패한다. */
    fun load(environment: Map<String, String>): MarketRegistry {
        require(LEGACY_MARKETS_ENV !in environment) { "$LEGACY_MARKETS_ENV: 지원하지 않습니다. RDB 설정 버전을 지정하세요" }
        if (databaseEnvironmentKeys.none { it in environment }) {
            return MarketRegistry(listOf(ConfiguredMarket.BTC_USDT))
        }

        fun required(name: String): String = requireNotNull(environment[name]?.takeIf { it.isNotBlank() }) { "$name: 비어 있지 않은 설정이 필요합니다" }

        val url = required(DATABASE_URL_ENV)
        val user = required(DATABASE_USER_ENV)
        val password = required(DATABASE_PASSWORD_ENV)
        val version = required(CONFIGURATION_VERSION_ENV).toLongOrNull()
        require(version != null && version > 0) { "$CONFIGURATION_VERSION_ENV: 양수 Long이 필요합니다" }
        val expectedHash = required(CONTENT_SHA256_ENV)
        require(expectedHash.matches(Regex("[0-9a-f]{64}"))) { "$CONTENT_SHA256_ENV: 소문자 SHA-256 64자리가 필요합니다" }
        MarketDatabaseUrl.validate(url)
        val raw = readMarketsDocument(url, user, password, version)
        val actualHash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8)))
        require(actualHash == expectedHash) { "$CONTENT_SHA256_ENV: 설정 버전 $version 내용이 기대값과 다릅니다" }
        val markets = MarketConfigurationDocument.parse(raw)
        return MarketRegistry(markets.all(), version, actualHash)
    }

    /** 사용자 지정 옵션 뒤에 읽기 전용 모드와 제한 시간을 고정하고 JDBC 예외의 인증 정보를 노출하지 않는다. */
    private fun readMarketsDocument(
        url: String,
        user: String,
        password: String,
        version: Long,
    ): String {
        val boundedUrl =
            url + (if ('?' in url) "&" else "?") +
                "connectTimeout=$DATABASE_TIMEOUT_SECONDS&socketTimeout=$DATABASE_TIMEOUT_SECONDS&" +
                "loginTimeout=$DATABASE_TIMEOUT_SECONDS&readOnlyMode=always"
        val document =
            try {
                DriverManager.getConnection(boundedUrl, user, password).use { connection ->
                    connection.autoCommit = false
                    connection.isReadOnly = true
                    val sql = "select markets_document from market_configuration_release where config_version = ?"
                    connection.prepareStatement(sql).use { statement ->
                        statement.queryTimeout = DATABASE_TIMEOUT_SECONDS
                        statement.setLong(1, version)
                        statement.executeQuery().use { result ->
                            if (result.next()) result.getString(1) else null
                        }
                    }
                }
            } catch (_: SQLException) {
                throw IllegalStateException("$DATABASE_URL_ENV: 설정 버전 $version 조회에 실패했습니다")
            }
        return requireNotNull(document) { "$CONFIGURATION_VERSION_ENV: 설정 버전 $version 이 없습니다" }
    }
}
