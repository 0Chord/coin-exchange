package com.exchange.core.trading

import com.exchange.core.common.Amount
import com.exchange.core.common.MarketId
import com.exchange.core.fee.FeeRemainder
import com.exchange.core.order.OrderReservationStatus
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.order.reservation.OrderReservation
import java.util.Collections
import java.util.concurrent.atomic.AtomicReferenceArray

/** 자금 역할에서만 적용하는 전달 및 정산 전 원본의 독립 보존 예산이다. */
data class MarketFundsDispatchLimits(
    val maxDispatchEntries: Int = 2_048,
    val maxDispatchBytes: Long = 4L * 1_024 * 1_024,
    val maxActiveOrders: Int = 4_096,
    val maxActiveBytes: Long = 4L * 1_024 * 1_024,
) {
    init {
        require(maxDispatchEntries > 0 && maxDispatchBytes > 0 && maxActiveOrders > 0 && maxActiveBytes > 0)
    }
}

class FundsDispatchLimits(
    marketLimits: Map<MarketId, MarketFundsDispatchLimits>,
    val maxDispatchEntries: Int = 4_096,
    val maxDispatchBytes: Long = 8L * 1_024 * 1_024,
    val maxActiveOrders: Int = 8_192,
    val maxActiveBytes: Long = 8L * 1_024 * 1_024,
) {
    val marketLimits: Map<MarketId, MarketFundsDispatchLimits> = Collections.unmodifiableMap(LinkedHashMap(marketLimits))

    init {
        require(this.marketLimits.isNotEmpty())
        require(maxDispatchEntries > 0 && maxDispatchBytes > 0 && maxActiveOrders > 0 && maxActiveBytes > 0)
    }

    override fun equals(other: Any?): Boolean =
        other is FundsDispatchLimits && marketLimits == other.marketLimits && maxDispatchEntries == other.maxDispatchEntries &&
            maxDispatchBytes == other.maxDispatchBytes && maxActiveOrders == other.maxActiveOrders && maxActiveBytes == other.maxActiveBytes

    override fun hashCode(): Int = listOf(marketLimits, maxDispatchEntries, maxDispatchBytes, maxActiveOrders, maxActiveBytes).hashCode()

    companion object {
        fun defaults(manifest: TradingClusterManifest): FundsDispatchLimits =
            FundsDispatchLimits(
                manifest.markets.associate {
                    it.market.marketId to
                        MarketFundsDispatchLimits(
                            maxDispatchEntries = manifest.limits.maxMarketPendingOrders,
                            maxActiveOrders = manifest.limits.maxMarketActiveOrders,
                        )
                },
                maxDispatchEntries = manifest.limits.maxPendingOrders,
                maxActiveOrders = manifest.limits.maxActiveOrders,
            )
    }
}

enum class FundsDispatchDirection { FUNDS_TO_MATCHING }

data class FundsDispatchStream(
    val fundsLineage: ClusterLineage,
    val matchingLineage: ClusterLineage,
    val marketId: MarketId,
    val ownershipEpoch: Long,
    val configurationVersion: Long,
) {
    val direction: FundsDispatchDirection get() = FundsDispatchDirection.FUNDS_TO_MATCHING

    init {
        require(fundsLineage != matchingLineage && ownershipEpoch > 0 && configurationVersion > 0)
    }
}

