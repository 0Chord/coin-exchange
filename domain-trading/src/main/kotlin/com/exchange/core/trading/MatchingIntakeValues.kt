package com.exchange.core.trading

import com.exchange.core.common.Amount
import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.matching.LimitOrderTerminated
import com.exchange.core.matching.MarketOrderTerminated
import com.exchange.core.matching.MatchingCheckpoint
import com.exchange.core.matching.MatchingEvent
import com.exchange.core.matching.OrderCancelRejected
import com.exchange.core.matching.OrderCancelled
import com.exchange.core.matching.OrderEnteredBook
import com.exchange.core.matching.TradeExecuted
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.order.reservation.OrderReservation
import java.util.Collections

/** 매칭 전달 의무와 활성 승인 원본은 서로 다른 수명과 예산을 가진다. */
data class MarketMatchingIntakeLimits(
    val maxResultEntries: Int = 2_048,
    val maxResultBytes: Long = 2L * 1_024 * 1_024,
    val maxActiveOrders: Int = 4_096,
    val maxActiveBytes: Long = 2L * 1_024 * 1_024,
) {
    init {
        require(maxResultEntries > 0 && maxResultBytes > 0 && maxActiveOrders > 0 && maxActiveBytes > 0)
    }
}

class MatchingIntakeLimits(
    marketLimits: Map<MarketId, MarketMatchingIntakeLimits>,
    val maxResultEntries: Int = 4_096,
    val maxResultBytes: Long = 4L * 1_024 * 1_024,
    val maxActiveOrders: Int = 8_192,
    val maxActiveBytes: Long = 4L * 1_024 * 1_024,
    val maxSingleResultBytes: Long = 1L * 1_024 * 1_024,
    val maxResultEvents: Int = 1_024,
    val maxCandidateEvents: Int = 1_024,
) {
    val marketLimits: Map<MarketId, MarketMatchingIntakeLimits> = Collections.unmodifiableMap(LinkedHashMap(marketLimits))

    init {
        require(this.marketLimits.isNotEmpty())
        require(maxResultEntries > 0 && maxResultBytes > 0 && maxActiveOrders > 0 && maxActiveBytes > 0)
        require(maxSingleResultBytes > 0 && maxResultEvents in 1..1_000_000 && maxCandidateEvents in maxResultEvents..1_000_000)
    }

    override fun equals(other: Any?): Boolean =
        other is MatchingIntakeLimits && marketLimits == other.marketLimits && maxResultEntries == other.maxResultEntries &&
            maxResultBytes == other.maxResultBytes && maxActiveOrders == other.maxActiveOrders && maxActiveBytes == other.maxActiveBytes &&
            maxSingleResultBytes == other.maxSingleResultBytes && maxResultEvents == other.maxResultEvents &&
            maxCandidateEvents == other.maxCandidateEvents

    override fun hashCode(): Int =
        listOf(
            marketLimits,
            maxResultEntries,
            maxResultBytes,
            maxActiveOrders,
            maxActiveBytes,
            maxSingleResultBytes,
            maxResultEvents,
            maxCandidateEvents,
        ).hashCode()

    companion object {
        fun defaults(
            topology: TradingRoleTopology,
            declaration: TradingRoleDeclaration,
        ): MatchingIntakeLimits =
            MatchingIntakeLimits(
                topology.assignments.filter { it.matchingLineage == declaration.lineage }.associate {
                    it.marketId to
                        MarketMatchingIntakeLimits()
                },
            )
    }
}

