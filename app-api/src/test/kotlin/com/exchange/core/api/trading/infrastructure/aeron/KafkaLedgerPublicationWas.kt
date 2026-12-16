package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.ExchangeCoreApplication
import com.exchange.core.api.ledger.stream.infrastructure.kafka.KafkaFundsLedgerPublicationWorker
import com.exchange.core.api.ledger.stream.infrastructure.kafka.KafkaLedgerProducerFactory
import com.exchange.core.api.ledger.stream.infrastructure.kafka.KafkaLedgerPublicationProducerFactory
import com.exchange.core.api.trading.infrastructure.codec.ledger.FundsLedgerBatchCodec
import com.exchange.core.support.OrderQueryTestDatabase
import org.apache.kafka.clients.producer.Producer
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.clients.producer.RecordMetadata
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertEquals

internal class KafkaLedgerPublicationWas(
    database: OrderQueryTestDatabase,
    private val directory: Path,
    nodeFiles: List<Path>,
    fundsIngress: String,
    private val firstEgressPort: Int,
    brokers: String,
    ledgerTopic: String,
    positionTopic: String,
) {
    private val shared =
        database.properties +
            mapOf(
                "exchange.order-query.supported-markets" to "BTC-USDT",
                "exchange.order-query.source" to "archive",
                "exchange.order-query.archive-node-configs" to nodeFiles.joinToString(","),
                "exchange.order-query.consumer-id" to "ledger-was-test",
                "exchange.ledger-publication.bootstrap-servers" to brokers,
                "exchange.ledger-publication.ledger-topic" to ledgerTopic,
                "exchange.ledger-publication.position-topic" to positionTopic,
                "exchange.ledger-publication.new-topics" to "true",
                "TRADING_GATEWAY_INGRESS_ENDPOINTS" to fundsIngress,
                "server.port" to "0",
                "server.address" to "127.0.0.1",
                "server.tomcat.threads.max" to "8",
                "server.tomcat.threads.min-spare" to "2",
                "spring.main.banner-mode" to "off",
                "logging.level.root" to "ERROR",
                "logging.level.${KafkaFundsLedgerPublicationWorker::class.java.name}" to "INFO",
            )

    fun start(
        instance: Int,
        factory: KafkaLedgerProducerFactory,
    ): ServletWebServerApplicationContext {
        val settings =
            shared +
                mapOf(
                    "TRADING_GATEWAY_RUN_ROOT" to directory.resolve("gateway-$instance").toString(),
                    "TRADING_GATEWAY_EGRESS_ENDPOINT" to "127.0.0.1:${firstEgressPort + instance}",
                )
        val args = settings.map { (key, value) -> "--$key=$value" }.toTypedArray()
        return SpringApplicationBuilder(ExchangeCoreApplication::class.java)
            .initializers({ context -> context.beanFactory.registerSingleton("observeLedgerProducer", factory) })
            .run(*args) as ServletWebServerApplicationContext
    }
}

internal fun HttpClient.postLedgerOrder(
    was: ServletWebServerApplicationContext,
    path: String,
    body: String,
) {
    val port = checkNotNull(was.webServer).port
    val uri = URI.create("http://127.0.0.1:$port/api/trading/v3/markets/BTC-USDT/orders$path")
    val request =
        HttpRequest
            .newBuilder(uri)
            .timeout(Duration.ofSeconds(15))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
    val response = send(request, HttpResponse.BodyHandlers.ofString())
    assertEquals(202, response.statusCode(), response.body())
}

enum class LedgerCommitPause { BEFORE_COMMIT, AFTER_COMMIT }

/** 실제 producer에 위임하고 6번을 보내던 발행 스레드 하나만 멈춘다. 두 WAS에서 같은 관찰 방법을 사용한다. */
internal class LedgerPublicationPause(
    private val ledgerTopic: String,
    private val timing: LedgerCommitPause,
) {
    val commits = ConcurrentLinkedQueue<Pair<Int, Long>>()
    val settlementCommit = CompletableFuture<Int>()
    val pausedOwner = CompletableFuture<Int>()
    val resumed = CompletableFuture<Throwable?>()
    val oldProducerClosed = CompletableFuture<Unit>()
    val subsequentCommit = CompletableFuture<Int>()
    private val pauseTaken = AtomicBoolean(false)
    private val allowedToReturn = CompletableFuture<Unit>()

    fun factory(instance: Int) =
        KafkaLedgerProducerFactory { brokers, transactionalId ->
            observe(instance, KafkaLedgerPublicationProducerFactory.open(brokers, transactionalId))
        }

    fun resume() {
        allowedToReturn.complete(Unit)
    }

    private fun observe(
        instance: Int,
        delegate: Producer<String, ByteArray>,
    ): Producer<String, ByteArray> =
        object : Producer<String, ByteArray> by delegate {
            private val sequences = mutableListOf<Long>()
            private var pausedHere = false

            override fun send(record: ProducerRecord<String, ByteArray>): Future<RecordMetadata> {
                if (record.topic() == ledgerTopic) sequences.add(FundsLedgerBatchCodec.decode(record.value()).sequence)
                return delegate.send(record)
            }

            override fun commitTransaction() {
                if (6L !in sequences || !pauseTaken.compareAndSet(false, true)) {
                    commitAndRecord()
                    return
                }
                pausedHere = true
                // 전송 중인 분개와 체크포인트가 실제 브로커에 도착한 뒤 커밋 경계를 선택한다.
                delegate.flush()
                if (timing == LedgerCommitPause.AFTER_COMMIT) commitAndRecord()
                pausedOwner.complete(instance)
                allowedToReturn.get(2, TimeUnit.MINUTES)
                try {
                    if (timing == LedgerCommitPause.BEFORE_COMMIT) commitAndRecord()
                    resumed.complete(null)
                } catch (failure: Throwable) {
                    resumed.complete(failure)
                    throw failure
                }
            }

            private fun commitAndRecord() {
                delegate.commitTransaction()
                for (sequence in sequences) {
                    commits.add(instance to sequence)
                    if (sequence == 5L) settlementCommit.complete(instance)
                    if (sequence == 7L) subsequentCommit.complete(instance)
                }
                sequences.clear()
            }

            override fun close(timeout: Duration) {
                try {
                    delegate.close(timeout)
                } finally {
                    if (pausedHere) oldProducerClosed.complete(Unit)
                }
            }
        }
}