/** 기존 금융 manifest와 별도로 결속한다. 통합 manifest-v1의 직렬화는 바꾸지 않는다. */
class FundsDispatchConfiguration(
    topology: TradingRoleTopology,
    val limits: FundsDispatchLimits = FundsDispatchLimits.defaults(topology.fundsManifest),
    val inputContractVersion: Int = 1,
    val queryRetention: QueryRetentionConfiguration? = null,
) {
    val manifest: TradingClusterManifest = topology.fundsManifest
    val assignments: List<TradingMarketAssignment> =
        Collections.unmodifiableList(
            manifest.markets.map { context -> topology.assignments.single { it.marketId == context.market.marketId } },
        )
    private val contexts = manifest.markets.associateBy { it.market.marketId }
    internal val settlementRetention = queryRetention?.settlementRetention()
    private val streams =
        assignments.associate {
            it.marketId to
                FundsDispatchStream(
                    manifest.lineage,
                    it.matchingLineage,
                    it.marketId,
                    it.ownershipEpoch,
                    manifest.marketStreamVersion(it.marketId),
                )
        }

    /** codec의 고정 128MiB보다 작게 보수적으로 산정한 모든 정상 상태의 저장 상한이다. */
    val snapshotByteUpperBound: Long

    init {
        require(inputContractVersion in 1..2) { "unsupported funds input contract" }
        require(limits.marketLimits.keys == contexts.keys) { "dispatch limits must cover exactly the registered markets" }
        queryRetention?.let {
            require(it.marketLimits.keys == contexts.keys) { "query limits must cover exactly the registered markets" }
        }
        for (context in manifest.markets) {
            val minimum =
                OrderAdmissionInput(
                    context.market.marketId,
                    TradingIdentifiers.order(manifest.lineage, 1),
                    com.exchange.core.common
                        .UserId("u"),
                    Side.BUY,
                    OrderType.LIMIT,
                    TimeInForce.GTC,
                    com.exchange.core.common
                        .Price(context.market.priceTick),
                    com.exchange.core.common
                        .Quantity(context.market.quantityStep),
                )
            queryRetention?.let { query ->
                val maximal =
                    minimum.copy(
                        userId =
                            com.exchange.core.common
                                .UserId("u".repeat(manifest.limits.maxIdentifierBytes)),
                    )
                val maximalInputs = mutableListOf(maximal, maximal.copy(side = Side.SELL))
                if (inputContractVersion == 2) {
                    val gtd = maximal.copy(timeInForce = TimeInForce.GTD, expiresAtEpochMillis = 1L)
                    maximalInputs.add(gtd)
                    maximalInputs.add(gtd.copy(side = Side.SELL))
                }
                if (context.market.marketOrderProtectionBps != null) {
                    maximalInputs.add(
                        maximal.copy(
                            orderType = OrderType.MARKET,
                            timeInForce = TimeInForce.IOC,
                            price = null,
                            quantity = null,
                            quoteBudget = Amount(1),
                        ),
                    )
                    maximalInputs.add(
                        maximal.copy(
                            side = Side.SELL,
                            orderType = OrderType.MARKET,
                            timeInForce = TimeInForce.IOC,
                            price = null,
                        ),
                    )
                }
                val maximumCharge = maximalInputs.maxOf { order -> FundsDispatchCharge.dispatch(order, context) }
                require(maximumCharge <= minOf(query.maxBytes, query.marketLimits.getValue(context.market.marketId).maxBytes)) {
                    "query admission budget cannot retain the largest admission"
                }
            }
            val local = limits.marketLimits.getValue(context.market.marketId)
            val minimumActive =
                minOf(FundsDispatchCharge.active(minimum, context), FundsDispatchCharge.active(minimum.copy(side = Side.SELL), context))
            val minimumDispatch =
                minOf(FundsDispatchCharge.dispatch(minimum, context), FundsDispatchCharge.dispatch(minimum.copy(side = Side.SELL), context))
            require(minimumActive <= minOf(local.maxActiveBytes, limits.maxActiveBytes)) {
                "active budget cannot retain even one minimum order"
            }
            require(minimumDispatch <= minOf(local.maxDispatchBytes, limits.maxDispatchBytes)) {
                "dispatch budget cannot retain even one minimum order"
            }
        }
        // 자금 전용 포맷이 재사용하는 manifest-v1의 실제 표현 한도를 먼저 결속한다.
        require(manifest.markets.size <= 128 && manifestBytes(manifest) <= 3_072L) {
            "funds manifest exceeds the snapshot-v1 format bound"
        }
        snapshotByteUpperBound =
            try {
                Math.addExact(
                    snapshotBound(manifest.limits, limits, inputContractVersion),
                    Math.multiplyExact(Math.addExact(queryRetention?.maxBytes ?: 0, settlementRetention?.maxBytes ?: 0), 4L),
                )
            } catch (failure: ArithmeticException) {
                throw IllegalArgumentException("funds limits overflow the snapshot size bound", failure)
            }
        require(snapshotByteUpperBound <= MAX_SNAPSHOT_BYTES) { "funds limits exceed the snapshot size bound" }
    }

    fun stream(marketId: MarketId): FundsDispatchStream = requireNotNull(streams[marketId]) { "unregistered dispatch market" }

    internal fun context(marketId: MarketId): TradingMarketContext = requireNotNull(contexts[marketId]) { "unregistered dispatch market" }

    internal fun matches(stream: FundsDispatchStream): Boolean = streams[stream.marketId] == stream

    override fun equals(other: Any?): Boolean =
        other is FundsDispatchConfiguration && manifest == other.manifest && assignments == other.assignments && limits == other.limits &&
            inputContractVersion == other.inputContractVersion && queryRetention == other.queryRetention

    override fun hashCode(): Int = listOf(manifest, assignments, limits, inputContractVersion, queryRetention).hashCode()

    companion object {
        const val MAX_SNAPSHOT_BYTES: Long = 128L * 1_024 * 1_024

        private fun manifestBytes(manifest: TradingClusterManifest): Long {
            // magic/버전·lineage·고정 수치·문자열 길이 prefix·목록 수를 합한 v1 고정폭이다.
            var bytes =
                120L + tradingTextBytes(manifest.algorithmId) +
                    tradingTextBytes(manifest.executionArtifactSha256) + tradingTextBytes(manifest.schemaSha256)
            for (context in manifest.markets) {
                bytes =
                    Math.addExact(
                        bytes,
                        68L + tradingTextBytes(context.market.marketId.value) +
                            tradingTextBytes(context.market.baseAssetId.value) + tradingTextBytes(context.market.quoteAssetId.value) +
                            tradingTextBytes(context.feePolicySnapshot.productType.name) +
                            tradingTextBytes(context.feePolicySnapshot.feeTier.name),
                    )
            }
            if (manifest.configurationMarkets.size > 1 || manifest.configuredAssetScales.isNotEmpty()) {
                bytes += 8
                for ((_, markets) in manifest.configurationMarkets) {
                    bytes += 12
                    for (market in markets) bytes += 4 + tradingTextBytes(market.value)
                }
                for (asset in manifest.configuredAssetScales.keys) bytes += 8 + tradingTextBytes(asset.value)
            }
            return bytes
        }

        private fun snapshotBound(
            base: TradingResourceLimits,
            dispatch: FundsDispatchLimits,
            inputContractVersion: Int,
        ): Long {
            fun product(
                count: Int,
                bytes: Long,
            ) = Math.multiplyExact(count.toLong(), bytes)
            var bound = 256L * 1_024
            // Inbox v1은 모든 문자열·숫자와 384-byte 최초 응답 슬롯을 이미 계산한다.
            // 두 배의 여유로 저장 형식의 enum 문자열과 행 구분 비용을 포함한다.
            bound = Math.addExact(bound, Math.multiplyExact(base.maxInboxBytes, 2L))
            bound = Math.addExact(bound, Math.multiplyExact(base.maxPreparationBytes, 4L))
            // 두 보존 예산 모두 주문·예약·정책의 전체 문자열을 포함한다.
            // 네 배의 여유로 enum 문자열·예약 blob·목록 구분 비용을 포함한다.
            bound = Math.addExact(bound, Math.multiplyExact(dispatch.maxActiveBytes, 4L))
            bound = Math.addExact(bound, Math.multiplyExact(dispatch.maxDispatchBytes, 4L))
            if (inputContractVersion == 2) {
                // 활성 최초 원본과 미완료 취소의 종료 근거는 기존 전달/금융 예산과 별도로 보존한다.
                bound = Math.addExact(bound, Math.multiplyExact(dispatch.maxActiveBytes, 2L))
                bound = Math.addExact(bound, Math.multiplyExact(dispatch.maxDispatchBytes, 2L))
            }
            bound = Math.addExact(bound, product(base.maxBalanceKeys, 4L * base.maxIdentifierBytes + 128))
            bound = Math.addExact(bound, product(base.maxAccounts, base.maxIdentifierBytes + 32L))
            bound = Math.addExact(bound, product(base.maxChannels, base.maxIdentifierBytes + 128L))
            bound = Math.addExact(bound, product(base.maxAssets, base.maxIdentifierBytes + 1_024L))
            return Math.addExact(bound, product(base.maxMarkets, 4_096L))
        }
    }
}

