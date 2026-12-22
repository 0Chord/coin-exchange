package com.exchange.core.api.trading.infrastructure.aeron.feed

import com.exchange.core.api.trading.application.model.feed.OrderQueryRecoveryFailure
import com.exchange.core.api.trading.application.model.feed.OrderQueryRecoveryStatus
import com.exchange.core.api.trading.application.model.feed.OrderQueryRecoveryVerdict
import com.exchange.core.api.trading.application.model.order.OrderQueryNamespace
import com.exchange.core.api.trading.application.port.OrderQueryFeedStore
import com.exchange.core.api.trading.application.port.OrderQueryInconsistentException
import com.exchange.core.api.trading.application.port.OrderQueryRecoveryListener
import com.exchange.core.api.trading.application.port.OrderQueryUnavailableException
import com.exchange.core.api.trading.application.port.OrderQueryWriteConflictException
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitOrderDeliveryEndpoint
import io.aeron.driver.MediaDriver
import io.aeron.driver.ThreadingMode
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.transaction.TransactionException
import java.nio.file.Files
import java.util.Comparator
import java.util.concurrent.atomic.AtomicBoolean

/** 한 WAS의 전용 작업이다. 엔진 스레드는 DB를 기다리지 않으며 조회 ACK는 커밋한 cursor만 보낸다. */
class OrderQueryFeedWorker(
    private val store: OrderQueryFeedStore,
    private val namespace: OrderQueryNamespace,
    private val consumerId: String,
    private val settings: LiveQuerySourceSettings,
    private val recoveryGate: OrderQueryRecoveryListener,
    private val matchingIngress: Map<String, String>,
) : AutoCloseable {
    private val running = AtomicBoolean(true)
    private val blockWriter = ProjectionBlockWriter(store, running)
    private val logger = LoggerFactory.getLogger(javaClass)
    private val thread: Thread

    val recoveryVerdict: OrderQueryRecoveryVerdict get() = recoveryGate.verdict

    init {
        require(consumerId.isNotBlank() && matchingIngress.keys.containsAll(namespace.markets))
        store.suspendProjection()
        thread =
            Thread({
                try {
                    run()
                } finally {
                    recoveryGate.close()
                }
            }, "order-query-feed").apply {
                isDaemon = true
                start()
            }
    }

    private fun run() {
        while (running.get()) {
            try {
                collectFromSources()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            } catch (failure: Exception) {
                val recoveryFailure =
                    when (failure) {
                        is DataAccessException, is OrderQueryUnavailableException, is TransactionException -> {
                            OrderQueryRecoveryFailure.DB_UNAVAILABLE
                        }

                        else -> {
                            OrderQueryRecoveryFailure.SOURCE_UNAVAILABLE
                        }
                    }
                recoveryGate.publish(OrderQueryRecoveryVerdict(OrderQueryRecoveryStatus.BLOCKED, recoveryFailure))
                val mustBlockProjection =
                    failure is IllegalArgumentException || failure is FeedSourceConflict ||
                        failure is OrderQueryInconsistentException || failure is OrderQueryWriteConflictException
                if (mustBlockProjection) {
                    logger.warn("주문 조회 반영 차단: {}", failure.message)
                    blockWriter.persist(failure.message ?: "query source conflict")
                    break
                }
                try {
                    store.suspendProjection()
                } catch (unavailable: Exception) {
                    failure.addSuppressed(unavailable)
                }
                if (!running.get()) break
                logger.warn("주문 조회 반영 재연결: {}", failure.message)
                try {
                    Thread.sleep(250)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }
    }

    private fun beginRecovery() {
        recoveryGate.publish(OrderQueryRecoveryVerdict(OrderQueryRecoveryStatus.RECOVERING))
    }

    private fun invalidateReady() {
        if (recoveryVerdict.status == OrderQueryRecoveryStatus.READY) beginRecovery()
    }

    private fun collectFromSources() {
        val parent = checkNotNull(settings.runRoot.parent)
        Files.createDirectories(parent)
        val directory = Files.createTempDirectory(parent, "order-query-")
        val cleanup =
            AutoCloseable {
                Files.walk(directory).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
            }
        cleanup.use {
            MediaDriver
                .launch(
                    MediaDriver
                        .Context()
                        .aeronDirectoryName(directory.resolve("driver").toString())
                        .dirDeleteOnShutdown(true)
                        .threadingMode(ThreadingMode.SHARED),
                ).use { driver -> collectFromDriver(driver.aeronDirectoryName()) }
        }
    }

    private fun collectFromDriver(driverDirectory: String) {
        val clients = FeedSourceClients { ingress -> openClient(driverDirectory, ingress) }
        clients.use {
            try {
                val session =
                    QueryFeedSession.open(
                        store = store,
                        namespace = namespace,
                        consumerId = consumerId,
                        matchingIngress = matchingIngress,
                        fundsIngress = settings.ingressEndpoints,
                        client = clients::forIngress,
                        recoveryGate = recoveryGate,
                        logger = logger,
                    )
                while (running.get()) {
                    val applied = session.collect()
                    clients.poll()
                    if (applied == 0) Thread.sleep(25)
                }
            } finally {
                invalidateReady()
            }
        }
    }

    private fun openClient(
        driverDirectory: String,
        ingress: String,
    ) = OrderQuerySourceClient(
        SplitOrderDeliveryEndpoint(
            driverDirectory = driverDirectory,
            ingressEndpoints = ingress,
            egressEndpoint = settings.egressEndpoint.substringBeforeLast(':') + ":0",
            clusterId = 0,
            inputContractVersion = 2,
        ),
        settings.resultTimeoutMs,
        onSessionChanged = ::invalidateReady,
    )

    override fun close() {
        running.set(false)
        recoveryGate.close()
        thread.interrupt()
        thread.join(settings.resultTimeoutMs + 1_500)
        check(!thread.isAlive) { "query feed shutdown timed out" }
    }
}
