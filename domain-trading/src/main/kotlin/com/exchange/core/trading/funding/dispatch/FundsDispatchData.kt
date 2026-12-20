package com.exchange.core.trading.funding.dispatch

import com.exchange.core.common.MarketId
import com.exchange.core.order.OrderAdmissionInput
import com.exchange.core.trading.history.checkpoint.LiveOrderView
import com.exchange.core.trading.history.checkpoint.TradingLiveOrderSnapshot
import com.exchange.core.trading.history.checkpoint.TradingMarketProgressSnapshot
import com.exchange.core.trading.protocol.dispatch.DispatchAdmission
import com.exchange.core.trading.protocol.dispatch.FundsDispatchAck
import com.exchange.core.trading.protocol.dispatch.FundsDispatchAckStatus
import com.exchange.core.trading.protocol.dispatch.FundsDispatchCharge
import com.exchange.core.trading.protocol.dispatch.FundsDispatchConfiguration
import com.exchange.core.trading.protocol.dispatch.FundsDispatchRead
import com.exchange.core.trading.protocol.dispatch.FundsDispatchReadStatus
import com.exchange.core.trading.protocol.dispatch.FundsDispatchSnapshot
import com.exchange.core.trading.protocol.dispatch.FundsDispatchStream
import com.exchange.core.trading.protocol.dispatch.FundsDispatchStreamSnapshot
import com.exchange.core.trading.protocol.dispatch.FundsMatchingAppliedAck
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.request.topology.TradingMarketContext