/** 보존 중에는 최초 예약 그대로다. 현재 reservation의 변경을 전달 원본에 반영하지 않는다. */
data class FundsOrderDispatch(
    val stream: FundsDispatchStream,
    val dispatchSequence: Long,
    val admissionSequence: Long,
    val marketAdmissionSequence: Long,
    val order: OrderAdmissionInput,
    val reservation: OrderReservation,
    val context: TradingMarketContext,
    val cancel: FundsCancelDispatch? = null,
    val inputContractVersion: Int = 1,
) {
    internal constructor(
        stream: FundsDispatchStream,
        dispatchSequence: Long,
        admissionSequence: Long,
        marketAdmissionSequence: Long,
        admission: FundsDispatchData.Admission,
        reservation: OrderReservation,
        inputContractVersion: Int,
    ) : this(
        stream,
        dispatchSequence,
        admissionSequence,
        marketAdmissionSequence,
        admission.order,
        reservation,
        admission.context,
        inputContractVersion = inputContractVersion,
    ) {
        cachedDispatchCanonicalBytes = admission.dispatchBytes
    }

    val formatVersion: Int get() = inputContractVersion
    val isCancellation: Boolean get() = cancel != null
    val reservationId: String get() = TradingIdentifiers.reserve(stream.fundsLineage, admissionSequence)

    @Volatile
    private var cachedDispatchCanonicalBytes = 0L

    val dispatchCanonicalBytes: Long
        get() {
            val cached = cachedDispatchCanonicalBytes
            if (cached != 0L) return cached
            val bytes =
                Math.addExact(
                    FundsDispatchCharge.dispatch(order, context),
                    cancel?.let { 96L + tradingTextBytes(it.requestToken.userId.value) } ?: 0L,
                )
            cachedDispatchCanonicalBytes = bytes
            return bytes
        }

    val activeCanonicalBytes: Long get() = FundsDispatchCharge.active(order, context)
}

