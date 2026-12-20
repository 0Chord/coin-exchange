package com.exchange.core.api.trading.infrastructure.aeron.cli

import com.exchange.core.api.trading.infrastructure.aeron.settings.DevelopmentFundingSettings
import com.exchange.core.api.trading.infrastructure.codec.AdmissionMessageException
import com.exchange.core.api.trading.infrastructure.codec.admission.DevelopmentBalanceCommandCodec
import com.exchange.core.api.trading.infrastructure.codec.admission.DevelopmentBalanceCommandPayload
import com.exchange.core.api.trading.infrastructure.codec.admission.DevelopmentBalanceResultCodec
import com.exchange.core.api.trading.infrastructure.codec.admission.DevelopmentBalanceResultPayload
import io.aeron.Publication
import io.aeron.cluster.client.AeronCluster
import io.aeron.exceptions.AeronException
import org.agrona.concurrent.SleepingMillisIdleStrategy
import org.agrona.concurrent.UnsafeBuffer
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** 한 번에 준비 요청 하나를 다룬다. 결과 대기 종료는 자금 취소가 아니다. */
internal class DevelopmentFundingClient(
    private val config: DevelopmentFundingSettings,
    private val acceptResponse: (DevelopmentBalanceResultPayload) -> Boolean = { true },
) : AutoCloseable {
    private val commandCodec = DevelopmentBalanceCommandCodec()
    private val resultCodec = DevelopmentBalanceResultCodec()
    private val idle = SleepingMillisIdleStrategy(1)
    private val transportFailure = AtomicReference<Throwable?>()
    private var pending: DevelopmentBalanceCommandPayload? = null
    private var received: DevelopmentBalanceResultPayload? = null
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
                                when (result) {
                                    is DevelopmentBalanceResultPayload.Prepared -> {
                                        result.result.opening == command.opening && (
                                            result.result.alreadyPrepared ||
                                                (
                                                    result.result.ledgerTransactionId == command.ledgerTransactionId &&
                                                        result.result.occurredAt == command.occurredAt
                                                )
                                        )
                                    }

                                    is DevelopmentBalanceResultPayload.Rejected -> {
                                        result.opening == command.opening
                                    }
                                }
                            if (matches) {
                                if (acceptResponse(result)) received = result
                            } else {
                                diagnostic = "대기 중인 준비 원본과 다른 응답입니다"
                            }
                        } catch (error: AdmissionMessageException) {
                            diagnostic = "응답 복원 실패: ${error.message}"
                        }
                    }
                },
        )

    /** 양수 반환은 전송 수용이다. 이 메서드가 끝나도 결과를 수신한 것은 아니다. */
    fun send(
        command: DevelopmentBalanceCommandPayload,
        onAcceptedFrame: ((ByteArray, Long) -> Unit)? = null,
    ): Boolean {
        check(pending == null) { "기존 요청의 결과 대기를 먼저 끝내세요" }
        val bytes = commandCodec.encode(command)
        pending = command
        received = null
        accepted = false
        diagnostic = null
        val buffer = UnsafeBuffer(bytes)
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(config.resultTimeoutMs)
        var attempts = 0
        while (attempts++ < config.maxReplyAttempts && System.nanoTime() < deadline) {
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

    fun awaitResult(): FundingRequestOutcome {
        check(pending != null) { "보낸 준비 요청이 없습니다" }
        try {
            if (!accepted) return unconfirmed()
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(config.resultTimeoutMs)
            while (System.nanoTime() < deadline) {
                received?.let { return FundingRequestOutcome.Confirmed(it) }
                if (transportFailure.get() != null || connection.isClosed) break
                poll()
                received?.let { return FundingRequestOutcome.Confirmed(it) }
                idle.idle()
            }
            return received?.let { FundingRequestOutcome.Confirmed(it) } ?: unconfirmed()
        } catch (error: AeronException) {
            return received?.let { FundingRequestOutcome.Confirmed(it) } ?: unconfirmed(error)
        } finally {
            pending = null
        }
    }

    fun request(
        command: DevelopmentBalanceCommandPayload,
        onTransportAccepted: () -> Unit = {},
    ): FundingRequestOutcome =
        try {
            if (send(command)) onTransportAccepted()
            awaitResult()
        } catch (error: AeronException) {
            pending = null
            unconfirmed(error)
        }

    private fun unconfirmed(error: Throwable? = transportFailure.get()): FundingRequestOutcome.Unconfirmed {
        val reason =
            if (error != null) {
                "연결 문제로 결과 미확인: ${error.javaClass.simpleName}: ${error.message}"
            } else {
                diagnostic ?: "결과 미확인"
            }
        return FundingRequestOutcome.Unconfirmed("$reason. 같은 준비 ID와 원본으로 다시 확인하세요", accepted)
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
