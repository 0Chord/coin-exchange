package com.exchange.core.api.trading.infrastructure.aeron

import org.flywaydb.core.Flyway
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.Network
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.images.builder.Transferable
import org.testcontainers.postgresql.PostgreSQLContainer
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

internal class PostgresLedgerFailoverCluster : AutoCloseable {
    private val network = Network.newNetwork()
    private val primary =
        PostgreSQLContainer(IMAGE)
            .withNetwork(network)
            .withNetworkAliases(PRIMARY_HOST)
            .withDatabaseName(DATABASE)
            .withUsername(USER)
            .withPassword(PASSWORD)
            .withCommand("postgres", "-c", "fsync=on")
            .withStartupTimeout(Duration.ofSeconds(60))
            .withCopyToContainer(
                Transferable.of(
                    """
                    printf '\nhost replication $USER all scram-sha-256\n' >> "${'$'}PGDATA/pg_hba.conf"
                    """.trimIndent() + "\n",
                ),
                "/docker-entrypoint-initdb.d/10-ledger-replication.sh",
            )
    private val standby =
        StandbyContainer()
            .withNetwork(network)
            .withExposedPorts(POSTGRES_PORT)
            .withEnv("PGPASSWORD", PASSWORD)
            .withCommand(
                "sh",
                "-ec",
                """
                mkdir -p "${'$'}PGDATA"
                chown postgres:postgres "${'$'}PGDATA"
                chmod 700 "${'$'}PGDATA"
                gosu postgres pg_basebackup --host=$PRIMARY_HOST --username=$USER --no-password \
                    --pgdata="${'$'}PGDATA" --wal-method=stream --write-recovery-conf
                exec docker-entrypoint.sh postgres
                """.trimIndent(),
            ).waitingFor(Wait.forLogMessage(".*database system is ready to accept read-only connections.*\\n", 1))
            .withStartupTimeout(Duration.ofSeconds(60))

    val primaryDataSource: DriverManagerDataSource
        get() = dataSource(primary.endpoint())

    val standbyDataSource: DriverManagerDataSource
        get() = dataSource(standby.endpoint())

    fun writerDataSource(): DriverManagerDataSource =
        dataSource(
            hosts = "${primary.endpoint()},${standby.endpoint()}",
            settings = "&targetServerType=primary&hostRecheckSeconds=0",
        )

    fun start() {
        primary.start()
        Flyway
            .configure()
            .dataSource(primaryDataSource)
            .load()
            .migrate()
        standby.start()
        assertTrue(inRecovery(), "PostgreSQL 대기 서버가 읽기 전용 복구 상태여야 한다")
        awaitWalReceiverStatus("streaming")
    }

    fun disconnectStandby(): String {
        val standbyJdbc = JdbcTemplate(standbyDataSource)
        standbyJdbc.execute("alter system reset primary_conninfo")
        assertEquals(true, standbyJdbc.queryForObject("select pg_reload_conf()", Boolean::class.javaObjectType))
        awaitWalReceiverStatus(null)
        return standbyReceivePosition()
    }

    fun standbyReceivePosition(): String =
        assertNotNull(
            JdbcTemplate(standbyDataSource).queryForObject("select pg_last_wal_receive_lsn()::text", String::class.java),
            "PostgreSQL 대기 서버가 수신한 WAL 위치",
        )

    fun stopPrimary() {
        primary.stop()
        assertFalse(primary.isRunning, "기존 PostgreSQL 주 서버가 중지되어야 한다")
    }

    fun promoteStandby() {
        assertTrue(inRecovery(), "승격 전에는 PostgreSQL 대기 서버가 읽기 전용이어야 한다")
        val standbyJdbc = JdbcTemplate(standbyDataSource)
        assertEquals(true, standbyJdbc.queryForObject("select pg_promote(wait_seconds => 10)", Boolean::class.javaObjectType))
        assertFalse(inRecovery(), "승격 후에는 PostgreSQL 대기 서버가 쓰기 가능한 주 서버여야 한다")
    }

    private fun inRecovery(): Boolean =
        assertNotNull(JdbcTemplate(standbyDataSource).queryForObject("select pg_is_in_recovery()", Boolean::class.javaObjectType))

    private fun awaitWalReceiverStatus(expected: String?) {
        val jdbc = JdbcTemplate(standbyDataSource)
        val deadline = System.nanoTime() + KafkaFundsLedgerTestFixture.timeout.toNanos()
        var status = walReceiverStatus(jdbc)
        while (status != expected && System.nanoTime() - deadline < 0) {
            Thread.sleep(20)
            status = walReceiverStatus(jdbc)
        }
        assertEquals(expected, status, "PostgreSQL 대기 서버의 WAL 수신기 상태")
    }

    private fun walReceiverStatus(jdbc: JdbcTemplate): String? =
        jdbc.queryForList("select status from pg_stat_wal_receiver", String::class.java).singleOrNull()

    private fun GenericContainer<*>.endpoint(): String = "$host:${getMappedPort(POSTGRES_PORT)}"

    private fun dataSource(
        hosts: String,
        settings: String = "",
    ): DriverManagerDataSource =
        DriverManagerDataSource("jdbc:postgresql://$hosts/$DATABASE?connectTimeout=2&socketTimeout=5$settings", USER, PASSWORD)

    override fun close() {
        network.use {
            primary.use { standby.close() }
        }
    }

    private class StandbyContainer : GenericContainer<StandbyContainer>(IMAGE)

    private companion object {
        const val IMAGE = "postgres:16-alpine"
        const val PRIMARY_HOST = "ledger-primary"
        const val POSTGRES_PORT = 5432
        const val DATABASE = "ledger"
        const val USER = "ledger_test"
        const val PASSWORD = "ledger_test"
    }
}
