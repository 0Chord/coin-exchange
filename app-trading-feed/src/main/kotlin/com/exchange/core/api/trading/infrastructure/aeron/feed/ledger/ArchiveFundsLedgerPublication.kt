package com.exchange.core.api.trading.infrastructure.aeron.feed.ledger

import com.exchange.core.api.ledger.stream.application.model.LedgerPublicationEntry
import com.exchange.core.api.ledger.stream.application.model.LedgerPublicationFrame
import com.exchange.core.api.ledger.stream.application.model.LedgerPublicationPosition
import com.exchange.core.api.ledger.stream.application.model.PreencodedLedgerPublicationFrame
import com.exchange.core.api.ledger.stream.application.port.FundsLedgerPublisher
import com.exchange.core.api.ledger.stream.application.port.LedgerReplay
import com.exchange.core.api.trading.infrastructure.aeron.archive.SplitArchiveProjection
import com.exchange.core.api.trading.infrastructure.aeron.archive.SplitArchiveRead
import com.exchange.core.api.trading.infrastructure.aeron.archive.SplitArchiveSource
import com.exchange.core.api.trading.infrastructure.aeron.configuration.SplitTradingConfiguration
import com.exchange.core.api.trading.infrastructure.aeron.recording.RecordedApplicationFrame
import com.exchange.core.trading.funding.ledger.FundsLedgerBatch
import com.exchange.core.trading.request.topology.TradingServiceRole
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService

