package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.trading.application.port.FundsLedgerPublisher
import com.exchange.core.api.trading.application.port.LedgerPublicationFrame
import com.exchange.core.api.trading.application.port.LedgerPublicationPosition
import com.exchange.core.trading.TradingServiceRole

/** 자금 Archive를 재생해 확정 분개를 발행자에게 전달한다. */
internal class ArchiveFundsLedgerPublication(
    private val source: SplitArchiveSource,
    configuration: SplitTradingConfiguration,
    private val publisher: FundsLedgerPublisher,
    private val checkActive: () -> Unit = {},
) : AutoCloseable {
    private val projection = SplitArchiveProjection(TradingServiceRole.FUNDS, configuration)
    private var started = false
    private var readPosition: Long? = null
    private var publishedPosition: LedgerPublicationPosition? = null

    fun start(): LedgerPublicationPosition? {
        check(!started) { "원장 발행 작업은 새 인스턴스로 시작해야 합니다" }
        started = true
        val saved = publisher.resumePosition()
        if (saved != null) restoreThrough(saved)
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

    fun publishNext(throughPosition: Long? = null): Boolean {
        val previousRead = checkNotNull(readPosition) { "확정 위치에서 원장 발행을 다시 시작해야 합니다" }
        require(throughPosition == null || throughPosition >= previousRead)
        checkActive()
        // 읽기나 발행이 실패하면 이미 적용한 재생 상태를 재사용할 수 없다.
        readPosition = null
        val frames = ArrayList<LedgerPublicationFrame>()

        fun collect(input: RecordedApplicationFrame) {
            val batches = projection.apply(input).ledger
            if (batches.isNotEmpty()) frames.add(LedgerPublicationFrame(batches))
        }

        val read =
            if (throughPosition == null) {
                source.read(previousRead, ::collect)
            } else {
                source.readThrough(previousRead, throughPosition, ::collect)
            }
        check(read.position >= previousRead && (throughPosition == null || read.position <= throughPosition))
        for (frame in frames) {
            val previousLogPosition = publishedPosition?.logPosition ?: 0L
            val previousSequence = publishedPosition?.ledgerSequence ?: 0L
            check(frame.position.logPosition > previousLogPosition && frame.batches.first().sequence - 1 == previousSequence) {
                "이전 발행 위치 다음에 이어지는 분개가 아닙니다. 이전=$publishedPosition, 현재=${frame.position}"
            }
            publisher.publish(frame)
            publishedPosition = frame.position
        }
        readPosition = read.position
        return read.position > previousRead
    }

    private fun restoreThrough(saved: LedgerPublicationPosition) {
        var archivePosition = 0L
        var sequenceAtSavedPosition: Long? = null
        while (archivePosition < saved.logPosition) {
            checkActive()
            val read =
                source.readThrough(archivePosition, saved.logPosition) { frame ->
                    val batches = projection.apply(frame).ledger
                    if (frame.position == saved.logPosition) sequenceAtSavedPosition = batches.lastOrNull()?.sequence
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

    override fun close() {
        started = true
        readPosition = null
        try {
            publisher.close()
        } finally {
            source.close()
        }
    }
}
