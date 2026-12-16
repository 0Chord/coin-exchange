package com.exchange.core.api.trading.infrastructure.aeron.gateway.bounded

import com.exchange.core.api.trading.infrastructure.aeron.gateway.access.BoundedGatewayTransport
import com.exchange.core.api.trading.infrastructure.aeron.runtime.TradingAeronRuntime
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingCodec
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingReply
import io.aeron.cluster.client.AeronCluster
import io.aeron.driver.MediaDriver
import io.aeron.driver.ThreadingMode
import org.agrona.concurrent.UnsafeBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** 드라이버와 연결을 함께 소유한다. 응답을 전달하는 스레드가 송신과 폴링도 맡는다. */
class BoundedAeronTransport(
    runRoot: Path,
    ingressEndpoints: String,
    egressEndpoint: String,
    startupTimeoutMs: Long,
    private val keepAliveMs: Long,
    private val onResponse: (BoundedTradingReply) -> Unit,
) : BoundedGatewayTransport {
    private val codec = BoundedTradingCodec()
    private val directory = Files.createTempDirectory(runRoot, "bounded-client-")
    private val failure = AtomicReference<Throwable?>()
    private val driver =
        MediaDriver.launch(
            MediaDriver
                .Context()
                .aeronDirectoryName(directory.resolve("driver").toString())
                .dirDeleteOnStart(false)
                .dirDeleteOnShutdown(false)
                .threadingMode(ThreadingMode.SHARED)
                .sharedIdleStrategy(TradingAeronRuntime.idleStrategy())
                .errorHandler { failure.compareAndSet(null, it) },
        )
    private var lastKeepAlive = System.nanoTime()
    private val connection: AeronCluster

    init {
        try {
            connection =
                connectInitialBoundedCluster(
                    TimeUnit.MILLISECONDS.toNanos(startupTimeoutMs),
                    contextFactory = {
                        AeronCluster
                            .Context()
                            .aeronDirectoryName(driver.aeronDirectoryName())
                            .ingressChannel("aeron:udp?term-length=${TradingAeronRuntime.TERM_LENGTH_BYTES}")
                            .ingressEndpoints(ingressEndpoints)
                            .egressChannel("aeron:udp?endpoint=$egressEndpoint")
                            .messageTimeoutNs(TimeUnit.MILLISECONDS.toNanos(startupTimeoutMs))
                            .errorHandler { failure.compareAndSet(null, it) }
                            .egressListener { _, _, buffer, offset, length, _ ->
                                require(length in 9..BoundedTradingCodec.MAX_MESSAGE_BYTES) { "invalid bounded response length" }
                                val response = codec.decodeResponse(ByteArray(length).also { buffer.getBytes(offset, it) })
                                onResponse(response)
                            }
                    },
                    failure = { failure.get() },
                )
        } catch (error: Throwable) {
            try {
                driver.close()
                Files.walk(directory).use { it.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
            } catch (cleanup: Throwable) {
                if (cleanup !== error) error.addSuppressed(cleanup)
            }
            throw error
        }
    }

    val isConnected: Boolean get() = !connection.isClosed && failure.get() == null

    override fun offer(bytes: ByteArray): Long = connection.offer(UnsafeBuffer(bytes), 0, bytes.size)

    override fun poll(): Int {
        failure.get()?.let { throw IllegalStateException("bounded transport failed", it) }
        val work = connection.pollEgress()
        val now = System.nanoTime()
        if (now - lastKeepAlive >= TimeUnit.MILLISECONDS.toNanos(keepAliveMs)) {
            connection.sendKeepAlive()
            lastKeepAlive = now
        }
        return work
    }

    override fun close() {
        try {
            connection.close()
        } finally {
            driver.close()
            Files.walk(directory).use { it.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
        }
    }
}