/** 전체 배치와 원본 context를 고정한다. 담당 부분의 위치로 전역 ordinal을 바꾸지 않는다. */
class MatchingIntakeConfiguration(
    topology: TradingRoleTopology,
    val declaration: TradingRoleDeclaration,
    val limits: MatchingIntakeLimits = MatchingIntakeLimits.defaults(topology, declaration),
    val inputContractVersion: Int = 1,
    val queryRetention: QueryRetentionConfiguration? = null,
    val archiveQueryEnabled: Boolean = false,
) {
    val manifest: TradingClusterManifest = topology.fundsManifest
    val assignments: List<TradingMarketAssignment> =
        Collections.unmodifiableList(
            manifest.markets.map { context ->
                topology.assignments.single {
                    it.marketId ==
                        context.market.marketId
                }
            },
        )
    val markets: List<TradingMarketContext> =
        Collections.unmodifiableList(
            manifest.markets.filter { context ->
                assignments.any {
                    it.marketId == context.market.marketId &&
                        it.matchingLineage == declaration.lineage
                }
            },
        )
    private val streams =
        markets.associate { context ->
            val assignment = assignments.single { it.marketId == context.market.marketId }
            context.market.marketId to
                FundsDispatchStream(
                    manifest.lineage,
                    declaration.lineage,
                    context.market.marketId,
                    assignment.ownershipEpoch,
                    manifest.marketStreamVersion(context.market.marketId),
                )
        }
    private val resultStreams =
        streams.mapValues { (_, stream) ->
            MatchingResultStream(
                stream.matchingLineage,
                stream.fundsLineage,
                stream.marketId,
                stream.ownershipEpoch,
                stream.configurationVersion,
            )
        }
    val snapshotByteUpperBound: Long

    init {
        require(inputContractVersion in 1..2) { "unsupported matching input contract" }
        require(!archiveQueryEnabled || (inputContractVersion == 2 && queryRetention == null))
        topology.validate(declaration, TradingServiceRole.MATCHING)
        queryRetention?.let { query ->
            require(query.marketLimits.keys == manifest.markets.map { it.market.marketId }.toSet()) {
                "query limits must cover exactly the registered markets"
            }
            for (context in markets) {
                require(
                    limits.maxSingleResultBytes <= minOf(query.maxBytes, query.marketLimits.getValue(context.market.marketId).maxBytes),
                ) {
                    "query budget cannot retain the largest matching result"
                }
            }
        }
        require(limits.marketLimits.keys == streams.keys) { "matching limits must cover exactly the owned markets" }
        require(manifest.markets.size <= 128 && manifest.limits.maxIdentifierBytes >= 34)
        require(manifest.markets.size <= manifest.limits.maxMarkets)
        require(
            manifest.markets
                .flatMap { listOf(it.market.baseAssetId, it.market.quoteAssetId) }
                .distinct()
                .size <= manifest.limits.maxAssets,
        )
        for (context in manifest.markets) {
            require(context.feePolicySnapshot.productType == com.exchange.core.fee.FeeProductType.SPOT)
            require(':' !in context.market.baseAssetId.value && ':' !in context.market.quoteAssetId.value)
            for (text in listOf(context.market.marketId.value, context.market.baseAssetId.value, context.market.quoteAssetId.value)) {
                require(tradingTextBytes(text) <= manifest.limits.maxIdentifierBytes)
            }
        }
        var manifestBytes =
            120L + tradingTextBytes(manifest.algorithmId) + tradingTextBytes(manifest.executionArtifactSha256) +
                tradingTextBytes(manifest.schemaSha256)
        for (context in manifest.markets) {
            manifestBytes =
                Math.addExact(
                    manifestBytes,
                    68L + tradingTextBytes(context.market.marketId.value) +
                        tradingTextBytes(context.market.baseAssetId.value) + tradingTextBytes(context.market.quoteAssetId.value) +
                        tradingTextBytes(context.feePolicySnapshot.productType.name) +
                        tradingTextBytes(context.feePolicySnapshot.feeTier.name),
                )
        }
        require(manifestBytes <= 3_072L) { "matching manifest exceeds snapshot-v1 bound" }
        for (context in markets) {
            val local = limits.marketLimits.getValue(context.market.marketId)
            require(limits.maxSingleResultBytes <= minOf(limits.maxResultBytes, local.maxResultBytes))
            for (side in Side.entries) {
                val orderTypes = if (context.market.marketOrderProtectionBps == null) listOf(OrderType.LIMIT) else OrderType.entries
                for (orderType in orderTypes) {
                    val maximal = maximumInput(context, side, orderType)
                    val rejected =
                        MatchingResultEnvelope(
                            resultStream(context.market.marketId),
                            Long.MAX_VALUE,
                            maximal,
                            MatchingOutcome.NOT_EXECUTED,
                            MatchingNotExecutedReason.RESULT_TOO_LARGE,
                            Long.MAX_VALUE,
                            Long.MAX_VALUE,
                            emptyList(),
                            listOf(
                                MatchingOrderEffect(
                                    maximal,
                                    maximal.order.quantity,
                                    maximal.order.quantity,
                                    MatchingOrderDisposition.NOT_EXECUTED,
                                ),
                            ),
                        )
                    require(
                        rejected.canonicalBytes <= limits.maxSingleResultBytes,
                    ) { "matching result budget cannot retain the largest input rejection" }
                    require(!exceedsResultBudget(rejected)) { "settlement query budget cannot retain an empty result" }
                    if (inputContractVersion == 2 && orderType == OrderType.LIMIT) {
                        // GTD의 만료 시각을 가진 원문도 가장 큰 수동 취소와 독립 만료 결과에 들어갈 수 있어야 한다.
                        val target =
                            maximal.copy(
                                dispatchSequence = Long.MAX_VALUE - 1,
                                marketAdmissionSequence = Long.MAX_VALUE - 1,
                                order = maximal.order.copy(timeInForce = TimeInForce.GTD, expiresAtEpochMillis = 1L),
                            )
                        val cancellation =
                            target.copy(
                                dispatchSequence = Long.MAX_VALUE,
                                cancel =
                                    FundsCancelDispatch(
                                        TradingIdentifiers.cancel(manifest.lineage, Long.MAX_VALUE),
                                        RequestToken(target.order.userId, Int.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE),
                                        Long.MAX_VALUE,
                                        target.dispatchSequence,
                                    ),
                            )
                        val cancelled =
                            MatchingResultEnvelope(
                                resultStream(context.market.marketId),
                                Long.MAX_VALUE,
                                cancellation,
                                MatchingOutcome.CANCELLED,
                                null,
                                Long.MAX_VALUE - 1,
                                Long.MAX_VALUE,
                                listOf(
                                    OrderCancelled(
                                        target.order.marketId,
                                        Long.MAX_VALUE,
                                        target.order.orderId,
                                        target.order.userId,
                                        requireNotNull(target.order.quantity),
                                    ),
                                ),
                                listOf(
                                    MatchingOrderEffect(
                                        target,
                                        target.order.quantity,
                                        Quantity.ZERO,
                                        MatchingOrderDisposition.CANCELLED,
                                    ),
                                ),
                            )
                        require(cancelled.canonicalBytes <= limits.maxSingleResultBytes) {
                            "matching result budget cannot retain the largest cancellation"
                        }
                    }
                }
            }
        }
        snapshotByteUpperBound =
            try {
                Math.addExact(
                    256L * 1_024 + Math.multiplyExact(manifest.markets.size.toLong(), 16_384),
                    Math.addExact(
                        Math.multiplyExact(Math.addExact(limits.maxResultBytes, limits.maxActiveBytes), 8),
                        queryRetention?.let { Math.multiplyExact(it.maxBytes, 4L) } ?: 0L,
                    ),
                )
            } catch (failure: ArithmeticException) {
                throw IllegalArgumentException("matching snapshot bound overflow", failure)
            }
        require(snapshotByteUpperBound <= MAX_SNAPSHOT_BYTES) { "matching limits exceed snapshot bound" }
    }

    fun stream(marketId: MarketId): FundsDispatchStream = requireNotNull(streams[marketId]) { "unassigned matching market" }

    fun resultStream(marketId: MarketId): MatchingResultStream = requireNotNull(resultStreams[marketId]) { "unassigned matching market" }

    fun context(marketId: MarketId): TradingMarketContext = markets.single { it.market.marketId == marketId }

    fun queryResultCharge(result: MatchingResultEnvelope): Long {
        if (queryRetention?.capabilityVersion != 2) return result.canonicalBytes
        val credit = SettlementFact.creditBytes(result, result.input.context.market)
        return maxOf(result.canonicalBytes, credit)
    }

    internal fun exceedsResultBudget(result: MatchingResultEnvelope): Boolean {
        if (result.canonicalBytes > limits.maxSingleResultBytes) return true
        if (archiveQueryEnabled) return SettlementFact.creditBytes(result, result.input.context.market) > SettlementFact.MAX_CANONICAL_BYTES
        val query = queryRetention ?: return false
        if (query.capabilityVersion != 2) return false
        val credit = SettlementFact.creditBytes(result, result.input.context.market)
        val localLimit = query.marketLimits.getValue(result.stream.marketId).maxBytes
        return credit > minOf(query.maxBytes, localLimit, SettlementFact.MAX_CANONICAL_BYTES)
    }

    internal fun matches(stream: FundsDispatchStream): Boolean = streams[stream.marketId] == stream

    internal fun matches(stream: MatchingResultStream): Boolean =
        streams[stream.marketId]?.let { resultStream(stream.marketId) == stream } == true

    private fun maximumInput(
        context: TradingMarketContext,
        side: Side,
        orderType: OrderType = OrderType.LIMIT,
    ): FundsOrderDispatch {
        val order =
            OrderAdmissionInput(
                context.market.marketId,
                TradingIdentifiers.order(manifest.lineage, Long.MAX_VALUE),
                UserId("u".repeat(manifest.limits.maxIdentifierBytes)),
                side,
                orderType,
                if (orderType == OrderType.LIMIT) TimeInForce.GTC else TimeInForce.IOC,
                if (orderType == OrderType.LIMIT) {
                    com.exchange.core.common
                        .Price(context.market.priceTick)
                } else {
                    null
                },
                if (orderType == OrderType.MARKET && side == Side.BUY) null else Quantity(context.market.quantityStep),
                if (orderType == OrderType.MARKET && side == Side.BUY) Amount(1) else null,
            )
        // charge는 값의 폭만 보므로 합법 숫자 중 가장 작은 예약으로 최대 문자열 원본을 구성한다.
        val requirement =
            MatchingInputValidation.reservationCalculator
                .calculate(
                    context.market,
                    order.side,
                    order.price,
                    order.quantity,
                    context.feePolicySnapshot,
                    order.orderType,
                    order.quoteBudget,
                )
        val reservation =
            OrderReservation.create(
                order.marketId,
                order.orderId,
                order.userId,
                order.side,
                order.price,
                order.quantity,
                requirement,
                context.feePolicySnapshot,
                orderType = order.orderType,
                quoteBudget = order.quoteBudget,
            )
        return FundsOrderDispatch(
            stream(order.marketId),
            Long.MAX_VALUE,
            Long.MAX_VALUE,
            Long.MAX_VALUE,
            order,
            reservation,
            context,
            inputContractVersion = inputContractVersion,
        )
    }

    override fun equals(other: Any?): Boolean =
        other is MatchingIntakeConfiguration && manifest == other.manifest && assignments == other.assignments && limits == other.limits &&
            declaration.serviceRole == other.declaration.serviceRole && declaration.lineage == other.declaration.lineage &&
            declaration.configurationVersion == other.declaration.configurationVersion &&
            declaration.markets == other.declaration.markets &&
            declaration.ownershipEpochs == other.declaration.ownershipEpochs && inputContractVersion == other.inputContractVersion &&
            queryRetention == other.queryRetention && archiveQueryEnabled == other.archiveQueryEnabled

    override fun hashCode(): Int =
        listOf(
            manifest,
            assignments,
            limits,
            declaration.lineage,
            declaration.markets,
            declaration.ownershipEpochs,
            inputContractVersion,
            queryRetention,
            archiveQueryEnabled,
        ).hashCode()

    companion object {
        const val MAX_SNAPSHOT_BYTES: Long = 128L * 1_024 * 1_024
    }
}