/**
 * 논리 charge v1. 문자열은 4-byte 길이와 UTF-8 본문, enum은 4-byte slot이다.
 * order는 3문자열+3enum+2long, reservation은 4문자열+2enum+9long+1flag,
 * context는 3문자열+2int+2long+2enum+3long이다. 활성 slot은 version/int,
 * 두 sequence/long와 phase/enum을 더한다. 전달 slot은 version/int, 두 lineage,
 * route market, epoch/version/3sequence/long, direction/enum, reserve ID를 더한다.
 * 실제 wire/JVM 객체 크기가 아니며, 공유하는 원본/정책도 각 예산에서 보수적으로 센다.
 */
object FundsDispatchCharge {
    internal const val MIN_DISPATCH_BYTES = 28L + 81L + 56L + 80L

    fun active(
        order: OrderAdmissionInput,
        context: TradingMarketContext,
    ): Long = charge(order, context, dispatch = false)

    fun dispatch(
        order: OrderAdmissionInput,
        context: TradingMarketContext,
    ): Long = charge(order, context, dispatch = true)

    internal fun dispatchFromActive(
        order: OrderAdmissionInput,
        activeBytes: Long,
    ): Long = activeBytes + (80L - 24L) + text(order.marketId.value) + text(order.orderId.value)

    private fun charge(
        order: OrderAdmissionInput,
        context: TradingMarketContext,
        dispatch: Boolean,
    ): Long {
        val market = context.market
        val orderMarketBytes = text(order.marketId.value)
        val orderKeyBytes = orderMarketBytes + text(order.orderId.value)
        val orderIdentifiers = orderKeyBytes + text(order.userId.value)
        val baseBytes = text(market.baseAssetId.value)
        val quoteBytes = text(market.quoteAssetId.value)
        val reserveAssetBytes = if (order.side == Side.BUY) quoteBytes else baseBytes
        val contextMarketBytes = if (market.marketId == order.marketId) orderMarketBytes else text(market.marketId.value)
        val orderBytes =
            28L + orderIdentifiers + (if (order.orderType == OrderType.MARKET) 64L else 0L) +
                (if (order.expiresAtEpochMillis == null) 0L else Long.SIZE_BYTES.toLong())
        val reservationBytes = 81L + orderIdentifiers + reserveAssetBytes
        val contextBytes =
            56L + contextMarketBytes + baseBytes + quoteBytes +
                if (market.marketOrderProtectionBps == null) 0L else 8L
        val entryBytes = if (dispatch) 80L + orderKeyBytes else 24L
        return entryBytes + orderBytes + reservationBytes + contextBytes
    }

    private fun text(value: String): Long = Int.SIZE_BYTES.toLong() + tradingTextBytes(value)
}

data class FundsMatchingAppliedAck(
    val stream: FundsDispatchStream,
    val through: Long,
    val context: TradingMarketContext,
)

enum class FundsDispatchAckStatus { ACKNOWLEDGED, INVALID_STREAM, INVALID_POLICY, INVALID_SEQUENCE, FUTURE_ACK }