/** 자금 Archive를 재생해 확정 분개를 발행한다. 선행 읽기에는 이 작업 전용 단일 스레드 실행기를 사용한다. */
class ArchiveFundsLedgerPublication(
    private val source: SplitArchiveSource,
    configuration: SplitTradingConfiguration,
    private val publisher: FundsLedgerPublisher,
    private val prefetchExecutor: ExecutorService? = null,
    private val ledgerOnlyReplay: Boolean = false,
    private val maxTransactionSequences: Int = DEFAULT_TRANSACTION_SEQUENCES,
    private val preencoded: PreencodedArchiveLedger? = null,
    private val publishPreencoded: ((List<PreencodedLedgerPublicationFrame>) -> Unit)? = null,
    private val checkActive: () -> Unit = {},
) : LedgerReplay,
    AutoCloseable {
    private data class PublicationRead(
        val source: SplitArchiveRead,
        val frames: List<LedgerPublicationFrame>,
        val encodedFrames: List<PreencodedLedgerPublicationFrame>,
    )

    init {
        require(maxTransactionSequences in 1..8_192)
        require((preencoded == null) == (publishPreencoded == null))
    }

    private val projection =
        SplitArchiveProjection(TradingServiceRole.FUNDS, configuration, captureOrderQueryFacts = !ledgerOnlyReplay)
    private var usePreencoded = false
    private var started = false
    private var readPosition: Long? = null
    private var publishedPosition: LedgerPublicationPosition? = null
    private var prefetchedRead: CompletableFuture<PublicationRead>? = null

    override fun start(): LedgerPublicationPosition? {
        check(!started) { "원장 발행 작업은 새 인스턴스로 시작해야 합니다" }
        started = true
        val saved = publisher.resumePosition()
        if (saved != null) {
            preencoded?.disable()
            restoreThrough(saved)
        } else {
            usePreencoded = preencoded != null
        }
        publishedPosition = saved
        readPosition = saved?.logPosition ?: 0L
        return saved
    }

    fun publishThrough(throughPosition: Long): LedgerPublicationPosition? {
        require(throughPosition >= checkNotNull(readPosition))
        while (checkNotNull(readPosition) < throughPosition) {
            if (!publishNext(throughPosition)) break
        }
        return publishedPosition
    }

    override fun publishNext(): Boolean = publishNext(null)

    /** 읽기나 발행이 실패한 경우 이미 적용한 재생 상태를 재사용할 수 없다. */
    private fun publishNext(throughPosition: Long?): Boolean {
        val previousRead = checkNotNull(readPosition) { "확정 위치에서 원장 발행을 다시 시작해야 합니다" }
        require(throughPosition == null || throughPosition >= previousRead)
        check(throughPosition == null || prefetchedRead == null) { "Archive 선행 읽기 중에는 끝 위치를 변경할 수 없습니다" }
        readPosition = null
        checkActive()
        val prefetchAtFiniteHead = usePreencoded && preencoded?.prefetchAtFiniteHead == true
        val prefetched = prefetchedRead?.let { awaitRead(it) }
        prefetchedRead = null
        val page =
            if (prefetched == null || (prefetchAtFiniteHead && prefetched.source.position == previousRead)) {
                readOnArchiveThread { read(previousRead, throughPosition) }
            } else {
                prefetched
            }
        val position = page.source.position
        check(position >= previousRead && (throughPosition == null || position <= throughPosition))
        val finiteHeadBehindLeader = prefetchAtFiniteHead && position < page.source.livePosition
        if (prefetchExecutor != null && throughPosition == null && position > previousRead &&
            (!page.source.caughtUp || finiteHeadBehindLeader)
        ) {
            prefetchedRead = CompletableFuture.supplyAsync({ read(position, null) }, prefetchExecutor)
        }
        if (usePreencoded) {
            publishFrames(page.encodedFrames, checkNotNull(publishPreencoded))
        } else {
            publishFrames(page.frames, publisher::publish)
        }
        readPosition = position
        return position > previousRead
    }

    private fun applyLedger(frame: RecordedApplicationFrame): List<FundsLedgerBatch> =
        if (ledgerOnlyReplay) projection.applyLedger(frame) else projection.apply(frame).ledger

    private fun read(
        previousRead: Long,
        throughPosition: Long?,
    ): PublicationRead {
        val cache = if (usePreencoded) checkNotNull(preencoded) else null
        val frames = if (cache == null) ArrayList<LedgerPublicationFrame>() else null
        val encoded = if (cache == null) null else ArrayList<PreencodedLedgerPublicationFrame>()
        val limit = cache?.let { minOf(it.availableThrough(previousRead), throughPosition ?: Long.MAX_VALUE) } ?: throughPosition

        fun collect(input: RecordedApplicationFrame) {
            if (cache != null) {
                val frame = cache.frame(input)
                if (frame != null) checkNotNull(encoded).add(frame)
            } else {
                val batches = applyLedger(input)
                if (batches.isNotEmpty()) checkNotNull(frames).add(LedgerPublicationFrame(batches))
            }
        }

        val read =
            if (limit == null) {
                source.read(previousRead, ::collect)
            } else {
                source.readThrough(previousRead, limit, ::collect)
            }
        cache?.archiveRead(previousRead, read)
        return PublicationRead(read, frames.orEmpty(), encoded.orEmpty())
    }

    private fun <T> readOnArchiveThread(read: () -> T): T {
        val executor = prefetchExecutor ?: return read()
        return awaitRead(CompletableFuture.supplyAsync({ read() }, executor))
    }

    private fun <T> awaitRead(future: CompletableFuture<T>): T =
        try {
            future.get()
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            throw failure
        } catch (failure: ExecutionException) {
            throw failure.cause ?: failure
        }

    /** 단일 프레임이 묶음 한도를 넘어도 재개 위치가 프레임 중간을 가리키지 않도록 한 번에 보낸다. */
    private fun <T : LedgerPublicationEntry> publishFrames(
        frames: List<T>,
        send: (List<T>) -> Unit,
    ) {
        var previous = publishedPosition
        var pageStart = 0
        var pageEntries = 0
        var pageBytes = 0L
        for ((index, frame) in frames.withIndex()) {
            val previousLogPosition = previous?.logPosition ?: 0L
            val previousSequence = previous?.ledgerSequence ?: 0L
            check(frame.position.logPosition > previousLogPosition && frame.firstSequence - 1 == previousSequence) {
                "이전 발행 위치 다음에 이어지는 분개가 아닙니다. 이전=$previous, 현재=${frame.position}"
            }
            val frameEntries = frame.batchCount
            val frameBytes = frame.canonicalBytes
            val exceedsPage = pageEntries + frameEntries > maxTransactionSequences || pageBytes + frameBytes > MAX_PUBLICATION_BYTES
            if (pageEntries > 0 && exceedsPage) {
                publishPage(frames.subList(pageStart, index), send)
                pageStart = index
                pageEntries = 0
                pageBytes = 0L
            }
            pageEntries += frameEntries
            pageBytes += frameBytes
            previous = frame.position
        }
        if (pageEntries > 0) publishPage(frames.subList(pageStart, frames.size), send)
    }

    private fun <T : LedgerPublicationEntry> publishPage(
        frames: List<T>,
        send: (List<T>) -> Unit,
    ) {
        send(frames)
        publishedPosition = frames.last().position
    }

    private fun restoreThrough(saved: LedgerPublicationPosition) {
        var archivePosition = 0L
        var sequenceAtSavedPosition: Long? = null
        while (archivePosition < saved.logPosition) {
            checkActive()
            val read =
                readOnArchiveThread {
                    source.readThrough(archivePosition, saved.logPosition) { frame ->
                        val batches = applyLedger(frame)
                        if (frame.position == saved.logPosition) sequenceAtSavedPosition = batches.lastOrNull()?.sequence
                    }
                }
            check(read.position > archivePosition) {
                "저장된 발행 위치까지 Archive를 읽을 수 없습니다. 기대=${saved.logPosition}, 읽은 위치=$archivePosition"
            }
            archivePosition = read.position
        }
        check(archivePosition == saved.logPosition && sequenceAtSavedPosition == saved.ledgerSequence) {
            "저장된 발행 위치를 Archive에서 재현하지 못했습니다. 기대=$saved, 복원 위치=$archivePosition, 순번=$sequenceAtSavedPosition"
        }
    }

    /** 소유권을 잃으면 진행 중인 읽기의 종료를 확인한 후 연결을 닫는다. */
    override fun close() {
        started = true
        readPosition = null
        prefetchedRead = null
        try {
            prefetchExecutor?.shutdownNow()
            prefetchExecutor?.close()
        } finally {
            try {
                publisher.close()
            } finally {
                source.close()
            }
        }
    }

    companion object {
        // 커밋 왕복은 묶음마다 한 번이다. 바이트 한도와 Archive 프레임 경계는 함께 적용한다.
        const val DEFAULT_TRANSACTION_SEQUENCES = 4_096
        private const val MAX_PUBLICATION_BYTES = 4L * 1024 * 1024
    }
}