enum class MatchingResultDirection { MATCHING_TO_FUNDS }

data class MatchingResultStream(
    val matchingLineage: ClusterLineage,
    val fundsLineage: ClusterLineage,
    val marketId: MarketId,
    val ownershipEpoch: Long,
    val configurationVersion: Long,
) {
    val direction: MatchingResultDirection get() = MatchingResultDirection.MATCHING_TO_FUNDS

    init {
        require(matchingLineage != fundsLineage && ownershipEpoch > 0 && configurationVersion > 0)
    }

    @Volatile private var cachedFixedResultTextBytes = 0L

    internal fun fixedResultTextBytes(): Long {
        val cached = cachedFixedResultTextBytes
        if (cached != 0L) return cached
        val marketBytes = tradingTextBytes(marketId.value)
        // The market is charged both on its own and inside resultId. Both fields have a size prefix.
        // Of resultId, all but the format version and result sequence are fixed for this stream.
        val bytes =
            2L * (Int.SIZE_BYTES.toLong() + marketBytes) + 9L + // 'M' and eight ':' separators
                matchingLineage.high.decimalWidth() + matchingLineage.low.decimalWidth() +
                fundsLineage.high.decimalWidth() + fundsLineage.low.decimalWidth() +
                ownershipEpoch.decimalWidth() + configurationVersion.decimalWidth()
        cachedFixedResultTextBytes = bytes
        return bytes
    }
}

