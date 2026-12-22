package com.exchange.core.support

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.testcontainers.postgresql.PostgreSQLContainer
import java.net.ServerSocket
import java.time.Duration

/** 조회 테스트만 DB를 준비하며 제품에는 fixture 입력 경로를 추가하지 않는다. */
internal class OrderQueryTestDatabase(
    socketTimeoutSeconds: Int? = null,
    private val keepHostPortOnStop: Boolean = false,
) : AutoCloseable {
    private val database =
        if (keepHostPortOnStop) {
            object : PostgreSQLContainer("postgres:16-alpine") {
                init {
                    val hostPort = ServerSocket(0).use { it.localPort }
                    addFixedExposedPort(hostPort, 5432)
                }
            }
        } else {
            PostgreSQLContainer("postgres:16-alpine")
        }

    init {
        database.withStartupTimeout(Duration.ofSeconds(60))
        database.withUrlParam("sslmode", "disable")
        if (socketTimeoutSeconds != null) {
            database.withUrlParam("socketTimeout", socketTimeoutSeconds.toString())
        }
        try {
            database.start()
        } catch (error: Throwable) {
            database.stop()
            throw error
        }
    }

    val properties: Map<String, String>
        get() =
            mapOf(
                "spring.datasource.url" to database.jdbcUrl,
                "spring.datasource.username" to database.username,
                "spring.datasource.password" to database.password,
                "exchange.order-query.funds-lineage-high" to "41",
                "exchange.order-query.funds-lineage-low" to "42",
                "exchange.order-query.supported-markets" to "BTC-USDT,ETH-USDT",
            )

    fun jdbc(): JdbcTemplate = JdbcTemplate(DriverManagerDataSource(database.jdbcUrl, database.username, database.password))

    fun clearLegacyProjection() {
        val connection = jdbc()
        check(connection.queryForObject("select count(*) from order_query.order_policy_origin", Long::class.java) == 0L)
        connection.execute(
            """
            delete from order_query.candle;
            delete from order_query.candle_progress;
            delete from order_query.balance_projection;
            delete from order_query.balance_progress;
            delete from order_query.settlement_posting;
            delete from order_query.settlement_transaction;
            delete from order_query.source_receipt;
            delete from order_query.kafka_funds_ledger_position;
            delete from order_query.funds_ledger_batch;
            delete from order_query.feed_stream;
            delete from order_query.published_asset_scale;
            delete from order_query.feed_consumer;
            delete from order_query.applied_batch;
            delete from order_query.order_record;
            delete from order_query.query_progress;
            """.trimIndent(),
        )
    }

    /** 일시 정지한 컨테이너를 같은 연결 설정과 데이터로 재개한다. */
    fun whilePaused(work: () -> Unit) {
        val id = database.containerId
        database.dockerClient.pauseContainerCmd(id).exec()
        try {
            check(
                database.dockerClient
                    .inspectContainerCmd(id)
                    .exec()
                    .state.paused == true,
            )
            work()
        } finally {
            database.dockerClient.unpauseContainerCmd(id).exec()
        }
    }

    fun whileStopped(work: () -> Unit) {
        check(keepHostPortOnStop)
        val id = database.containerId
        database.dockerClient.stopContainerCmd(id).exec()
        try {
            check(
                database.dockerClient
                    .inspectContainerCmd(id)
                    .exec()
                    .state.running == false,
            )
            work()
        } finally {
            database.dockerClient.startContainerCmd(id).exec()
            val deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos()
            while (database.execInContainer("pg_isready").exitCode != 0) {
                check(System.nanoTime() - deadline < 0) { "PostgreSQL 재기동 뒤 연결을 준비하지 못했습니다" }
                Thread.sleep(100)
            }
        }
    }

    override fun close() = database.stop()
}
