package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.trading.infrastructure.codec.BoundedTradingCommand
import com.exchange.core.api.trading.infrastructure.codec.SplitOrderDeliveryCodec
import com.exchange.core.api.trading.infrastructure.codec.SplitOrderDeliveryCommand
import com.exchange.core.api.trading.infrastructure.codec.SplitOrderDeliveryReply
import io.aeron.Publication
import io.aeron.cluster.client.AeronCluster
import org.agrona.concurrent.UnsafeBuffer
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Driver는 노드가 소유한다. 이 연결이 별도의 Driver나 기록 경로를 만들지 않는다. */
internal data class SplitOrderDeliveryEndpoint(
    val driverDirectory: String,
    val ingressEndpoints: String,
    val egressEndpoint: String,
    val clusterId: Int,
    val inputContractVersion: Int = 1,
) {
    init {
        require(driverDirectory.isNotBlank() && ingressEndpoints.isNotBlank() && egressEndpoint.isNotBlank())
        require(clusterId >= 0 && inputContractVersion in 1..2)
    }
}

internal interface SplitOrderDeliveryConnection : AutoCloseable {
    val isClosed: Boolean

    /** 실제 Aeron 연결일 때만 현재 전송 핸들을 조회한다. */
    val aeronCluster: AeronCluster? get() = null

    fun offer(bytes: ByteArray): Long

    fun poll(): Int

    fun keepAlive(): Boolean
}

internal interface SplitOrderDeliveryConnectAttempt : AutoCloseable {
    /** 첫 poll 전 연결 설정을 확인할 수 있는 실제 Aeron context다. */
    val aeronContext: AeronCluster.Context? get() = null

    fun poll(): SplitOrderDeliveryConnection?
}

/** 실제 연결과 장애를 관측하는 시험 연결은 같은 생명주기 계약을 사용한다. */
internal fun interface SplitOrderDeliveryConnectionFactory {
    fun begin(
        endpoint: SplitOrderDeliveryEndpoint,
        timeoutNs: Long,
        onReply: (SplitOrderDeliveryReply) -> Unit,
    ): SplitOrderDeliveryConnectAttempt
}

internal object AeronSplitOrderDeliveryConnectionFactory : SplitOrderDeliveryConnectionFactory {
    override fun begin(
        endpoint: SplitOrderDeliveryEndpoint,
        timeoutNs: Long,
        onReply: (SplitOrderDeliveryReply) -> Unit,
    ): SplitOrderDeliveryConnectAttempt {
        val failure = AtomicReference<Throwable?>()
        val codec = SplitOrderDeliveryCodec(endpoint.inputContractVersion)
        val context =
            AeronCluster
                .Context()
                .aeronDirectoryName(endpoint.driverDirectory)
                // 주문 메시지는 최대 32 KiB다. 정산 클라이언트와 달리 16 MiB term이 필요하지 않다.
                .ingressChannel(TradingAeronRuntime.UDP_CHANNEL)
                .ingressEndpoints(endpoint.ingressEndpoints)
                .egressChannel("aeron:udp?endpoint=${endpoint.egressEndpoint}")
                .messageTimeoutNs(timeoutNs)
                .errorHandler { failure.compareAndSet(null, it) }
                // AeronCluster.pollEgress가 단편을 조립한 뒤 이 listener를 호출한다.
                .egressListener { _, _, buffer, offset, length, _ ->
                    require(length in SplitOrderDeliveryCodec.HEADER_BYTES..SplitOrderDeliveryCodec.MAX_MESSAGE_BYTES) {
                        "invalid split reply length"
                    }
                    val bytes = ByteArray(length)
                    buffer.getBytes(offset, bytes)
                    codec.decodeReplies(bytes).forEach(onReply)
                }
        val attempt =
            try {
                AeronCluster.asyncConnect(context)
            } catch (error: Throwable) {
                context.close()
                throw error
            }
        return object : SplitOrderDeliveryConnectAttempt {
            override val aeronContext: AeronCluster.Context get() = context

            override fun poll(): SplitOrderDeliveryConnection? {
                failure.get()?.let { throw IllegalStateException("split connection failed", it) }
                val cluster = attempt.poll() ?: return null
                // session header를 포함한 정상 최대 frame이 실제 publication에 들어가야 한다.
                try {
                    require(
                        cluster.ingressPublication().maxMessageLength() >=
                            SplitOrderDeliveryCodec.MAX_MESSAGE_BYTES + AeronCluster.SESSION_HEADER_LENGTH,
                    ) {
                        "split ingress maximum message length is too small"
                    }
                } catch (error: Throwable) {
                    cluster.close()
                    throw error
                }
                return object : SplitOrderDeliveryConnection {
                    override val isClosed: Boolean get() = cluster.isClosed
                    override val aeronCluster: AeronCluster get() = cluster

                    override fun offer(bytes: ByteArray): Long {
                        require(bytes.size <= SplitOrderDeliveryCodec.MAX_MESSAGE_BYTES)
                        return cluster.offer(UnsafeBuffer(bytes), 0, bytes.size)
                    }

                    override fun poll(): Int {
                        failure.get()?.let { throw IllegalStateException("split transport failed", it) }
                        return cluster.pollEgress()
                    }

                    override fun keepAlive(): Boolean = cluster.sendKeepAlive()

                    override fun close() = cluster.close()
                }
            }

            override fun close() = attempt.close()
        }
    }
}

internal class SplitOrderDeliveryUnconfirmedException(
    val transportAccepted: Boolean,
) : IllegalStateException("split request result is unconfirmed; retain the same business identity")

/** 개발 제어용 단일 소유자 client. relay는 이 동기 요청 대신 비동기 factory를 사용한다. */
internal class SplitOrderDeliveryClient(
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

    internal fun offerMeasured(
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