private fun Long.decimalWidth(): Int {
    // Count in the negative range so Long.MIN_VALUE never has to be negated.
    var remaining = if (this > 0L) -this else this
    var width = if (this < 0L) 2 else 1
    while (remaining <= -10L) {
        remaining /= 10L
        width++
    }
    return width
}

enum class MatchingOutcome { MATCHED, NOT_EXECUTED, CANCELLED, CANCEL_REJECTED, EXPIRED }

enum class MatchingNotExecutedReason { ACTIVE_ORDER_LIMIT, RESULT_TOO_LARGE, EXPIRED }

enum class MatchingOrderDisposition {
    RESTING,
    TERMINAL,
    NOT_EXECUTED,
    CANCELLED,
    MARKET_TERMINATED,
    IOC_TERMINATED,
    FOK_TERMINATED,
    EXPIRED,
}

data class MatchingOrderEffect(
    val origin: FundsOrderDispatch,
    val beforeQuantity: Quantity?,
    val afterQuantity: Quantity?,
    val disposition: MatchingOrderDisposition,
) {
    val orderId: OrderId get() = origin.order.orderId
    val userId: UserId get() = origin.order.userId
    val side: com.exchange.core.order.Side get() = origin.order.side
}

/** 신규의 대기·최종 거절과 취소의 성공·거절도 모두 완결된 전달 결과다. */
class MatchingResultEnvelope(
    val stream: MatchingResultStream,
    val resultSequence: Long,
    val input: FundsOrderDispatch,
    val outcome: MatchingOutcome,
    val reason: MatchingNotExecutedReason?,
    val engineSequenceBefore: Long,
    val engineSequenceAfter: Long,
    events: List<MatchingEvent>,
    effects: List<MatchingOrderEffect>,
    val expiredAtEpochMillis: Long? = null,
) {
    val events: List<MatchingEvent> = Collections.unmodifiableList(events.toList())
    val effects: List<MatchingOrderEffect> = Collections.unmodifiableList(effects.toList())
    val formatVersion: Int get() = input.inputContractVersion
    val dispatchedInput: FundsOrderDispatch? get() = input.takeUnless { outcome == MatchingOutcome.EXPIRED }
    val eventCount: Int get() = events.size
    val resultId: String get() =
        "M$formatVersion:${stream.matchingLineage.high}:${stream.matchingLineage.low}:" +
            "${stream.fundsLineage.high}:${stream.fundsLineage.low}:${stream.marketId.value}:" +
            "${stream.ownershipEpoch}:${stream.configurationVersion}:$resultSequence"

    // 같은 불변 결과를 서비스와 전달 작업이 읽는다. 계산된 크기만 공유한다.
    @Volatile
    private var cachedCanonicalBytes = 0L

    val canonicalBytes: Long
        get() {
            val cached = cachedCanonicalBytes
            if (cached != 0L) return cached
            val bytes = MatchingResultCharge.result(this)
            cachedCanonicalBytes = bytes
            return bytes
        }

    override fun equals(other: Any?): Boolean =
        other is MatchingResultEnvelope && stream == other.stream && resultSequence == other.resultSequence &&
            input == other.input && outcome == other.outcome && reason == other.reason &&
            engineSequenceBefore == other.engineSequenceBefore &&
            engineSequenceAfter == other.engineSequenceAfter && events == other.events && effects == other.effects &&
            expiredAtEpochMillis == other.expiredAtEpochMillis

    override fun hashCode(): Int =
        listOf(
            stream,
            resultSequence,
            input,
            outcome,
            reason,
            engineSequenceBefore,
            engineSequenceAfter,
            events,
            effects,
            expiredAtEpochMillis,
        ).hashCode()
}

