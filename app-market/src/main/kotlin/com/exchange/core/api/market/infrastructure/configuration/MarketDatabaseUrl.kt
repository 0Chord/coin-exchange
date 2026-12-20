package com.exchange.core.api.market.infrastructure.configuration

import java.net.URI
import java.net.URISyntaxException
import java.util.Locale

internal object MarketDatabaseUrl {
    private val separateDatabaseOptions = setOf("user", "password", "service", "host", "port", "dbname", "pghost", "pgport", "pgdbname")

    /** 드라이버가 잘못된 주소를 로그에 남기기 전에 검사한다. URL 원문과 파싱 예외는 외부로 내보내지 않는다. */
    fun validate(url: String) {
        val uri =
            try {
                URI(url.removePrefix("jdbc:"))
            } catch (_: URISyntaxException) {
                null
            }
        val path = uri?.rawPath.orEmpty()
        val optionsValid =
            uri
                ?.rawQuery
                .orEmpty()
                .split('&')
                .filter { it.isNotEmpty() }
                .all { option ->
                    val name = option.substringBefore('=')
                    name.matches(Regex("[A-Za-z][A-Za-z0-9_]*")) && name.lowercase(Locale.ROOT) !in separateDatabaseOptions
                }
        require(
            url.startsWith("jdbc:postgresql://") && uri != null && uri.host != null &&
                uri.rawUserInfo == null && uri.rawFragment == null && !uri.rawAuthority.endsWith(':') &&
                (uri.port == -1 || uri.port in 1..65_535) &&
                path.startsWith('/') && path.length > 1 && '/' !in path.drop(1) && optionsValid,
        ) { "FUNDING_MARKET_DB_URL: 서버와 데이터베이스를 명시한 PostgreSQL JDBC URL이 필요하며 사용자·비밀번호는 별도 환경으로 지정합니다" }
    }
}
