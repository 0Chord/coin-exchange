package com.exchange.core.api.trading.infrastructure.aeron.gateway

import com.exchange.core.api.market.application.model.MarketRegistry
import com.exchange.core.api.order.application.model.TradingAdmissionResult
import com.exchange.core.api.order.application.model.TradingOrderSubmission
import com.exchange.core.api.order.application.port.TradingOrderGateway
import com.exchange.core.api.trading.infrastructure.aeron.gateway.access.AeronGatewaySettings
import com.exchange.core.api.trading.infrastructure.aeron.runtime.TradingAeronRuntime
import com.exchange.core.api.trading.infrastructure.codec.AdmissionMessageException
import com.exchange.core.api.trading.infrastructure.codec.admission.AdmissionCommandCodec
import com.exchange.core.api.trading.infrastructure.codec.admission.AdmissionCommandPayload
import com.exchange.core.api.trading.infrastructure.codec.admission.AdmissionResultPayload
import io.aeron.Publication
import org.agrona.concurrent.SleepingMillisIdleStrategy
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** 연결은 한 스레드가 소유한다. HTTP 동시 요청은 bounded 대기와 최초 요청 키로 연결한다. */
class AeronOrderGateway(
    private val settings: AeronGatewaySettings,
    private val markets: MarketRegistry,
    private val metrics: GatewayMetrics = GatewayMetrics(),
    // 드레인 상한은 주입 시계로 검증한다. 요청 기한은 실제 단조 시계를 그대로 쓴다.
    private val pollNanoTime: () -> Long = System::nanoTime,
    private val openTransport: () -> GatewayOrderTransport = { AeronOrderTransport(settings) },
) : TradingOrderGateway,
    AutoCloseable {
    private data class RequestKey(
        val userId: String,
        val requestId: String,
    )

    private val logger = LoggerFactory.getLogger(AeronOrderGateway::class.java)

    // submit 간 예약과 드문 연결 교체만 직렬화한다. 전송·응답·기한 확인은 이 잠금을 잡지 않는다.
    private val lock = ReentrantLock()
    private val requests = ConcurrentHashMap<RequestKey, PendingAdmission>(settings.queueCapacity + settings.maxInFlight)
    private val queue = ConcurrentLinkedQueue<PendingAdmission>()
    private val queuedCount = AtomicInteger()

    // 큐에서 옮긴 순서와 모든 변경은 연결 소유 스레드만 관리한다.
    private val inFlight = linkedMapOf<RequestKey, PendingAdmission>()
    private val codec = AdmissionCommandCodec()
    private val ready = CountDownLatch(1)
    private val startupFailure = AtomicReference<Throwable?>()

    private val completions = AdmissionCompletions(settings, metrics)
    private var available = false

    @Volatile
    private var closing = false
    private val timeoutNs = TimeUnit.MILLISECONDS.toNanos(settings.resultTimeoutMs)
    private val worker: Thread

    init {
        Files.createDirectory(settings.runRoot)
        worker =
            Thread(::run, "aeron-order-gateway").apply {
                isDaemon = true
                start()
            }
        if (!ready.await(settings.startupTimeoutMs + 1_000, TimeUnit.MILLISECONDS)) {
            close()
            error("Aeron HTTP gateway 연결 준비 시간이 초과됐습니다")
        }
        startupFailure.get()?.let {
            close()
            throw IllegalStateException("Aeron HTTP gateway 연결을 준비하지 못했습니다", it)
        }
    }

    /** 같은 키와 같은 원문은 전송 전부터 응답을 공유한다. */
    override fun submit(submission: TradingOrderSubmission): CompletableFuture<TradingAdmissionResult> {
        val enteredAt = System.nanoTime()
        val key = key(submission)
        var acquiredAt = enteredAt
        var outcome = GatewayMetrics.Submission.NEW
        val result =
            lock.withLock {
                acquiredAt = System.nanoTime()
                requests[key]?.let { previous ->
                    return@withLock if (previous.submission == submission) {
                        outcome = GatewayMetrics.Submission.REUSED
                        previous.result
                    } else {
                        outcome = GatewayMetrics.Submission.CONFLICT
                        completed(TradingAdmissionResult.Rejected("REQUEST_IN_FLIGHT_CONTENT_CONFLICT"))
                    }
                }
                if (closing || !available) {
                    outcome = GatewayMetrics.Submission.UNAVAILABLE
                    return@withLock completed(TradingAdmissionResult.NotSubmitted("GATEWAY_UNAVAILABLE"))
                }
                if (queuedCount.get() >= settings.queueCapacity) {
                    outcome = GatewayMetrics.Submission.QUEUE_FULL
                    return@withLock completed(TradingAdmissionResult.NotSubmitted("QUEUE_FULL", overloaded = true))
                }
                val durations = if (metrics.observesRequests) LongArray(GatewayMetrics.Phase.entries.size) { -1L } else null
                durations?.set(GatewayMetrics.Phase.SUBMIT_LOCK.ordinal, acquiredAt - enteredAt)
                val pending = PendingAdmission(submission, System.nanoTime(), durations, metrics)
                requests[key] = pending
                queuedCount.incrementAndGet()
                metrics.adjustSizes(queued = 1, reservedKeys = 1)
                queue.add(pending)
                pending.result
            }
        metrics.duration(GatewayMetrics.Phase.SUBMIT_LOCK, acquiredAt - enteredAt)
        metrics.submission(outcome)
        return result
    }

    /** 응답 대기가 끝나도 전송한 주문은 남을 수 있다. 기존 세션을 닫기 전에는 요청 키를 재사용하지 않는다. */
    private fun run() {
        var transport: GatewayOrderTransport? = null
        val idle = TradingAeronRuntime.idleStrategy()
        try {
            transport = openTransport()
            lock.withLock { available = !closing }
            ready.countDown()
            while (!closing) {
                try {
                    val queuedAt = queue.peek()?.enqueuedAt
                    val inFlightAt = inFlight.values.firstOrNull()?.enqueuedAt
                    val oldestAt =
                        when {
                            queuedAt == null -> inFlightAt
                            inFlightAt == null -> queuedAt
                            else -> minOf(queuedAt, inFlightAt)
                        }
                    val expired = oldestAt?.let { System.nanoTime() - it >= timeoutNs } ?: false
                    if (expired) {
                        disconnect(TradingAdmissionResult.Unknown("ADMISSION_TIMEOUT", timedOut = true))
                        transport?.close()
                        transport = null
                        clearDisconnected()
                        if (closing) break
                        transport = reconnect() ?: break
                        lock.withLock { available = !closing }
                    }
                    val current = checkNotNull(transport)
                    var work = drainResponses(current)
                    work += sendQueued(current)
                    idle.idle(work)
                } catch (error: Exception) {
                    logger.warn("Aeron 주문 연결 오류로 대기 결과를 미확인 처리하고 연결을 교체합니다", error)
                    disconnect(TradingAdmissionResult.Unknown("CONNECTION_LOST"))
                    transport?.close()
                    transport = null
                    clearDisconnected()
                    if (closing) break
                    transport = reconnect() ?: break
                    lock.withLock { available = !closing }
                }
            }
        } catch (error: Throwable) {
            logger.error("Aeron HTTP gateway 연결 소유 스레드가 중단됐습니다", error)
            startupFailure.compareAndSet(null, error)
        } finally {
            lock.withLock {
                closing = true
                available = false
            }
            ready.countDown()
            disconnect(TradingAdmissionResult.Unknown("GATEWAY_CLOSED"))
            try {
                transport?.close()
            } finally {
                clearDisconnected()
                if (completions.stop()) metrics.close()
            }
        }
    }

    /** 최초 시작 실패와 달리 교체 연결 실패는 새 요청을 막은 채 종료 요청까지 재시도한다. */
    private fun reconnect(): GatewayOrderTransport? {
        val retryIdle = SleepingMillisIdleStrategy(100)
        while (!closing) {
            try {
                return openTransport()
            } catch (error: Exception) {
                logger.warn("Aeron 교체 연결을 열지 못해 신규 요청을 차단한 채 재시도합니다", error)
                retryIdle.idle()
            }
        }
        return null
    }

    /** poll 한 번의 제한보다 응답이 많아도 전송·기한 확인에 돌아올 기회를 남긴다. */
    private fun drainResponses(transport: GatewayOrderTransport): Int {
        val startedAt = pollNanoTime()
        var work = 0
        while (!closing) {
            val fragments = transport.poll(::receive)
            work += fragments
            if (fragments == 0 || work >= 64 || pollNanoTime() - startedAt >= 1_000_000) break
        }
        return work
    }

    /** 지속적인 유입 중에도 응답과 만료를 처리할 수 있도록 한 번에 보낼 수량을 제한한다. */
    private fun sendQueued(transport: GatewayOrderTransport): Int {
        var count = 0
        repeat(64) {
            var selectedNow = false
            if (closing || inFlight.size >= settings.maxInFlight) return count
            val next = queue.peek() ?: return count
            if (next.selectedAt == null) {
                next.selectedAt = System.nanoTime()
                selectedNow = true
            }
            if (selectedNow) next.recordDuration(GatewayMetrics.Phase.QUEUE, checkNotNull(next.selectedAt) - next.enqueuedAt)
            val bytes =
                next.bytes ?: try {
                    val encodeStartedAt = System.nanoTime()
                    try {
                        encode(next.submission).also { next.bytes = it }
                    } finally {
                        next.recordDuration(GatewayMetrics.Phase.ENCODE, System.nanoTime() - encodeStartedAt)
                    }
                } catch (_: AdmissionMessageException) {
                    next.startCompletion()
                    val selected = queue.poll()
                    check(selected === next)
                    val removed = requests.remove(key(next.submission), next)
                    check(removed)
                    metrics.adjustSizes(queued = -1, reservedKeys = -1)
                    queuedCount.decrementAndGet()
                    completions.complete(next, TradingAdmissionResult.InvalidInput("INVALID_COMMAND"))
                    count++
                    return@repeat
                }
            if (closing) return count
            if (next.firstOfferAt == null) next.firstOfferAt = System.nanoTime()
            val position =
                try {
                    transport.offer(bytes)
                } catch (error: Exception) {
                    metrics.offerException()
                    throw error
                }
            val offerReturnedAt = System.nanoTime()
            metrics.offer(position)
            if (position == Publication.BACK_PRESSURED || position == Publication.ADMIN_ACTION) return count
            check(position > 0) { "Aeron 주문을 제출할 수 없습니다" }
            next.offeredAt = offerReturnedAt
            next.recordDuration(GatewayMetrics.Phase.OFFER_WAIT, offerReturnedAt - checkNotNull(next.firstOfferAt))
            val offered = queue.poll()
            check(offered === next)
            next.offered = true
            inFlight[key(next.submission)] = next
            metrics.adjustSizes(queued = -1, inFlight = 1)
            queuedCount.decrementAndGet()
            count++
        }
        return count
    }

    /** 미등록 마켓도 재전송일 수 있다. 최초 요청인지 판단하는 노드까지 입력을 보존한다. */
    private fun encode(submission: TradingOrderSubmission): ByteArray {
        val context = markets[submission.order.marketId] ?: markets.all().first()
        return codec.encode(
            AdmissionCommandPayload(
                submission.requestId,
                submission.order,
                context.market,
                context.feePolicySnapshot,
                "HTTP-${UUID.randomUUID()}",
                Instant.now(),
            ),
        )
    }

    private fun receive(response: AdmissionResultPayload) {
        val key = RequestKey(response.userId, response.requestId)
        val pending = requests[key] ?: return
        check(
            pending.offered &&
                pending.submission.order.marketId.value == response.marketId &&
                pending.submission.order.orderId.value == response.orderId,
        ) { "Aeron 접수 응답이 전송한 주문과 다릅니다" }
        val validatedAt = System.nanoTime()
        pending.startCompletion()
        val sent = inFlight.remove(key)
        check(sent === pending)
        val removed = requests.remove(key, pending)
        check(removed)
        metrics.adjustSizes(inFlight = -1, reservedKeys = -1)
        pending.recordDuration(GatewayMetrics.Phase.RESPONSE_WAIT, validatedAt - checkNotNull(pending.offeredAt))
        val result =
            when (response) {
                is AdmissionResultPayload.Accepted -> TradingAdmissionResult.Accepted(response.sequence)
                is AdmissionResultPayload.Rejected -> TradingAdmissionResult.Rejected(response.reason.name, response.insufficientBalance)
            }
        completions.complete(pending, result)
    }

    private fun disconnect(result: TradingAdmissionResult.Unknown) {
        val pending =
            lock.withLock {
                available = false
                requests.values.toList()
            }
        pending.forEach { completions.complete(it, result) }
    }

    private fun clearDisconnected() {
        lock.withLock {
            requests.clear()
            queue.clear()
            inFlight.clear()
            queuedCount.set(0)
            metrics.sizes(0, 0, 0)
        }
    }

    override fun close() {
        lock.withLock {
            closing = true
            available = false
        }
        if (Thread.currentThread() !== worker && !completions.isCompleting()) {
            worker.join(settings.startupTimeoutMs + 2_000)
            check(!worker.isAlive) { "Aeron HTTP gateway 연결 소유 스레드가 종료되지 않았습니다" }
            completions.checkShutdown()
        }
    }

    private fun key(submission: TradingOrderSubmission): RequestKey = RequestKey(submission.order.userId.value, submission.requestId)

    private fun completed(result: TradingAdmissionResult): CompletableFuture<TradingAdmissionResult> =
        CompletableFuture.completedFuture(result)
}