/** 원본을 공유해도 보존 의무마다 같은 논리 바이트를 따로 센다. 기존 v1 charge는 유지한다. */
object MatchingResultCharge {
    internal const val RESULT_FIXED_BYTES = 104L
    private const val EFFECT_FIXED_BYTES = 20L
    private val fixtureResultIdSizeWithoutString = java.lang.Boolean.getBoolean("exchange.benchmark.result-id-size-without-string")

    fun active(input: FundsOrderDispatch): Long = input.dispatchCanonicalBytes

    fun effect(effect: MatchingOrderEffect): Long = Math.addExact(EFFECT_FIXED_BYTES, effect.origin.dispatchCanonicalBytes)

    fun result(result: MatchingResultEnvelope): Long = this.result(result, fixtureResultIdSizeWithoutString)

    internal fun result(
        result: MatchingResultEnvelope,
        sizeResultIdWithoutString: Boolean,
    ): Long {
        // format/stream(두 lineage·epoch·version·direction)/seq/outcome/reason/범위/count/list 길이.
        val expiryBytes = if (result.expiredAtEpochMillis == null) 0L else Long.SIZE_BYTES.toLong()
        val textBytes =
            if (sizeResultIdWithoutString) {
                result.stream.fixedResultTextBytes() + result.formatVersion.toLong().decimalWidth() + result.resultSequence.decimalWidth()
            } else {
                text(result.stream.marketId.value) + text(result.resultId)
            }
        val headerBytes = RESULT_FIXED_BYTES + textBytes + expiryBytes
        val inputBytes = result.input.dispatchCanonicalBytes
        var bytes = Math.addExact(headerBytes, inputBytes)
        for (event in result.events) bytes = Math.addExact(bytes, event(event))
        for (effect in result.effects) {
            val originBytes = if (effect.origin === result.input) inputBytes else effect.origin.dispatchCanonicalBytes
            bytes = Math.addExact(bytes, Math.addExact(EFFECT_FIXED_BYTES, originBytes))
        }
        return bytes
    }

