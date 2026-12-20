package com.exchange.core.api.trading.infrastructure.aeron.transport

import com.exchange.core.api.trading.infrastructure.aeron.runtime.TradingAeronRuntime
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingCommand
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCommand
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryReply
import io.aeron.Publication
import io.aeron.cluster.client.AeronCluster
import java.util.concurrent.TimeUnit

/** 개발 제어용 단일 소유자 client. relay는 이 동기 요청 대신 비동기 factory를 사용한다. */
class SplitOrderDeliveryClient(
    endpoint: SplitOrderDeliveryEndpoint,
    private val timeoutMs: Long = 3_000,
    private val onReply: (SplitOrderDeliveryReply) -> Unit = {},
    factory: SplitOrderDeliveryConnectionFactory = AeronSplitOrderDeliveryConnectionFactory,
) : AutoCloseable {
    private val codec = SplitOrderDeliveryCodec(endpoint.inputContractVersion)
    private val sharedAdmissionCodec =
        if (endpoint.inputContractVersion == 2) SplitOrderDeliveryCodec(2, sharedAdmissionRequests = true) else null
    private val connection: SplitOrderDeliveryConnection
    private var expected: Long? = null
    private var response: SplitOrderDeliveryReply? = null
    private var nextCorrelation = 1L
    private var lastKeepAlive = System.nanoTime()

    init {
        require(timeoutMs in 1..60_000)
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        val attempt =
            factory.begin(endpoint, TimeUnit.MILLISECONDS.toNanos(timeoutMs)) { reply ->
                if (reply.correlationId == expected) response = reply
                onReply(reply)
            }
        var connected: SplitOrderDeliveryConnection? = null
        var primaryFailure: Throwable? = null
        try {
            val idle = TradingAeronRuntime.idleStrategy()
            while (System.nanoTime() - deadline < 0 && !Thread.currentThread().isInterrupted) {
                connected = attempt.poll()
                if (connected != null) break
                idle.idle()
            }
            connection = checkNotNull(connected) { "split connection attempt timed out" }
        } catch (error: Throwable) {
            primaryFailure = error
            throw error
        } finally {
            try {
                attempt.close()
            } catch (cleanup: Throwable) {
                try {
                    connected?.close()
                } catch (closingClient: Throwable) {
                    if (cleanup !== closingClient) cleanup.addSuppressed(closingClient)
                }
                val original = primaryFailure
                if (original == null) throw cleanup
                if (original !== cleanup) original.addSuppressed(cleanup)
            }
        }
    }

    fun offer(
        correlationId: Long,
        command: SplitOrderDeliveryCommand,
    ): Long = connection.offer(codec.encode(correlationId, command))

    fun offerMeasured(
        correlationId: Long,
        command: SplitOrderDeliveryCommand,
        countAcceptedBytes: ((Int) -> Unit)?,
    ): Long {
        if (countAcceptedBytes == null) return offer(correlationId, command)
        val bytes = codec.encode(correlationId, command)
        return connection.offer(bytes).also { if (it > 0) countAcceptedBytes(bytes.size) }
    }

    /** 명시한 공통 접수만 한 단편에 넣는다. null은 기존 단건 전송으로 돌아가라는 뜻이다. */
    fun offerSharedAdmissionBatch(
        firstCorrelation: Long,
        commands: List<SplitOrderDeliveryCommand>,
        batchAcceptedReplies: Boolean = false,
        includeSettlementProgress: Boolean = false,
        allowLimitIocBatch: Boolean = false,
        allowCompactGtc64: Boolean = false,
        countAcceptedBytes: ((Int) -> Unit)? = null,
    ): Long? {
        val batchingCodec = sharedAdmissionCodec ?: return null
        val first = commands.firstOrNull() as? SplitOrderDeliveryCommand.Control
        val admission = first?.command as? BoundedTradingCommand.Admit
        if (admission?.allowLimitIoc == true && !allowLimitIocBatch) return null
        val publication = connection.aeronCluster?.ingressPublication() ?: return null
        val maximumPayload =
            minOf(
                SplitOrderDeliveryCodec.MAX_SHARED_ADMISSION_BYTES,
                publication.maxPayloadLength() - AeronCluster.SESSION_HEADER_LENGTH,
            )
        if (maximumPayload <= 0) return null
        val bytes =
            batchingCodec.encodeSharedAdmissionBatch(
                firstCorrelation,
                commands,
                maximumPayload,
                batchAcceptedReplies,
                includeSettlementProgress,
                allowCompactGtc64,
            ) ?: return null
        return connection.offer(bytes).also { if (it > 0) countAcceptedBytes?.invoke(bytes.size) }
    }

    fun poll(): Int {
        val work = connection.poll()
        val now = System.nanoTime()
        if (now - lastKeepAlive >= TimeUnit.MILLISECONDS.toNanos(500)) {
            connection.keepAlive()
            lastKeepAlive = now
        }
        return work
    }

    fun request(command: SplitOrderDeliveryCommand): SplitOrderDeliveryReply {
        check(expected == null) { "finish the previous split request first" }
        val correlation = nextCorrelation.also { nextCorrelation = Math.addExact(it, 1) }
        val bytes = codec.encode(correlation, command)
        expected = correlation
        response = null
        var accepted = false
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        val idle = TradingAeronRuntime.idleStrategy()
        try {
            while (System.nanoTime() - deadline < 0 && !connection.isClosed && !Thread.currentThread().isInterrupted) {
                if (!accepted) {
                    val result = connection.offer(bytes)
                    if (result > 0) {
                        accepted = true
                    } else if (result == Publication.CLOSED || result == Publication.MAX_POSITION_EXCEEDED) {
                        break
                    }
                }
                idle.idle(poll())
                response?.let { return it }
            }
            throw SplitOrderDeliveryUnconfirmedException(accepted)
        } finally {
            expected = null
            response = null
        }
    }

    override fun close() = connection.close()
}
