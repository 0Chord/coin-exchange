package com.exchange.core.api.trading.infrastructure.aeron.gateway.bounded

import com.exchange.core.api.order.application.model.BoundedTradingCancellation
import com.exchange.core.api.order.application.model.BoundedTradingOrderSubmission
import com.exchange.core.api.order.application.model.BoundedTradingResult
import com.exchange.core.api.order.application.port.BoundedTradingOrderGateway
import com.exchange.core.api.trading.infrastructure.aeron.gateway.access.AeronGatewaySettings
import com.exchange.core.api.trading.infrastructure.aeron.gateway.access.BoundedGatewayConnectionLost
import com.exchange.core.api.trading.infrastructure.aeron.gateway.access.BoundedGatewayTransport
import com.exchange.core.api.trading.infrastructure.aeron.gateway.access.GatewayStartup
import com.exchange.core.api.trading.infrastructure.aeron.gateway.access.GatewayTransportReleaseFailure
import com.exchange.core.api.trading.infrastructure.aeron.gateway.access.HttpOrderRecoveryGate
import com.exchange.core.api.trading.infrastructure.aeron.runtime.TradingAeronRuntime
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingCodec
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingCommand
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingReply
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCommand
import com.exchange.core.api.trading.infrastructure.recovery.gate.RecoveryDurabilityGate
import com.exchange.core.common.Amount
import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.order.OrderType
import com.exchange.core.order.TimeInForce
import com.exchange.core.trading.request.CancelIntent
import com.exchange.core.trading.request.OrderIntent
import com.exchange.core.trading.request.RequestToken
import com.exchange.core.trading.request.topology.ClusterLineage
import org.agrona.concurrent.SleepingMillisIdleStrategy
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