    fun event(event: MatchingEvent): Long =
        when (event) {
            is TradeExecuted -> {
                36L + text(event.marketId.value) + text(event.makerOrderId.value) + text(event.takerOrderId.value) +
                    text(event.makerUserId.value) +
                    text(event.takerUserId.value)
            }

            is OrderEnteredBook -> {
                32L + text(event.marketId.value) + text(event.orderId.value) + text(event.userId.value)
            }

            is OrderCancelled -> {
                20L + text(event.marketId.value) + text(event.orderId.value) + text(event.userId.value)
            }

            is MarketOrderTerminated -> {
                88L + text(event.marketId.value) + text(event.orderId.value) + text(event.userId.value)
            }

            is LimitOrderTerminated -> {
                32L + text(event.marketId.value) + text(event.orderId.value)
            }

            is OrderCancelRejected -> {
                12L + text(event.marketId.value) + text(event.orderId.value) + text(event.userId.value) + text(event.reason)
            }
        }

    private fun text(value: String): Long = 4L + tradingTextBytes(value)
}

enum class MatchingIntakeStatus {
    APPLIED,
    DUPLICATE,
    PRUNED,
    CONTENT_CONFLICT,
    GAP,
    BUSY,
    INVALID_STREAM,
    INVALID_INPUT,
    SEQUENCE_EXHAUSTED,
}

