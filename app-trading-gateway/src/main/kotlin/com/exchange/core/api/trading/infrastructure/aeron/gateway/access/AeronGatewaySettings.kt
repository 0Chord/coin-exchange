package com.exchange.core.api.trading.infrastructure.aeron.gateway.access

import java.nio.file.Path

/** HTTP 서버가 소유하는 연결 설정이다. 거래 노드의 기록 디렉터리와 공유하지 않는다. */
data class AeronGatewaySettings(
    val runRoot: Path,
    val ingressEndpoints: String,
    val egressEndpoint: String,
    val queueCapacity: Int = 1024,
    val maxInFlight: Int = 256,
    val resultTimeoutMs: Long = 5_000,
    val startupTimeoutMs: Long = 10_000,
    val drainTimeoutMs: Long = 10_000,
) {
    init {
        require(runRoot.isAbsolute) { "gateway 실행 루트는 절대 경로여야 합니다" }
        require(queueCapacity in 1..65_536 && maxInFlight in 1..4096)
        require(resultTimeoutMs in 1..60_000 && startupTimeoutMs in 1..60_000)
        require(drainTimeoutMs in 1..60_000) { "거래 종료 대기 시간은 1~60000ms여야 합니다" }
        val endpoint = Regex("[A-Za-z0-9_.-]+:[0-9]{1,5}")

        fun validAddress(value: String): Boolean = endpoint.matches(value) && value.substringAfterLast(':').toInt() in 1..65_535
        require(validAddress(egressEndpoint)) { "gateway 응답 주소가 잘못됐습니다" }
        val ingress = ingressEndpoints.split(',')
        require(
            ingress.isNotEmpty() &&
                ingress.all { value ->
                    val member = value.substringBefore('=', "").toIntOrNull()
                    member != null && member >= 0 && validAddress(value.substringAfter('=', ""))
                },
        ) { "gateway ingress 멤버 주소가 잘못됐습니다" }
        require(ingress.map { it.substringBefore('=').toInt() }.distinct().size == ingress.size) { "gateway 멤버 ID가 중복됐습니다" }
    }

    companion object {
        fun from(environment: Map<String, String>): AeronGatewaySettings {
            fun required(name: String): String = requireNotNull(environment[name]?.takeIf { it.isNotBlank() }) { "$name 설정이 필요합니다" }

            fun number(
                name: String,
                default: Long,
            ): Long = environment[name]?.let { requireNotNull(it.toLongOrNull()) { "$name 정수가 필요합니다" } } ?: default

            fun boundedInt(
                name: String,
                default: Int,
            ): Int {
                val value = number(name, default.toLong())
                require(value in 1..Int.MAX_VALUE.toLong()) { "$name 양수 Int가 필요합니다" }
                return value.toInt()
            }
            return AeronGatewaySettings(
                Path.of(required("TRADING_GATEWAY_RUN_ROOT")),
                required("TRADING_GATEWAY_INGRESS_ENDPOINTS"),
                required("TRADING_GATEWAY_EGRESS_ENDPOINT"),
                boundedInt("TRADING_GATEWAY_QUEUE_CAPACITY", 1024),
                boundedInt("TRADING_GATEWAY_MAX_IN_FLIGHT", 256),
                number("TRADING_GATEWAY_RESULT_TIMEOUT_MS", 5_000),
                number("TRADING_GATEWAY_STARTUP_TIMEOUT_MS", 10_000),
                number("TRADING_GATEWAY_DRAIN_TIMEOUT_MS", 10_000),
            )
        }
    }
}
