package com.exchange.core.api.trading.infrastructure.aeron.gateway

import com.exchange.core.api.trading.infrastructure.aeron.gateway.access.AeronGatewaySettings
import com.exchange.core.api.trading.infrastructure.aeron.runtime.TradingAeronRuntime
import com.exchange.core.api.trading.infrastructure.codec.AdmissionMessageException
import com.exchange.core.api.trading.infrastructure.codec.admission.AdmissionResultCodec
import com.exchange.core.api.trading.infrastructure.codec.admission.AdmissionResultPayload
import io.aeron.cluster.client.AeronCluster
import io.aeron.driver.MediaDriver
import io.aeron.driver.ThreadingMode
import org.agrona.concurrent.UnsafeBuffer
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** 재연결은 새 session과 전용 Driver를 만든다. 이전 session의 응답을 새 대기에 섞지 않는다. */
internal class AeronOrderTransport(
    settings: AeronGatewaySettings,
) : GatewayOrderTransport {
    private val errors = AtomicReference<Throwable?>()
    private val codec = AdmissionResultCodec()
    private var receiver: ((AdmissionResultPayload) -> Unit)? = null
    private val driver =
        MediaDriver.launch(
            MediaDriver
                .Context()
                .aeronDirectoryName(settings.runRoot.resolve("driver-${UUID.randomUUID()}").toString())
                .dirDeleteOnStart(false)
                .dirDeleteOnShutdown(true)
                .socketRcvbufLength(TradingAeronRuntime.SOCKET_BUFFER_BYTES)
                .socketSndbufLength(TradingAeronRuntime.SOCKET_BUFFER_BYTES)
                .initialWindowLength(TradingAeronRuntime.RECEIVER_WINDOW_BYTES)
                .threadingMode(ThreadingMode.SHARED)
                .sharedIdleStrategy(TradingAeronRuntime.idleStrategy())
                .errorHandler { errors.compareAndSet(null, it) },
        )
    private val connection: AeronCluster =
        try {
            AeronCluster.connect(
                AeronCluster
                    .Context()
                    .aeronDirectoryName(driver.aeronDirectoryName())
                    .ingressChannel(TradingAeronRuntime.UDP_CHANNEL)
                    .ingressEndpoints(settings.ingressEndpoints)
                    .egressChannel("aeron:udp?endpoint=${settings.egressEndpoint}")
                    .messageTimeoutNs(TimeUnit.MILLISECONDS.toNanos(settings.startupTimeoutMs))
                    .errorHandler { errors.compareAndSet(null, it) }
                    .egressListener { _, _, buffer, offset, length, _ ->
                        if (length !in 8..4096) throw AdmissionMessageException("접수 응답 길이가 잘못됐습니다")
                        val bytes = ByteArray(length)
                        buffer.getBytes(offset, bytes)
                        receiver?.invoke(codec.decode(bytes))
                    },
            )
        } catch (error: Throwable) {
            driver.close()
            throw error
        }
    private var lastKeepAlive = System.nanoTime()

    override fun offer(bytes: ByteArray): Long {
        checkConnection()
        return connection.offer(UnsafeBuffer(bytes), 0, bytes.size)
    }

    override fun poll(receive: (AdmissionResultPayload) -> Unit): Int {
        checkConnection()
        receiver = receive
        val work = connection.pollEgress()
        val now = System.nanoTime()
        if (now - lastKeepAlive >= TimeUnit.MILLISECONDS.toNanos(500)) {
            connection.sendKeepAlive()
            lastKeepAlive = now
        }
        checkConnection()
        return work
    }

    private fun checkConnection() {
        check(errors.get() == null && !connection.isClosed) { "Aeron 주문 연결을 사용할 수 없습니다" }
    }

    override fun close() {
        try {
            connection.close()
        } finally {
            try {
                connection.context().close()
            } finally {
                driver.close()
            }
        }
    }
}