data class MatchingIntakeReply(
    val status: MatchingIntakeStatus,
    val result: MatchingResultEnvelope? = null,
    val ack: FundsMatchingAppliedAck? = null,
    val expectedSequence: Long? = null,
    val expirations: List<MatchingResultEnvelope> = emptyList(),
)

enum class MatchingResultReadStatus { BATCH, PRUNED, INVALID_QUERY, INVALID_STREAM, BATCH_TOO_SMALL }

class MatchingResultRead(
    val status: MatchingResultReadStatus,
    entries: List<MatchingResultEnvelope> = emptyList(),
    val fundsSettledThrough: Long = 0,
    val resultIssued: Long = 0,
    val requiredBytes: Long = 0,
    val nextSequence: Long? = null,
) {
    val entries: List<MatchingResultEnvelope> = Collections.unmodifiableList(entries.toList())
}

data class MatchingFundsSettledAck(
    val stream: MatchingResultStream,
    val through: Long,
    val context: TradingMarketContext,
)

enum class MatchingResultAckStatus { ACKNOWLEDGED, INVALID_STREAM, INVALID_POLICY, INVALID_SEQUENCE, FUTURE_ACK }

data class MatchingResultAck(
    val status: MatchingResultAckStatus,
    val fundsSettledThrough: Long,
)

class MatchingStreamRecovery(
    val stream: FundsDispatchStream,
    val appliedThrough: Long,
    val lastSourceAdmissionSequence: Long,
    val resultIssued: Long,
    val fundsSettledThrough: Long,
    val settledEngineSequence: Long,
    outstanding: List<MatchingResultEnvelope>,
    val resultBytes: Long,
    val activeOrders: Int,
    val activeBytes: Long,
    val lastSourceMarketAdmissionSequence: Long = appliedThrough,
    val settledDispatchThrough: Long = fundsSettledThrough,
) {
    val outstanding: List<MatchingResultEnvelope> = Collections.unmodifiableList(outstanding.toList())
}

class MatchingRoleRecoveryState(
    val configuration: MatchingIntakeConfiguration,
    val lifecycle: TradingLifecycle,
    val matching: MatchingCheckpoint,
    active: List<FundsOrderDispatch>,
    streams: List<MatchingStreamRecovery>,
    val resultEntries: Int,
    val resultBytes: Long,
    val activeOrders: Int,
    val activeBytes: Long,
    queryResults: Map<MarketId, QueryFactsRecovery<MatchingResultEnvelope>> = emptyMap(),
    val lastMatchingTimeEpochMillis: Long = 0L,
) {
    val queryResults: Map<MarketId, QueryFactsRecovery<MatchingResultEnvelope>> = Collections.unmodifiableMap(LinkedHashMap(queryResults))
    val active: List<FundsOrderDispatch> = Collections.unmodifiableList(active.toList())
    val streams: List<MatchingStreamRecovery> = Collections.unmodifiableList(streams.toList())
}