class BoundedAeronGateway(
    private val settings: AeronGatewaySettings,
    protectedLineage: ClusterLineage? = null,
    private val durabilityGate: RecoveryDurabilityGate? = null,
    commandEncoder: (Long, BoundedTradingCommand) -> ByteArray = BoundedTradingCodec()::encode,
    private val cancelEncoder: ((Long, SplitOrderDeliveryCommand.Cancel) -> ByteArray)? = null,
    recoveryGate: HttpOrderRecoveryGate? = null,
    private val openTransport: (BoundedGatewayReplies) -> BoundedGatewayTransport = { receive ->
        BoundedAeronTransport(
            settings.runRoot,
            settings.ingressEndpoints,
            settings.egressEndpoint,
            settings.startupTimeoutMs,
            keepAliveMs = 500,
            onResponse = receive,
        )
    },
) : AutoCloseable,
    BoundedTradingOrderGateway {
    private val startup = GatewayStartup()
    private val logger = LoggerFactory.getLogger(BoundedAeronGateway::class.java)
    private val completions = GatewayCompletions(settings, logger)
    private val session = GatewaySession(settings, recoveryGate, completions, logger)
    private val replies = GatewayReplyHandler(session, completions, protectedLineage, durabilityGate)
    private val sender = GatewaySender(session, settings, completions, recoveryGate, commandEncoder, cancelEncoder)
    private val drain = TradingDrainMonitor(session, settings, completions, commandEncoder)
    private val worker: Thread
    private var transportFailure: GatewayTransportReleaseFailure? = null
    val protectionProfile: String get() = if (durabilityGate == null) "LOCAL_QUORUM" else "REMOTE_RECOVERY"

    init {
        require(
            (protectedLineage == null) == (durabilityGate == null),
        ) { "protected gateway requires lineage and a real durability gate together" }
        Files.createDirectory(settings.runRoot)
        worker =
            Thread(::run, "bounded-aeron-gateway").apply {
                isDaemon = true
                start()
            }
        startup.await(
            this,
            settings.startupTimeoutMs,
            timeoutMessage = "bounded gateway startup timed out",
            failureMessage = "bounded gateway unavailable",
        )
    }

    override fun submit(submission: BoundedTradingOrderSubmission): CompletableFuture<BoundedTradingResult> =
        submit(
            BoundedTradingCommand.Admit(
                RequestToken(UserId(submission.userId), submission.channel, submission.epoch, submission.sequence),
                OrderIntent(
                    MarketId(submission.marketId),
                    submission.expectedConfigurationVersion,
                    submission.side,
                    submission.orderType,
                    submission.timeInForce,
                    submission.price?.let(::Price),
                    submission.quantity?.let(::Quantity),
                    submission.quoteBudget?.let(::Amount),
                    submission.expiresAtEpochMillis,
                    submission.expectedMarketRevision,
                    submission.expectedMemberRevision,
                ),
                allowLimitIoc = submission.orderType == OrderType.LIMIT && submission.timeInForce == TimeInForce.IOC,
                allowLimitFok = submission.orderType == OrderType.LIMIT && submission.timeInForce == TimeInForce.FOK,
            ),
        ).handle(::applicationResult)

    override fun cancel(cancellation: BoundedTradingCancellation): CompletableFuture<BoundedTradingResult> {
        val token = RequestToken(UserId(cancellation.userId), cancellation.channel, cancellation.epoch, cancellation.sequence)
        val intent = CancelIntent(MarketId(cancellation.marketId), OrderId(cancellation.orderId), cancellation.expectedConfigurationVersion)
        if (cancelEncoder == null) {
            return CompletableFuture.completedFuture(
                BoundedTradingResult("UNSUPPORTED_COMMAND", reason = "UNSUPPORTED_COMMAND", protection = protectionProfile),
            )
        }
        val command = SplitOrderDeliveryCommand.Cancel(token, intent)
        return session.enqueue(PendingGatewayCall.Cancellation(command, requestDeadline())).handle { reply, failure ->
            if (failure != null) return@handle failedResult(failure)
            val response = checkNotNull(reply)
            val receipt = response.cancellation
            BoundedTradingResult(
                code = response.code,
                reason = if (receipt == null) response.code else receipt.reason,
                appliedLogPosition = response.appliedLogPosition,
                protection = protectionProfile,
                cancellationCode = receipt?.code?.name,
                cancelId = receipt?.cancelId,
            )
        }
    }

    override fun acknowledge(
        userId: String,
        channel: Int,
        epoch: Long,
        through: Long,
    ): CompletableFuture<BoundedTradingResult> =
        submit(BoundedTradingCommand.Acknowledge(UserId(userId), channel, epoch, through)).handle(::applicationResult)

    override fun rotate(
        userId: String,
        channel: Int,
        expectedEpoch: Long,
    ): CompletableFuture<BoundedTradingResult> =
        submit(BoundedTradingCommand.Rotate(UserId(userId), channel, expectedEpoch)).handle(::applicationResult)

    private fun applicationResult(
        reply: BoundedTradingReply?,
        failure: Throwable?,
    ): BoundedTradingResult {
        if (failure != null) return failedResult(failure)
        val value = checkNotNull(reply)
        if (value.code == "MARKET_PREPARING") {
            return BoundedTradingResult(
                code = "NOT_SUBMITTED",
                reason = value.code,
                protection = protectionProfile,
                failureCode = value.code,
            )
        }
        val receipt = value.admission
        return BoundedTradingResult(
            code = value.code,
            admissionCode = receipt?.code?.name,
            orderId = receipt?.orderId?.value,
            admissionSequence = receipt?.admissionSequence,
            marketAdmissionSequence = receipt?.marketAdmissionSequence,
            policyVersion = receipt?.stamp?.policyVersion,
            marketRevision = receipt?.stamp?.marketRevision,
            memberRevision = receipt?.stamp?.memberRevision,
            policyConfigurationVersion = receipt?.stamp?.configurationVersion,
            reason =
                receipt?.reason?.name ?: value.code.takeIf {
                    receipt == null && value.code !in setOf("ACKNOWLEDGED", "ISSUED", "ALREADY_ISSUED")
                },
            epoch = value.epoch,
            retiredThrough = value.retiredThrough,
            appliedLogPosition = value.appliedLogPosition,
            protection = protectionProfile,
        )
    }

    private fun failedResult(failure: Throwable): BoundedTradingResult {
        val cause = if (failure is CompletionException) failure.cause else failure
        val gatewayError = cause as? BoundedGatewayException
        val possiblySubmitted = gatewayError?.possiblySubmitted == true
        val failureCode = gatewayError?.code ?: "GATEWAY_UNAVAILABLE"
        return BoundedTradingResult(
            code = if (possiblySubmitted) "OUTCOME_UNKNOWN" else "NOT_SUBMITTED",
            reason = failureCode,
            protection = protectionProfile,
            failureCode = failureCode,
            possiblySubmitted = possiblySubmitted,
        )
    }

    fun submit(command: BoundedTradingCommand): CompletableFuture<BoundedTradingReply> {
        require(
            command is BoundedTradingCommand.Admit || command is BoundedTradingCommand.Acknowledge ||
                command is BoundedTradingCommand.Rotate,
        ) {
            "HTTP gateway does not expose cluster initialization, execution or quarantine controls"
        }
        return session.enqueue(PendingGatewayCall.Control(command, requestDeadline()))
    }

    private fun requestDeadline(): Long = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(settings.resultTimeoutMs)

    private fun run() {
        var client: BoundedGatewayTransport? = null
        val listeners = replies.listeners
        try {
            client = openTransport(listeners)
            session.acceptRequests(client)
            startup.signal()
            while (!session.closing) {
                val connected = checkNotNull(client)
                try {
                    runConnected(connected)
                    break
                } catch (error: BoundedGatewayConnectionLost) {
                    session.loseConnection()
                    client = null
                    if (!releaseTransport(connected, error)) break
                    if (session.closing) break
                    logger.warn("Aeron 자금 연결이 끊어져 새 세션을 엽니다", error)
                    client = reconnect(listeners) ?: break
                    session.acceptRequests(client)
                    if (!session.closing) logger.info("Aeron 자금 세션을 다시 연결했습니다")
                }
            }
        } catch (error: Throwable) {
            if (startup.pending) {
                startup.recordFailure(error)
            } else {
                if (error is GatewayTransportReleaseFailure) transportFailure = error
                logger.error("Aeron 자금 연결 작업이 중단됐습니다", error)
            }
        } finally {
            try {
                session.stopAccepting()
                startup.signal()
                session.failTransportRequests()
                replies.failOutstandingProtection()
            } finally {
                try {
                    if (client != null) releaseTransport(client)
                } finally {
                    completions.close()
                }
            }
        }
    }

    private fun releaseTransport(
        client: BoundedGatewayTransport,
        lost: BoundedGatewayConnectionLost? = null,
    ): Boolean =
        try {
            client.close()
            true
        } catch (cleanup: Throwable) {
            if (lost != null && cleanup !== lost) lost.addSuppressed(cleanup)
            val failure = GatewayTransportReleaseFailure(lost ?: cleanup)
            transportFailure = failure
            logger.error(failure.message, failure)
            false
        }

    private fun reconnect(replies: BoundedGatewayReplies): BoundedGatewayTransport? {
        val wait = SleepingMillisIdleStrategy(100)
        while (!session.closing) {
            try {
                return openTransport(replies)
            } catch (error: BoundedGatewayConnectionLost) {
                logger.debug("Aeron 자금 연결을 열 수 없어 접수를 차단한 채 재시도합니다", error)
                wait.idle()
            }
        }
        return null
    }

    private fun runConnected(client: BoundedGatewayTransport) {
        val idle = TradingAeronRuntime.idleStrategy()
        while (!session.closing) {
            var work = client.poll()
            session.observeFundsTerm(client)
            val now = System.nanoTime()
            val stopping = session.shutdown
            if (stopping != null && !drain.checkShutdownConnection(stopping, client, now)) break
            work += session.expireRequests(now)
            work += sender.offerQueued(client, stopping)
            if (!session.closing && stopping != null) work += drain.advanceShutdown(stopping, client)
            idle.idle(work)
        }
    }

    fun beginShutdown(): CompletableFuture<TradingDrainOutcome> = session.beginShutdown()

    fun awaitShutdown() {
        val result = session.beginShutdown()
        if (Thread.currentThread() === worker || completions.inCallback) return
        val stopping = checkNotNull(session.shutdown)
        try {
            result.get(maxOf(0L, stopping.deadline - System.nanoTime()), TimeUnit.NANOSECONDS)
        } catch (_: TimeoutException) {
            session.finishShutdown(stopping, TradingDrainOutcome.TIMED_OUT)
        } catch (_: InterruptedException) {
            session.finishShutdown(stopping, TradingDrainOutcome.UNCONFIRMED)
            Thread.currentThread().interrupt()
        }
    }

    override fun close() {
        session.closeUnlessDraining()
        if (Thread.currentThread() !== worker && !completions.inCallback) {
            if (session.shutdown != null) awaitShutdown()
            worker.join(settings.startupTimeoutMs + settings.resultTimeoutMs + 2_000)
            check(!worker.isAlive) { "bounded gateway did not stop" }
            try {
                completions.checkClosed()
            } catch (error: IllegalStateException) {
                transportFailure?.let(error::addSuppressed)
                throw error
            }
            transportFailure?.let { throw it }
        }
    }
}