data class FundsDispatchAck(
    val status: FundsDispatchAckStatus,
    val matchingAppliedThrough: Long,
)

enum class FundsDispatchReadStatus { BATCH, PRUNED, INVALID_QUERY, INVALID_STREAM, BATCH_TOO_SMALL }

class FundsDispatchRead(
    val status: FundsDispatchReadStatus,
    entries: List<FundsOrderDispatch> = emptyList(),
    val matchingAppliedThrough: Long = 0,
    val issued: Long = 0,
    val requiredBytes: Long = 0,
    val nextSequence: Long? = null,
) {
    val entries: List<FundsOrderDispatch> = Collections.unmodifiableList(entries.toList())
}

class FundsDispatchStreamSnapshot(
    val stream: FundsDispatchStream,
    val issued: Long,
    val matchingAppliedThrough: Long,
    outstanding: List<FundsOrderDispatch>,
    val dispatchBytes: Long,
    val activeOrders: Int,
    val activeBytes: Long,
) {
    val outstanding: List<FundsOrderDispatch> = Collections.unmodifiableList(outstanding.toList())

    override fun equals(other: Any?): Boolean =
        other is FundsDispatchStreamSnapshot && stream == other.stream && issued == other.issued &&
            matchingAppliedThrough == other.matchingAppliedThrough && outstanding == other.outstanding &&
            dispatchBytes == other.dispatchBytes && activeOrders == other.activeOrders && activeBytes == other.activeBytes

    override fun hashCode(): Int =
        listOf(stream, issued, matchingAppliedThrough, outstanding, dispatchBytes, activeOrders, activeBytes).hashCode()
}

class FundsDispatchSnapshot(
    streams: List<FundsDispatchStreamSnapshot>,
    val dispatchEntries: Int,
    val dispatchBytes: Long,
    val activeOrders: Int,
    val activeBytes: Long,
) {
    val streams: List<FundsDispatchStreamSnapshot> = Collections.unmodifiableList(streams.toList())

    override fun equals(other: Any?): Boolean =
        other is FundsDispatchSnapshot && streams == other.streams && dispatchEntries == other.dispatchEntries &&
            dispatchBytes == other.dispatchBytes && activeOrders == other.activeOrders && activeBytes == other.activeBytes

    override fun hashCode(): Int = listOf(streams, dispatchEntries, dispatchBytes, activeOrders, activeBytes).hashCode()
}

