package com.exchange.core.api.trading.infrastructure.aeron.cli

import com.exchange.core.api.trading.infrastructure.aeron.settings.DevelopmentFundingSettings
import com.exchange.core.api.trading.infrastructure.codec.AdmissionMessageException
import com.exchange.core.api.trading.infrastructure.codec.admission.AdmissionCommandCodec
import com.exchange.core.api.trading.infrastructure.codec.admission.AdmissionCommandPayload
import com.exchange.core.api.trading.infrastructure.codec.admission.AdmissionResultCodec
import com.exchange.core.api.trading.infrastructure.codec.admission.AdmissionResultPayload
import io.aeron.Publication
import io.aeron.cluster.client.AeronCluster
import io.aeron.exceptions.AeronException
import org.agrona.concurrent.SleepingMillisIdleStrategy
import org.agrona.concurrent.UnsafeBuffer
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** 한 번에 주문 요청 하나를 다룬다. 결과 대기 종료는 주문 취소가 아니다. */
internal class DevelopmentOrderClient(
    private val config: DevelopmentFundingSettings,
    private val acceptResponse: (AdmissionResultPayload) -> Boolean = { true },
) : AutoCloseable {
    private val commandCodec = AdmissionCommandCodec()
    private val resultCodec = AdmissionResultCodec()
    private val idle = SleepingMillisIdleStrategy(1)
    private val transportFailure = AtomicReference<Throwable?>()
    private var pending: AdmissionCommandPayload? = null
    private var received: AdmissionResultPayload? = null
    private var accepted = false
    private var lastKeepAlive = System.nanoTime()
    var diagnostic: String? = null
        private set
    internal val connection: AeronCluster =
        AeronCluster.connect(
            AeronCluster
                .Context()
                // conductor는 실패를 알리기만 한다. 결과 판단과 정리는 요청 스레드가 맡는다.
                .errorHandler { transportFailure.compareAndSet(null, it) }
                .aeronDirectoryName(config.driverDirectory)
                .ingressChannel("aeron:udp?term-length=64k")
                .ingressEndpoints(config.ingressEndpoints)
                .egressChannel(config.udp(7))
                .messageTimeoutNs(TimeUnit.MILLISECONDS.toNanos(config.startupTimeoutMs))
                .egressListener { _, _, buffer, offset, length, _ ->
                    val command = pending
                    if (command != null) {
                        try {
                            if (length !in 8..4096) throw AdmissionMessageException("결과 길이가 잘못됐습니다")
                            val bytes = ByteArray(length)
                            buffer.getBytes(offset, bytes)
                            val result = resultCodec.decode(bytes)
                            val matches =
                                result.userId == command.order.userId.value &&
                                    result.requestId == command.requestId &&
                                    result.marketId == command.order.marketId.value &&
                                    result.orderId == command.order.orderId.value
                            if (matches) {
                                if (acceptResponse(result)) received = result
                            } else {
                                diagnostic = "대기 중인 주문 원본과 다른 응답입니다"
                            }
                        } catch (error: AdmissionMessageException) {
                            diagnostic = "응답 복원 실패: ${error.message}"
                        }
                    }
                },
        )

    /** 양수 반환은 전송 수용이다. 이 메서드가 끝나도 결과를 수신한 것은 아니다. */
    fun send(
        command: AdmissionCommandPayload,
        onAcceptedFrame: ((ByteArray, Long) -> Unit)? = null,
    ): Boolean {
        check(pending == null) { "기존 요청의 결과 대기를 먼저 끝내세요" }
        val bytes = commandCodec.encode(command)
        pending = command
        received = null
        accepted = false
        diagnostic = null
        val buffer = UnsafeBuffer(bytes)
        val startNs = System.nanoTime()
        val timeoutNs = TimeUnit.MILLISECONDS.toNanos(config.resultTimeoutMs)
        var attempts = 0
        while (attempts++ < config.maxReplyAttempts && System.nanoTime() - startNs < timeoutNs) {
            if (transportFailure.get() != null) {
                diagnostic = "연결 오류가 기록된 채널입니다"
                return false
            }
            val position = connection.offer(buffer, 0, bytes.size)
            if (position > 0) {
                accepted = true
                onAcceptedFrame?.invoke(bytes.copyOf(), position)
                return true
            }
            if (position != Publication.BACK_PRESSURED && position != Publication.ADMIN_ACTION) {
                diagnostic =
                    when (position) {
                        Publication.NOT_CONNECTED -> "연결 문제: NOT_CONNECTED, 전송 수용을 확인하지 못했습니다"
                        Publication.CLOSED -> "연결 문제: CLOSED, 닫힌 전송 채널입니다"
                        Publication.MAX_POSITION_EXCEEDED -> "전송 채널 종단 오류: MAX_POSITION_EXCEEDED, 같은 publication을 재시도하지 않습니다"
                        else -> "지원하지 않는 전송 반환값: $position"
                    }
                return false
            }
            poll()
            idle.idle()
        }
        diagnostic = "전송 재시도 상한에 도달했습니다"
        return false
    }

    fun awaitResult(): OrderRequestOutcome {
        check(pending != null) { "보낸 주문 요청이 없습니다" }
        try {
            if (!accepted) return unconfirmed()
            val startNs = System.nanoTime()
            val timeoutNs = TimeUnit.MILLISECONDS.toNanos(config.resultTimeoutMs)
            while (System.nanoTime() - startNs < timeoutNs) {
                received?.let { return OrderRequestOutcome.Confirmed(it) }
                if (transportFailure.get() != null || connection.isClosed) break
                poll()
                received?.let { return OrderRequestOutcome.Confirmed(it) }
                idle.idle()
            }
            return received?.let { OrderRequestOutcome.Confirmed(it) } ?: unconfirmed()
        } catch (error: AeronException) {
            return received?.let { OrderRequestOutcome.Confirmed(it) } ?: unconfirmed(error)
        } finally {
            pending = null
        }
    }

    fun request(
        command: AdmissionCommandPayload,
        onTransportAccepted: () -> Unit = {},
    ): OrderRequestOutcome =
        try {
            if (send(command)) onTransportAccepted()
            awaitResult()
        } catch (error: AeronException) {
            pending = null
            unconfirmed(error)
        }

    /** 요청 사이에도 연결 소유 스레드에서 호출해 egress와 keepalive를 처리한다. */
    fun pollConnection() {
        check(pending == null) { "보낸 주문의 결과를 먼저 기다리세요" }
        check(transportFailure.get() == null && !connection.isClosed) { "연결이 종료됐습니다" }
        poll()
    }

    private fun unconfirmed(error: Throwable? = transportFailure.get()): OrderRequestOutcome.Unconfirmed {
        val reason =
            if (error != null) {
                "연결 문제로 결과 미확인: ${error.javaClass.simpleName}: ${error.message}"
            } else {
                diagnostic ?: "결과 미확인"
            }
        return OrderRequestOutcome.Unconfirmed("$reason. 같은 사용자·요청 ID와 주문 원본으로 다시 확인하세요", accepted)
    }

    private fun poll() {
        connection.pollEgress()
        val now = System.nanoTime()
        if (now - lastKeepAlive >= TimeUnit.MILLISECONDS.toNanos(config.keepAliveMs)) {
            connection.sendKeepAlive()
            lastKeepAlive = now
        }
    }

    override fun close() {
        try {
            connection.close()
        } finally {
            connection.context().close()
        }
    }
}