/** 자금 소유자만 전달 상태를 쓰고, 직접 조회는 소유자가 공개한 순번 범위만 읽는다. */
internal class FundsDispatchData(
    private val configuration: FundsDispatchConfiguration,
    private val directDispatchReads: Boolean = false,
) {
    private data class PublishedDispatch(
        val progress: DispatchProgress,
        val matchingAppliedThrough: Long,
        val issued: Long,
    )

    private val directStream =
        if (directDispatchReads) {
            val market = configuration.manifest.markets.singleOrNull()
            market?.let { configuration.stream(it.market.marketId) }
        } else {
            null
        }
    private val ringCapacity =
        directStream?.let {
            val limits = configuration.limits
            val local = limits.marketLimits.getValue(it.marketId)
            minOf(
                limits.maxDispatchEntries.toLong(),
                local.maxDispatchEntries.toLong(),
                limits.maxDispatchBytes / FundsDispatchCharge.MIN_DISPATCH_BYTES,
                local.maxDispatchBytes / FundsDispatchCharge.MIN_DISPATCH_BYTES,
            ).toInt()
        } ?: 0
    private val markets = newDispatchProgress(configuration, ringCapacity)

    @Volatile
    private var publishedDispatch: PublishedDispatch? = null

    private var dispatchEntries = 0
    private var dispatchBytes = 0L
    private var activeOrders = 0
    private var activeBytes = 0L

    fun canAdmit(order: OrderAdmissionInput): Boolean = admission(order) != null

    fun admission(
        order: OrderAdmissionInput,
        context: TradingMarketContext? = null,
    ): DispatchAdmission? {
        val progress = markets[order.marketId] ?: return null
        val admission = DispatchAdmission(order, context ?: configuration.context(order.marketId))
        return if (hasAdmissionCapacity(order.marketId, progress, admission.dispatchBytes, admission.activeBytes)) admission else null
    }

    private fun hasAdmissionCapacity(
        marketId: MarketId,
        progress: DispatchProgress,
        dispatchCharge: Long,
        activeCharge: Long,
    ): Boolean {
        val limits = configuration.limits
        val local = limits.marketLimits.getValue(marketId)
        return dispatchEntries < limits.maxDispatchEntries && progress.outstandingCount < local.maxDispatchEntries &&
            activeOrders < limits.maxActiveOrders && progress.activeOrders < local.maxActiveOrders &&
            dispatchCharge <= limits.maxDispatchBytes - dispatchBytes &&
            dispatchCharge <= local.maxDispatchBytes - progress.dispatchBytes &&
            activeCharge <= limits.maxActiveBytes - activeBytes && activeCharge <= local.maxActiveBytes - progress.activeBytes
    }

    /** 모든 할당/검사는 금융 쓰기 전에 끝낸다. 실제 반영은 record가 같은 mutation에서 한다. */
    fun prepare(
        live: LiveOrderView,
        admission: DispatchAdmission? = null,
    ): FundsOrderDispatch {
        val marketId = live.order.marketId
        val context = live.appliedContext ?: configuration.context(marketId)
        require(configuration.context(marketId).accepts(context))
        live.requireInitialReservation(context, configuration.manifest.lineage)
        val progress = markets.getValue(marketId)
        val checked = admission ?: DispatchAdmission(live.order, context)
        require(checked.order === live.order && checked.context == context) { "dispatch charge origin differs" }
        require(hasAdmissionCapacity(marketId, progress, checked.dispatchBytes, checked.activeBytes)) { "dispatch capacity exceeded" }
        val next = Math.addExact(progress.issued, 1L)
        if (configuration.inputContractVersion == 1) {
            require(live.marketAdmissionSequence == next) { "dispatch and market admission sequence differ" }
        }
        return FundsOrderDispatch(
            configuration.stream(marketId),
            next,
            live.admissionSequence,
            live.marketAdmissionSequence,
            checked,
            live.reservation,
            configuration.inputContractVersion,
        )
    }

    fun record(
        prepared: FundsOrderDispatch,
        admission: DispatchAdmission? = null,
    ) {
        val progress = markets.getValue(prepared.order.marketId)
        check(configuration.matches(prepared.stream) && configuration.context(prepared.order.marketId).accepts(prepared.context))
        check(prepared.dispatchSequence == Math.addExact(progress.issued, 1L))
        check(!prepared.isCancellation && prepared.formatVersion == configuration.inputContractVersion)
        if (configuration.inputContractVersion == 1) check(prepared.marketAdmissionSequence == prepared.dispatchSequence)
        val checked = admission ?: DispatchAdmission(prepared.order, prepared.context)
        check(checked.order === prepared.order && checked.context == prepared.context) { "dispatch charge origin differs" }
        val activeCharge = checked.activeBytes
        val dispatchCharge = checked.dispatchBytes
        check(hasAdmissionCapacity(prepared.order.marketId, progress, dispatchCharge, activeCharge)) {
            "prepared dispatch capacity changed"
        }

        progress.retain(prepared)
        progress.issued = prepared.dispatchSequence
        progress.dispatchBytes = Math.addExact(progress.dispatchBytes, dispatchCharge)
        progress.activeBytes = Math.addExact(progress.activeBytes, activeCharge)
        progress.activeOrders = Math.addExact(progress.activeOrders, 1)
        dispatchEntries = Math.addExact(dispatchEntries, 1)
        dispatchBytes = Math.addExact(dispatchBytes, dispatchCharge)
        activeBytes = Math.addExact(activeBytes, activeCharge)
        activeOrders = Math.addExact(activeOrders, 1)
    }

    fun issued(market: MarketId): Long = markets.getValue(market).issued

    fun nextSequence(market: MarketId): Long = Math.addExact(issued(market), 1L)

    fun canCancel(input: FundsOrderDispatch): Boolean {
        require(configuration.inputContractVersion == 2 && input.isCancellation && input.formatVersion == 2)
        val progress = markets.getValue(input.stream.marketId)
        val local = configuration.limits.marketLimits.getValue(input.stream.marketId)
        return dispatchEntries < configuration.limits.maxDispatchEntries && progress.outstandingCount < local.maxDispatchEntries &&
            input.dispatchCanonicalBytes <= configuration.limits.maxDispatchBytes - dispatchBytes &&
            input.dispatchCanonicalBytes <= local.maxDispatchBytes - progress.dispatchBytes
    }

    fun recordCancellation(input: FundsOrderDispatch) {
        val progress = markets.getValue(input.stream.marketId)
        check(configuration.inputContractVersion == 2 && input.isCancellation && input.formatVersion == 2)
        check(configuration.matches(input.stream) && configuration.context(input.stream.marketId).accepts(input.context))
        check(input.dispatchSequence == nextSequence(input.stream.marketId) && canCancel(input))
        progress.retain(input)
        progress.issued = input.dispatchSequence
        progress.dispatchBytes = Math.addExact(progress.dispatchBytes, input.dispatchCanonicalBytes)
        dispatchEntries = Math.addExact(dispatchEntries, 1)
        dispatchBytes = Math.addExact(dispatchBytes, input.dispatchCanonicalBytes)
    }

    fun read(
        stream: FundsDispatchStream,
        fromSequence: Long,
        maxEntries: Int,
        maxBytes: Long,
    ): FundsDispatchRead = read(stream, fromSequence, maxEntries, maxBytes, wholePageEntries = 0)

    fun read(
        stream: FundsDispatchStream,
        fromSequence: Long,
        maxEntries: Int,
        maxBytes: Long,
        wholePageEntries: Int,
    ): FundsDispatchRead {
        if (fromSequence <= 0 || maxEntries <= 0 || maxBytes <= 0) return FundsDispatchRead(FundsDispatchReadStatus.INVALID_QUERY)
        if (!configuration.matches(stream)) return FundsDispatchRead(FundsDispatchReadStatus.INVALID_STREAM)
        val progress = markets.getValue(stream.marketId)
        return checkNotNull(
            readDispatchPage(
                progress,
                fromSequence,
                maxEntries,
                maxBytes,
                wholePageEntries,
                progress.matchingAppliedThrough,
                progress.issued,
            ),
        ) { "dispatch prefix contains a hole" }
    }

    fun publishCommitted() {
        if (ringCapacity == 0) return
        val progress = markets.getValue(checkNotNull(directStream).marketId)
        val previous = publishedDispatch
        if (previous != null && previous.progress === progress && previous.matchingAppliedThrough == progress.matchingAppliedThrough &&
            previous.issued == progress.issued
        ) {
            return
        }
        publishedDispatch = PublishedDispatch(progress, progress.matchingAppliedThrough, progress.issued)
    }

    fun invalidateCommitted() {
        publishedDispatch = null
    }

    fun readCommitted(
        stream: FundsDispatchStream,
        fromSequence: Long,
        maxEntries: Int,
        maxBytes: Long,
    ): FundsDispatchRead? {
        if (stream != directStream || fromSequence <= 0 || maxEntries <= 0 || maxBytes <= 0) return null
        repeat(2) {
            val published = publishedDispatch ?: return null
            if (fromSequence - 1 > published.issued) return null
            val page =
                readDispatchPage(
                    published.progress,
                    fromSequence,
                    maxEntries,
                    maxBytes,
                    0,
                    published.matchingAppliedThrough,
                    published.issued,
                )
            if (page != null && publishedDispatch === published) return page
        }
        return null
    }

    /** typed ACK는 신뢰된 상대가 확인한 연속 적용 prefix다. 전송 성공을 이 함수에 넣지 않는다. */
    fun acknowledge(ack: FundsMatchingAppliedAck): FundsDispatchAck {
        if (!configuration.matches(ack.stream)) return FundsDispatchAck(FundsDispatchAckStatus.INVALID_STREAM, 0)
        val progress = markets.getValue(ack.stream.marketId)
        if (ack.context != configuration.context(ack.stream.marketId)) {
            return FundsDispatchAck(FundsDispatchAckStatus.INVALID_POLICY, progress.matchingAppliedThrough)
        }
        val status = acknowledgeThrough(progress, ack.through)
        return FundsDispatchAck(status, progress.matchingAppliedThrough)
    }

    /** 같은 자금 상태가 검증하고 적용한 매칭 결과의 순번으로 주문 원본을 회수한다. */
    fun acknowledgeSettled(
        market: MarketId,
        through: Long,
    ) {
        check(acknowledgeThrough(markets.getValue(market), through) == FundsDispatchAckStatus.ACKNOWLEDGED)
    }

    private fun acknowledgeThrough(
        progress: DispatchProgress,
        through: Long,
    ): FundsDispatchAckStatus {
        if (through < 0) return FundsDispatchAckStatus.INVALID_SEQUENCE
        if (through > progress.issued) return FundsDispatchAckStatus.FUTURE_ACK
        if (through <= progress.matchingAppliedThrough) return FundsDispatchAckStatus.ACKNOWLEDGED
        var removedBytes = 0L
        var removedEntries = 0
        var sequence = progress.matchingAppliedThrough + 1
        while (sequence <= through) {
            val entry = checkNotNull(progress.entryAt(sequence)) { "acknowledgement crossed a dispatch hole" }
            removedBytes = Math.addExact(removedBytes, entry.dispatchCanonicalBytes)
            removedEntries = Math.addExact(removedEntries, 1)
            if (sequence == Long.MAX_VALUE) break
            sequence++
        }
        sequence = progress.matchingAppliedThrough + 1
        while (sequence <= through) {
            progress.retire(sequence)
            if (sequence == Long.MAX_VALUE) break
            sequence++
        }
        progress.dispatchBytes -= removedBytes
        dispatchBytes -= removedBytes
        dispatchEntries -= removedEntries
        progress.matchingAppliedThrough = through
        return FundsDispatchAckStatus.ACKNOWLEDGED
    }

    /** 실제 금융 종료만 활성 예산을 회수한다. 전달 ACK와 별도 수명이다. */
    fun finish(
        marketId: MarketId,
        charge: Long,
    ) {
        val progress = markets.getValue(marketId)
        check(charge > 0L)
        check(progress.activeOrders > 0 && activeOrders > 0 && progress.activeBytes >= charge && activeBytes >= charge)
        progress.activeOrders--
        progress.activeBytes -= charge
        activeOrders--
        activeBytes -= charge
    }

    fun snapshot(): FundsDispatchSnapshot =
        FundsDispatchSnapshot(
            configuration.manifest.markets.map { context ->
                val progress = markets.getValue(context.market.marketId)
                FundsDispatchStreamSnapshot(
                    configuration.stream(context.market.marketId),
                    progress.issued,
                    progress.matchingAppliedThrough,
                    progress.outstandingEntries(),
                    progress.dispatchBytes,
                    progress.activeOrders,
                    progress.activeBytes,
                )
            },
            dispatchEntries,
            dispatchBytes,
            activeOrders,
            activeBytes,
        )

    fun restore(
        saved: FundsDispatchSnapshot,
        liveOrders: List<TradingLiveOrderSnapshot>,
        financialMarkets: List<TradingMarketProgressSnapshot>,
        approvalInputs: List<FundsOrderDispatch> = emptyList(),
        cancellations: List<FundsCancellationSnapshot> = emptyList(),
    ) {
        check(dispatchEntries == 0 && activeOrders == 0 && markets.values.all { it.issued == 0L })
        val candidate = DispatchRecovery(configuration, ringCapacity)
        candidate.restore(saved, liveOrders, financialMarkets, approvalInputs, cancellations)
        markets.putAll(candidate.markets)
        dispatchEntries = candidate.dispatchEntries
        dispatchBytes = candidate.dispatchBytes
        activeOrders = candidate.activeOrders
        activeBytes = candidate.activeBytes
    }
}