/** 자금 소유자만 전달 상태를 쓰고, 직접 조회는 소유자가 공개한 순번 범위만 읽는다. */
internal class FundsDispatchData(
    private val configuration: FundsDispatchConfiguration,
    private val directDispatchReads: Boolean = false,
) {
    /** 활성 바이트와 전송 바이트는 이 주문 원본과 마켓에만 적용된다. */
    class Admission(
        val order: OrderAdmissionInput,
        val context: TradingMarketContext,
    ) {
        val activeBytes = FundsDispatchCharge.active(order, context)
        val dispatchBytes = FundsDispatchCharge.dispatchFromActive(order, activeBytes)
    }

    private class Progress(
        ringCapacity: Int,
    ) {
        var issued = 0L
        var matchingAppliedThrough = 0L
        var dispatchBytes = 0L
        var activeOrders = 0
        var activeBytes = 0L
        private val ring = if (ringCapacity > 0) AtomicReferenceArray<FundsOrderDispatch>(ringCapacity) else null
        private val outstanding = if (ring == null) linkedMapOf<Long, FundsOrderDispatch>() else null
        val outstandingCount: Long get() = issued - matchingAppliedThrough

        fun entryAt(sequence: Long): FundsOrderDispatch? {
            val slots = ring ?: return checkNotNull(outstanding)[sequence]
            val entry = slots.get(slot(sequence, slots.length()))
            return entry?.takeIf { it.dispatchSequence == sequence }
        }

        fun retain(entry: FundsOrderDispatch) {
            val slots = ring
            if (slots == null) {
                check(checkNotNull(outstanding).put(entry.dispatchSequence, entry) == null)
            } else {
                val index = slot(entry.dispatchSequence, slots.length())
                check(slots.get(index) == null)
                slots.lazySet(index, entry)
            }
        }

        fun retire(sequence: Long) {
            val slots = ring
            if (slots == null) {
                check(checkNotNull(outstanding).remove(sequence) != null)
            } else {
                val index = slot(sequence, slots.length())
                check(slots.get(index)?.dispatchSequence == sequence)
                slots.lazySet(index, null)
            }
        }

        fun outstandingEntries(): List<FundsOrderDispatch> {
            outstanding?.let { return it.values.toList() }
            return List(Math.toIntExact(outstandingCount)) { offset ->
                checkNotNull(entryAt(matchingAppliedThrough + offset + 1))
            }
        }

        private fun slot(
            sequence: Long,
            capacity: Int,
        ): Int = ((sequence - 1) % capacity).toInt()
    }

    private data class PublishedDispatch(
        val progress: Progress,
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
    private val markets =
        configuration.manifest.markets
            .associate { it.market.marketId to Progress(ringCapacity) }
            .toMutableMap()

    @Volatile
    private var publishedDispatch: PublishedDispatch? = null

    private var dispatchEntries = 0
    private var dispatchBytes = 0L
    private var activeOrders = 0
    private var activeBytes = 0L

    fun canAdmit(order: OrderAdmissionInput): Boolean = admission(order) != null

    fun admission(order: OrderAdmissionInput): Admission? {
        val progress = markets[order.marketId] ?: return null
        val admission = Admission(order, configuration.context(order.marketId))
        return if (hasAdmissionCapacity(order.marketId, progress, admission.dispatchBytes, admission.activeBytes)) admission else null
    }

    private fun hasAdmissionCapacity(
        marketId: MarketId,
        progress: Progress,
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
        live: TradingLiveOrderSnapshot,
        admission: Admission? = null,
    ): FundsOrderDispatch {
        requireInitial(live)
        val marketId = live.order.marketId
        val progress = markets.getValue(marketId)
        val context = configuration.context(marketId)
        val checked = admission ?: Admission(live.order, context)
        require(checked.order === live.order && checked.context == context) { "dispatch charge origin differs" }
        require(hasAdmissionCapacity(marketId, progress, checked.dispatchBytes, checked.activeBytes)) { "dispatch capacity exceeded" }
        val next = Math.addExact(progress.issued, 1L)
        if (configuration.inputContractVersion ==
            1
        ) {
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
        admission: Admission? = null,
    ) {
        val progress = markets.getValue(prepared.order.marketId)
        check(configuration.matches(prepared.stream) && prepared.context == configuration.context(prepared.order.marketId))
        check(prepared.dispatchSequence == Math.addExact(progress.issued, 1L))
        check(!prepared.isCancellation && prepared.formatVersion == configuration.inputContractVersion)
        if (configuration.inputContractVersion == 1) check(prepared.marketAdmissionSequence == prepared.dispatchSequence)
        val checked = admission ?: Admission(prepared.order, prepared.context)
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
        check(configuration.matches(input.stream) && input.context == configuration.context(input.stream.marketId))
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
            readPage(progress, fromSequence, maxEntries, maxBytes, wholePageEntries, progress.matchingAppliedThrough, progress.issued),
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
            // 바로 다음 순번은 빈 페이지로 응답할 수 있다. 건너뛴 순번은 자금 스레드에서 현재 진행 상태를 확인한다.
            if (fromSequence - 1 > published.issued) return null
            val page =
                readPage(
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

    private fun readPage(
        progress: Progress,
        fromSequence: Long,
        maxEntries: Int,
        maxBytes: Long,
        wholePageEntries: Int,
        matchingAppliedThrough: Long,
        issued: Long,
    ): FundsDispatchRead? {
        fun reply(
            status: FundsDispatchReadStatus,
            entries: List<FundsOrderDispatch> = emptyList(),
            requiredBytes: Long = 0,
        ): FundsDispatchRead {
            val next =
                when {
                    entries.isNotEmpty() -> {
                        entries
                            .last()
                            .dispatchSequence
                            .takeUnless { it == Long.MAX_VALUE }
                            ?.plus(1)
                    }

                    status == FundsDispatchReadStatus.PRUNED -> {
                        matchingAppliedThrough.takeUnless { it == Long.MAX_VALUE }?.plus(1)
                    }

                    status == FundsDispatchReadStatus.BATCH || status == FundsDispatchReadStatus.BATCH_TOO_SMALL -> {
                        fromSequence
                    }

                    else -> {
                        null
                    }
                }
            return FundsDispatchRead(status, entries, matchingAppliedThrough, issued, requiredBytes, next)
        }
        if (fromSequence <= matchingAppliedThrough) return reply(FundsDispatchReadStatus.PRUNED)
        if (fromSequence > issued) {
            return if (issued < Long.MAX_VALUE && fromSequence == issued + 1) {
                reply(FundsDispatchReadStatus.BATCH)
            } else {
                reply(FundsDispatchReadStatus.INVALID_QUERY)
            }
        }
        val entryLimit =
            if (wholePageEntries == 0) {
                maxEntries
            } else {
                val available = minOf(maxEntries.toLong(), issued - fromSequence + 1).toInt()
                (available / wholePageEntries * wholePageEntries).coerceAtLeast(wholePageEntries)
            }
        val result = ArrayList<FundsOrderDispatch>()
        var bytes = 0L
        var sequence = fromSequence
        while (sequence <= issued && result.size < entryLimit) {
            val entry = progress.entryAt(sequence) ?: return null
            val charge = entry.dispatchCanonicalBytes
            if (charge > maxBytes - bytes) {
                if (result.isEmpty()) return reply(FundsDispatchReadStatus.BATCH_TOO_SMALL, requiredBytes = charge)
                break
            }
            result.add(entry)
            bytes = Math.addExact(bytes, charge)
            if (sequence == Long.MAX_VALUE) break
            sequence++
        }
        if (wholePageEntries > 0 && result.size > wholePageEntries) {
            val completeEntries = result.size / wholePageEntries * wholePageEntries
            // 바이트 한도에 걸린 마지막 불완전 페이지는 다음 조회에서 읽는다.
            if (completeEntries < result.size) result.subList(completeEntries, result.size).clear()
        }
        return reply(FundsDispatchReadStatus.BATCH, result)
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
        progress: Progress,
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
        val candidate = FundsDispatchData(configuration, directDispatchReads)
        val liveByAdmission = liveOrders.associateBy { it.admissionSequence }
        val originals = approvalInputs.associateBy { it.admissionSequence }
        val cancelBySequence = cancellations.associateBy { it.input.stream.marketId to it.input.dispatchSequence }
        require(liveByAdmission.size == liveOrders.size) { "duplicate financial admission" }
        for (live in liveOrders) {
            if (live.phase == LiveOrderPhase.PENDING) candidate.requireInitial(live)
            require(live.reservation.status == OrderReservationStatus.ACTIVE)
            val progress = candidate.markets.getValue(live.order.marketId)
            val charge = FundsDispatchCharge.active(live.order, configuration.context(live.order.marketId))
            progress.activeOrders = Math.addExact(progress.activeOrders, 1)
            progress.activeBytes = Math.addExact(progress.activeBytes, charge)
            candidate.activeOrders = Math.addExact(candidate.activeOrders, 1)
            candidate.activeBytes = Math.addExact(candidate.activeBytes, charge)
        }
        val finances = financialMarkets.associateBy { it.marketId }
        require(finances.size == financialMarkets.size && finances.keys == markets.keys)
        require(saved.streams.size == markets.size && saved.streams.map { it.stream.marketId }.toSet() == markets.keys)
        val seenAdmissions = hashSetOf<Long>()
        for (stream in saved.streams) {
            require(configuration.matches(stream.stream)) { "restored stream differs from fixed assignment" }
            val financial = finances.getValue(stream.stream.marketId)
            require(stream.issued >= 0 && stream.matchingAppliedThrough in 0..stream.issued)
            require(financial.lastAssigned <= stream.issued && financial.executedThrough in 0..stream.matchingAppliedThrough)
            if (configuration.inputContractVersion == 1) require(financial.lastAssigned == stream.issued)
            require(financial.pendingAdmissionSequences.size.toLong() == financial.lastAssigned - financial.executedThrough)
            val financialOrders =
                liveOrders
                    .filter {
                        it.order.marketId == stream.stream.marketId && it.phase == LiveOrderPhase.PENDING
                    }.sortedBy { it.marketAdmissionSequence }
            require(financialOrders.map { it.admissionSequence } == financial.pendingAdmissionSequences)
            require(
                financialOrders.withIndex().all { (index, live) ->
                    live.marketAdmissionSequence ==
                        Math.addExact(financial.executedThrough, index.toLong() + 1)
                },
            )
            val progress = candidate.markets.getValue(stream.stream.marketId)
            require(stream.outstanding.size.toLong() == stream.issued - stream.matchingAppliedThrough)
            val local = configuration.limits.marketLimits.getValue(stream.stream.marketId)
            require(stream.outstanding.size <= local.maxDispatchEntries)
            require(ringCapacity == 0 || stream.outstanding.size <= ringCapacity)
            var previous = stream.matchingAppliedThrough
            for (entry in stream.outstanding) {
                require(previous < Long.MAX_VALUE && entry.dispatchSequence == previous + 1)
                require(entry.stream == stream.stream && entry.marketAdmissionSequence in 1..entry.dispatchSequence)
                require(entry.formatVersion == configuration.inputContractVersion)
                if (configuration.inputContractVersion ==
                    1
                ) {
                    require(!entry.isCancellation && entry.marketAdmissionSequence == entry.dispatchSequence)
                }
                require(entry.context == configuration.context(entry.order.marketId) && entry.order.marketId == stream.stream.marketId)
                if (entry.isCancellation) {
                    require(cancelBySequence[entry.stream.marketId to entry.dispatchSequence]?.input == entry) { "orphan cancel dispatch" }
                } else {
                    val live = requireNotNull(liveByAdmission[entry.admissionSequence]) { "orphan dispatch envelope" }
                    require(
                        live.order == entry.order && live.reservation == entry.reservation &&
                            live.marketAdmissionSequence == entry.marketAdmissionSequence && seenAdmissions.add(entry.admissionSequence),
                    ) { "dispatch differs from initial financial order" }
                    originals[entry.admissionSequence]?.let { require(it == entry) { "dispatch approval differs" } }
                }
                progress.retain(entry)
                progress.dispatchBytes = Math.addExact(progress.dispatchBytes, entry.dispatchCanonicalBytes)
                candidate.dispatchEntries = Math.addExact(candidate.dispatchEntries, 1)
                candidate.dispatchBytes = Math.addExact(candidate.dispatchBytes, entry.dispatchCanonicalBytes)
                previous = entry.dispatchSequence
            }
            progress.issued = stream.issued
            progress.matchingAppliedThrough = stream.matchingAppliedThrough
            require(
                progress.dispatchBytes == stream.dispatchBytes && progress.activeOrders == stream.activeOrders &&
                    progress.activeBytes == stream.activeBytes,
            ) { "stream retention counters differ" }
            require(progress.dispatchBytes <= local.maxDispatchBytes)
            require(progress.activeOrders <= local.maxActiveOrders && progress.activeBytes <= local.maxActiveBytes)
        }
        require(
            candidate.dispatchEntries == saved.dispatchEntries && candidate.dispatchBytes == saved.dispatchBytes &&
                candidate.activeOrders == saved.activeOrders && candidate.activeBytes == saved.activeBytes,
        ) { "funds retention counters differ" }
        val limits = configuration.limits
        require(candidate.dispatchEntries <= limits.maxDispatchEntries && candidate.dispatchBytes <= limits.maxDispatchBytes)
        require(candidate.activeOrders <= limits.maxActiveOrders && candidate.activeBytes <= limits.maxActiveBytes)
        for ((market, progress) in candidate.markets) {
            markets[market] = progress
        }
        dispatchEntries = candidate.dispatchEntries
        dispatchBytes = candidate.dispatchBytes
        activeOrders = candidate.activeOrders
        activeBytes = candidate.activeBytes
    }

    private fun requireInitial(live: TradingLiveOrderSnapshot) {
        val order = live.order
        val reservation = live.reservation
        val context = configuration.context(order.marketId)
        require(live.phase == LiveOrderPhase.PENDING && live.admissionSequence > 0 && live.marketAdmissionSequence > 0)
        require(TradingIdentifiers.matchesOrder(order.orderId, configuration.manifest.lineage, live.admissionSequence))
        require(reservation.marketId == order.marketId && reservation.orderId == order.orderId && reservation.userId == order.userId)
        require(reservation.side == order.side && reservation.limitPrice == order.price && reservation.initialQuantity == order.quantity)
        require(reservation.feePolicySnapshot == context.feePolicySnapshot && reservation.status == OrderReservationStatus.ACTIVE)
        require(reservation.assetId == if (order.side == Side.BUY) context.market.quoteAssetId else context.market.baseAssetId)
        require(reservation.remainingQuantity == reservation.initialQuantity && reservation.remainingAmount == reservation.reservedAmount)
        require(
            reservation.remainingFeeReserveAmount == reservation.initialFeeReserveAmount && reservation.feeRemainder == FeeRemainder.ZERO,
        )
        require(reservation.releasedAmount == null)
    }
}
