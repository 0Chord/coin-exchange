package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.trading.infrastructure.aeron.bootstrap.SplitArchiveProgress
import com.exchange.core.api.trading.infrastructure.aeron.configuration.PolicyExpansion
import com.exchange.core.api.trading.infrastructure.aeron.configuration.SplitTradingConfiguration
import com.exchange.core.api.trading.infrastructure.aeron.delivery.FundsDispatchSource
import com.exchange.core.api.trading.infrastructure.aeron.delivery.orders.FundsOrderDeliveryAgent
import com.exchange.core.api.trading.infrastructure.aeron.recording.SPLIT_ARCHIVE_APPLIED_TYPE_ID
import com.exchange.core.api.trading.infrastructure.aeron.recording.splitArchiveAppliedLabel
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitOrderDeliveryConnectAttempt
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitOrderDeliveryConnection
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitOrderDeliveryConnectionFactory
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitOrderDeliveryEndpoint
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCommand
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryReply
import com.exchange.core.trading.protocol.dispatch.FundsDispatchRead
import com.exchange.core.trading.protocol.dispatch.FundsDispatchReadStatus
import com.exchange.core.trading.protocol.dispatch.FundsDispatchStream
import com.exchange.core.trading.request.topology.TradingServiceRole
import io.aeron.Aeron
import io.aeron.driver.MediaDriver
import io.aeron.driver.ThreadingMode
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class LiveDeliveryConfigurationTest {
    @TempDir lateinit var directory: Path
    private val funds = SplitOrderDeliveryEndpoint("/unused", "0=localhost:9000", "localhost:0", 198, 2)
    private val matching = funds.copy(clusterId = 199)

    @Test
    fun `구성 잠금 이전의 미승인 후속 배치는 매칭 담당 계보가 같아도 인정하지 않는다`() {
        val fixture = PolicyExpansionFixture(directory)
        val next = PolicyExpansion.next(fixture.original, fixture.second)
        val source = Source(fixture.original)
        worker(source, next).use { agent ->
            assertFailsWith<IllegalArgumentException> { repeat(4) { agent.doWork() } }
            assertEquals(emptySet(), source.reads)
        }
    }

    @Test
    fun `자금이 잠근 후속 매칭에는 기존 스트림만 전달하고 새 세대부터 신규 마켓도 읽는다`() {
        val fixture = PolicyExpansionFixture(directory)
        val next = PolicyExpansion.next(fixture.original, fixture.second)
        val source = Source(fixture.original)
        source.preparedConfiguration = next
        val original =
            fixture.original.topology.assignments
                .single()
                .marketId
        val oldStream = fixture.original.dispatchConfiguration.stream(original)
        worker(source, next).use { agent ->
            repeat(8) { agent.doWork() }
            assertEquals(setOf(oldStream), source.reads)
            source.reads.clear()
            source.runtimeConfiguration = next
            source.preparedConfiguration = null
            source.generation++
            repeat(8) { agent.doWork() }
            assertEquals(setOf(oldStream, next.dispatchConfiguration.stream(fixture.added.marketId)), source.reads)
            assertNull(agent.failure)
            source.runtimeConfiguration = fixture.original
            source.generation++
            assertFailsWith<IllegalArgumentException> { agent.doWork() }
        }
    }

    @Test
    fun `마켓 전환 시 기존과 후속 Archive 조회 위치는 같은 적용 순번으로 전진하며 중복 등록하지 않는다`() {
        val fixture = PolicyExpansionFixture(directory)
        val settings = fixture.node(TradingServiceRole.FUNDS)
        val before = settings.configuration
        val after = PolicyExpansion.next(before, fixture.second)
        val media =
            MediaDriver
                .Context()
                .aeronDirectoryName(directory.resolve("driver").toString())
                .dirDeleteOnShutdown(true)
                .threadingMode(ThreadingMode.SHARED)
        MediaDriver.launch(media).use { driver ->
            Aeron.connect(Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName())).use { client ->
                val counters = client.countersReader()

                fun positions(configuration: SplitTradingConfiguration): List<Long> {
                    val expected =
                        splitArchiveAppliedLabel(settings.clusterId, settings.transport.memberId, configuration.resultTopologySha256)
                    val result = mutableListOf<Long>()
                    counters.forEach { id, type, _, label ->
                        if (type == SPLIT_ARCHIVE_APPLIED_TYPE_ID && label == expected) result += counters.getCounterValue(id)
                    }
                    return result
                }
                SplitArchiveProgress(client, settings).use { progress ->
                    progress.publish(before, 128L)
                    assertEquals(listOf(128L), positions(before))
                    assertEquals(emptyList(), positions(after))
                    progress.publish(after, 192L)
                    assertEquals(listOf(192L), positions(before))
                    assertEquals(listOf(192L), positions(after))
                    progress.publish(after, 256L)
                    assertEquals(listOf(256L), positions(before))
                    assertEquals(listOf(256L), positions(after))
                }
            }
        }
    }

    private class Source(
        override var runtimeConfiguration: SplitTradingConfiguration,
    ) : FundsDispatchSource {
        override var preparedConfiguration: SplitTradingConfiguration? = null
        var generation = 1L
        val reads = mutableSetOf<FundsDispatchStream>()

        override fun activeGeneration() = generation

        override fun readDispatch(
            generation: Long,
            stream: FundsDispatchStream,
            fromSequence: Long,
            maxEntries: Int,
            maxBytes: Long,
        ): CompletableFuture<FundsDispatchRead> {
            assertEquals(this.generation, generation)
            reads += stream
            return CompletableFuture.completedFuture(FundsDispatchRead(FundsDispatchReadStatus.BATCH, nextSequence = fromSequence))
        }
    }

    private fun worker(
        source: Source,
        installed: SplitTradingConfiguration,
    ): FundsOrderDeliveryAgent {
        val codec = SplitOrderDeliveryCodec(2)
        val connections =
            SplitOrderDeliveryConnectionFactory { endpoint, _, receive ->
                val isFunds = endpoint == funds
                val peer = if (isFunds) source.runtimeConfiguration else installed
                val connection =
                    object : SplitOrderDeliveryConnection {
                        var request: Long? = null
                        override val isClosed = false

                        override fun offer(bytes: ByteArray): Long {
                            val input = codec.decode(bytes)
                            assertEquals(SplitOrderDeliveryCommand.DescribePeer, input.command)
                            request = input.correlationId
                            return 1L
                        }

                        override fun poll(): Int {
                            val id = request ?: return 0
                            request = null
                            receive(
                                SplitOrderDeliveryReply(
                                    id,
                                    "DESCRIBED",
                                    if (isFunds) TradingServiceRole.FUNDS else TradingServiceRole.MATCHING,
                                    if (isFunds) peer.fundsLineage else peer.matchingLineage,
                                    peer.topologySha256,
                                    1,
                                    lifecycle = "RUNNING",
                                ),
                            )
                            return 1
                        }

                        override fun keepAlive() = true

                        override fun close() = Unit
                    }
                object : SplitOrderDeliveryConnectAttempt {
                    override fun poll() = connection

                    override fun close() = Unit
                }
            }
        return FundsOrderDeliveryAgent(source.runtimeConfiguration, source, funds, matching, connectionFactory = connections)
    }
}
