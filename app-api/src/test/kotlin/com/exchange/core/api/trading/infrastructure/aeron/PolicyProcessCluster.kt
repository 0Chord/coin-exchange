package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.trading.infrastructure.aeron.settings.SplitClusterSettings
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitOrderDeliveryEndpoint
import com.exchange.core.trading.request.topology.TradingServiceRole
import io.aeron.Aeron
import io.aeron.AeronCounters
import io.aeron.cluster.ElectionState
import io.aeron.cluster.service.Cluster
import io.aeron.cluster.service.ClusterCounters
import org.agrona.concurrent.status.CountersReader
import org.junit.jupiter.api.TestReporter
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** 각 멤버는 독립 JVM에서 개발 노드를 실행한다. 부모가 띄운 해당 프로세스만 종료한다. */
internal class PolicyProcessCluster(
    private val directory: Path,
    private val role: TradingServiceRole,
    environment: Map<String, String>,
    base: Int,
) : AutoCloseable {
    private val funds = listOf(base, base + 48, base + 64)
    private val matching = listOf(base + 16, base + 80, base + 96)
    private val ports = if (role == TradingServiceRole.FUNDS) funds else matching
    private val members = ports.mapIndexed { i, port -> "$i," + (0..4).joinToString(",") { "127.0.0.1:" + (port + it) } }.joinToString("|")
    private val nodes =
        ports.mapIndexed { index, port ->
            Member(
                environment +
                    mapOf(
                        "FUNDING_MEMBERS" to members,
                        "FUNDING_MEMBER_ID" to index.toString(),
                        "FUNDING_BASE_PORT" to port.toString(),
                        "FUNDING_RUN_ROOT" to directory.resolve("$role-$index").toString(),
                        "SPLIT_FUNDS_INGRESS" to ingress(funds),
                        "SPLIT_MATCHING_INGRESS" to ingress(matching),
                    ),
            )
        }

    private fun ingress(values: List<Int>): String = values.mapIndexed { index, port -> "$index=127.0.0.1:$port" }.joinToString(",")

    fun endpoint(driver: String) = SplitOrderDeliveryEndpoint(driver, ingress(ports), "127.0.0.1:0", nodes.first().settings.clusterId, 2)

    fun start(recover: Boolean) {
        nodes.forEach { it.launch(recover) }
        nodes.forEach { it.awaitReady() }
        awaitLeader()
    }

    fun killLeader(reporter: TestReporter) {
        val old = awaitLeader()
        old.member.kill()
        val elected = awaitLeader(old)
        reporter.publishEntry(
            role.name,
            "SIGKILL ${old.pid} -> ${elected.pid}, term ${old.term} -> ${elected.term}, committed ${old.commit} -> ${elected.commit}",
        )
    }

    private data class Leader(
        val member: Member,
        val pid: Long,
        val term: Long,
        val commit: Long,
    )

    private fun awaitLeader(previous: Leader? = null): Leader {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(35)
        while (System.nanoTime() < deadline) {
            val leader = nodes.mapNotNull { it.leader() }.singleOrNull()
            if (leader != null &&
                (previous == null || (leader.pid != previous.pid && leader.term > previous.term && leader.commit >= previous.commit))
            ) {
                return leader
            }
            Thread.sleep(40)
        }
        error("$role 새 리더의 확정 범위를 확인하지 못했습니다. 이전 리더 $previous")
    }

    override fun close() {
        val failures = nodes.mapNotNull { runCatching { it.stop() }.exceptionOrNull() }
        if (failures.isNotEmpty()) {
            failures.drop(1).forEach(failures.first()::addSuppressed)
            throw failures.first()
        }
    }

    private inner class Member(
        val environment: Map<String, String>,
    ) {
        val settings = SplitClusterSettings(environment).node()
        private var process: Process? = null
        private var client: Aeron? = null
        private lateinit var log: Path

        fun launch(recover: Boolean) {
            check(process == null)
            log = directory.resolve("$role-${settings.transport.memberId}-$recover.log")
            val command =
                tradingProcessCommand(
                    "com.exchange.core.api.trading.infrastructure.aeron.DevelopmentSplitTradingMainKt",
                ).toMutableList()
            command.addAll(1, listOf("-Xms32m", "-Xmx128m", "-XX:+UseSerialGC", "-XX:MaxDirectMemorySize=192m"))
            val builder = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile())
            val child = builder.environment()
            child.keys.removeIf { it.startsWith("SPLIT_") || it.startsWith("FUNDING_") || it.startsWith("EXCHANGE_ORDER_QUERY_") }
            child.putAll(environment)
            child["FUNDING_RECOVER_EXISTING"] = recover.toString()
            process = builder.start()
        }

        fun awaitReady() {
            val running = checkNotNull(process)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(65)
            while (running.isAlive && System.nanoTime() < deadline) {
                if (Files.readString(log).lineSequence().any { it.startsWith("FUNDING_EVENT ") && it.contains("SPLIT_RUNTIME_READY") }) {
                    client = Aeron.connect(Aeron.Context().aeronDirectoryName(settings.transport.driverDirectory))
                    return
                }
                Thread.sleep(50)
            }
            error("노드 기동 실패 PID ${running.pid()}\n${Files.readString(log).takeLast(4_000)}")
        }

        fun leader(): Leader? {
            val running = process ?: return null
            check(running.isAlive) { Files.readString(log).takeLast(4_000) }
            val counters = checkNotNull(client).countersReader()

            fun value(type: Int): Long {
                val id = ClusterCounters.find(counters, type, settings.clusterId)
                return if (id == CountersReader.NULL_COUNTER_ID) -1L else counters.getCounterValue(id)
            }
            val term = value(AeronCounters.CLUSTER_LEADERSHIP_TERM_ID_TYPE_ID)
            val committed = value(AeronCounters.CLUSTER_COMMIT_POSITION_TYPE_ID)
            if (minOf(term, committed) < 0 ||
                value(AeronCounters.CLUSTER_NODE_ROLE_TYPE_ID) !=
                Cluster.Role.LEADER
                    .code()
                    .toLong() ||
                value(AeronCounters.CLUSTER_ELECTION_STATE_TYPE_ID) != ElectionState.CLOSED.code().toLong() ||
                term != value(AeronCounters.CLUSTER_LEADERSHIP_TERM_ID_TYPE_ID)
            ) {
                return null
            }
            return Leader(this, running.pid(), term, committed)
        }

        fun kill() {
            client?.close()
            client = null
            val running = checkNotNull(process)
            running.destroyForcibly()
            check(running.waitFor(10, TimeUnit.SECONDS) && running.exitValue() == 137)
            process = null
        }

        fun stop() {
            try {
                client?.close()
            } finally {
                client = null
                process?.cleanupTradingProcess()
                process = null
            }
        }
    }
}
