package com.exchange.core.api.trading.infrastructure.aeron.feed

import com.exchange.core.api.trading.application.model.OrderQueryCode
import com.exchange.core.api.trading.application.model.market.PublicOrderBook
import com.exchange.core.api.trading.application.model.market.PublicOrderBookQueryResult
import com.exchange.core.api.trading.infrastructure.aeron.archive.SplitArchiveContinuityException
import com.exchange.core.api.trading.infrastructure.aeron.archive.SplitArchiveProjection
import com.exchange.core.api.trading.infrastructure.aeron.archive.SplitArchiveSource
import com.exchange.core.api.trading.infrastructure.aeron.configuration.SplitTradingConfiguration
import com.exchange.core.api.trading.infrastructure.aeron.recording.RecordedApplicationFrame
import com.exchange.core.trading.request.topology.TradingServiceRole
import org.slf4j.LoggerFactory
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** 재생과 잔량 계산을 한 스레드에서 끝내고 완성된 호가만 공개한다. */
class PublicOrderBookWorker(
    private val configuration: SplitTradingConfiguration,
    private val newSource: () -> SplitArchiveSource,
    private val nanoTime: () -> Long = System::nanoTime,
) : AutoCloseable {
    private data class Publication(
        val books: Map<String, PublicOrderBookQueryResult>,
        val caughtUpAt: Long? = null,
    )

    private data class PublishedBoundary(
        val position: Long,
        val applicationPosition: Long,
        val sequences: Map<String, Long>,
        val fingerprint: ByteArray,
    )

    private class ArchivePrefix {
        private val digest = MessageDigest.getInstance("SHA-256")
        private val header = ByteBuffer.allocate(4 * Long.SIZE_BYTES + Int.SIZE_BYTES)
        private val fingerprint = ByteArray(digest.digestLength)

        var applicationPosition = 0L
            private set

        /** 복구 시에는 최종 위치와 그 이전 입력의 일치 여부를 함께 검증한다. */
        fun include(frame: RecordedApplicationFrame) {
            header.clear()
            header.putLong(frame.position)
            header.putLong(frame.leadershipTermId)
            header.putLong(frame.clusterSessionId)
            header.putLong(frame.timestamp)
            header.putInt(frame.bytes.size)
            digest.update(fingerprint)
            digest.update(header.array())
            digest.update(frame.bytes)
            digest.digest(fingerprint, 0, fingerprint.size)
            applicationPosition = frame.position
        }

        fun boundary(
            position: Long,
            sequences: Map<String, Long>,
        ): PublishedBoundary =
            PublishedBoundary(
                position = position,
                applicationPosition = applicationPosition,
                sequences = sequences,
                fingerprint = fingerprint.copyOf(),
            )

        fun reached(
            boundary: PublishedBoundary,
            sequences: Map<String, Long>,
        ): Boolean {
            if (applicationPosition < boundary.applicationPosition) return false
            require(
                applicationPosition == boundary.applicationPosition && sequences == boundary.sequences &&
                    fingerprint.contentEquals(boundary.fingerprint),
            ) { "다시 재생한 Archive가 공개했던 호가의 경계와 다릅니다" }
            return true
        }
    }

    private val streams =
        configuration.matchingConfiguration.markets.associate { context ->
            val id = context.market.marketId
            id.value to configuration.matchingConfiguration.resultStream(id)
        }
    val markets: Set<String> get() = streams.keys
    private val logger = LoggerFactory.getLogger(javaClass)
    private val thread = Thread(::run, "public-order-book").apply { isDaemon = true }

    @Volatile
    private var closed = false

    @Volatile
    private var published = unavailable(OrderQueryCode.QUERY_NOT_READY)

    fun start() = thread.start()

    fun read(market: String = markets.single()): PublicOrderBookQueryResult {
        if (closed) return PublicOrderBookQueryResult(OrderQueryCode.QUERY_NOT_READY)
        val current = published
        val caughtUpAt = current.caughtUpAt
        if (caughtUpAt != null && nanoTime() - caughtUpAt >= MAX_AGE_NS) {
            return PublicOrderBookQueryResult(OrderQueryCode.QUERY_UNAVAILABLE)
        }
        return current.books.getValue(market)
    }

    private fun unavailable(code: OrderQueryCode): Publication =
        Publication(streams.keys.associateWith { PublicOrderBookQueryResult(code) })

    /** 페이지 도중에 재생이 실패하면 읽기 위치와 두 개의 가변 상태를 함께 초기화한다. */
    private fun run() {
        var source: SplitArchiveSource? = null
        var replay = SplitArchiveProjection(TradingServiceRole.MATCHING, configuration)
        var books = streams.mapValues { (_, stream) -> PublicOrderBook(stream) }
        var position = 0L
        var prefix = ArchivePrefix()
        var lastPublished: PublishedBoundary? = null
        var recoveryBoundary: PublishedBoundary? = null
        var caughtUpAt: Long? = null
        try {
            while (!closed) {
                var replayStarted = false
                val delay =
                    try {
                        val reader = source ?: newSource().also { source = it }
                        val previousPosition = position
                        val page =
                            reader.read(previousPosition) { frame ->
                                replayStarted = true
                                for (result in replay.apply(frame).matching) books.getValue(result.stream.marketId.value).apply(result)
                                prefix.include(frame)
                                val boundary = recoveryBoundary
                                if (boundary != null && prefix.reached(boundary, books.mapValues { it.value.appliedThrough })) {
                                    recoveryBoundary = null
                                }
                            }
                        require(page.position >= previousPosition) { "호가 Archive 위치가 이전보다 작습니다" }
                        position = page.position
                        val minimumPosition = lastPublished?.position ?: 0L
                        val restored = recoveryBoundary == null && position >= minimumPosition
                        if (page.caughtUp && !restored) {
                            if (position != previousPosition) {
                                logger.warn("다시 재생한 공개 호가 Archive 위치가 짧습니다: {} < {}", position, minimumPosition)
                            }
                            caughtUpAt = null
                            published = unavailable(OrderQueryCode.QUERY_INCONSISTENT)
                        }
                        if (page.caughtUp && restored && replay.isReady &&
                            replay.activeConfigurationVersion == configuration.topology.fundsManifest.configurationVersion
                        ) {
                            caughtUpAt = nanoTime()
                        }
                        val verifiedAt = caughtUpAt
                        if (verifiedAt != null) {
                            if (lastPublished?.position != position) {
                                lastPublished = prefix.boundary(position, books.mapValues { it.value.appliedThrough })
                            }
                            publish(books, verifiedAt)
                        }
                        if (page.caughtUp || position == previousPosition) POLL_DELAY_MS else 0L
                    } catch (failure: InterruptedException) {
                        throw failure
                    } catch (failure: Exception) {
                        if (closed) break
                        val code =
                            when (failure) {
                                is IllegalArgumentException, is ArithmeticException, is SplitArchiveContinuityException -> {
                                    OrderQueryCode.QUERY_INCONSISTENT
                                }

                                else -> {
                                    OrderQueryCode.QUERY_UNAVAILABLE
                                }
                            }
                        if (published.books.values.any { it.code != code }) {
                            logger.warn("공개 호가 원본을 다시 확인합니다: markets={}", markets, failure)
                        }
                        published = unavailable(code)
                        caughtUpAt = null
                        if (replayStarted) {
                            closeSource(source)
                            source = null
                            replay = SplitArchiveProjection(TradingServiceRole.MATCHING, configuration)
                            books = streams.mapValues { (_, stream) -> PublicOrderBook(stream) }
                            position = 0
                            prefix = ArchivePrefix()
                            recoveryBoundary = lastPublished
                        }
                        RETRY_DELAY_MS
                    }
                if (delay > 0) Thread.sleep(delay)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            closeSource(source)
        }
    }

    private fun publish(
        books: Map<String, PublicOrderBook>,
        caughtUpAt: Long,
    ) {
        val previous = published.books
        val next =
            books.mapValues { (market, book) ->
                val prior = previous.getValue(market)
                if (prior.asOfMatchingResultSequence == book.appliedThrough) {
                    prior
                } else {
                    val snapshot = book.snapshot()
                    PublicOrderBookQueryResult(
                        code = OrderQueryCode.ORDER_BOOK_FOUND,
                        marketId = market,
                        asOfMatchingResultSequence = snapshot.asOfMatchingResultSequence,
                        bids = snapshot.bids,
                        asks = snapshot.asks,
                    )
                }
            }
        published = Publication(next, caughtUpAt)
    }

    private fun closeSource(source: SplitArchiveSource?) {
        if (source == null) return
        runCatching(source::close).onFailure { logger.warn("공개 호가 Archive를 닫지 못했습니다", it) }
    }

    override fun close() {
        closed = true
        thread.interrupt()
        try {
            thread.join(5_000)
            check(!thread.isAlive) { "공개 호가 작업을 종료하지 못했습니다" }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private companion object {
        const val POLL_DELAY_MS = 20L
        const val RETRY_DELAY_MS = 250L
        val MAX_AGE_NS = TimeUnit.SECONDS.toNanos(1)
    }
}
