package com.exchange.core.api.trading.infrastructure.aeron.configuration

import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCommand
import com.exchange.core.trading.protocol.result.MatchingFundsSettledAck

data class MatchingResultDeliveryLimits(
    val maxReadEntries: Int = 8,
    val maxReadBytes: Long = 2L * 1_024 * 1_024,
    val maxInFlightEntries: Int = 8,
    val maxInFlightBytes: Long = 4L * 1_024 * 1_024,
    val ackBatchSize: Int = 16,
    val ackDelayNs: Long = 2_000_000,
    val attemptTimeoutNs: Long = 3_000_000_000,
    val reconnectDelayNs: Long = 50_000_000,
    val busyMinDelayNs: Long = 1_000_000,
    val busyMaxDelayNs: Long = 20_000_000,
    val keepAliveNs: Long = 500_000_000,
    val shutdownTimeoutMs: Long = 5_000,
) {
    init {
        require(maxReadEntries in 1..SplitResultDeliveryCodec.MAX_COMPACT_BATCH_ENTRIES && maxReadBytes in 1..2L * 1_024 * 1_024)
        require(maxInFlightEntries in 1..1_024 && maxInFlightBytes in 1..4L * 1_024 * 1_024)
        require(ackBatchSize in 1..16 && ackDelayNs in 1..2_000_000)
        require(attemptTimeoutNs in 1..3_000_000_000 && reconnectDelayNs in 1..50_000_000)
        require(busyMinDelayNs > 0 && busyMaxDelayNs in busyMinDelayNs..20_000_000)
        require(keepAliveNs > 0 && keepAliveNs < attemptTimeoutNs && shutdownTimeoutMs in 1..5_000)
    }

    /** 자원 생성 전에 조회 한 건과 ACK 제어 공간까지 수용 가능한지 검사한다. */
    fun requireCompatible(configuration: SplitTradingConfiguration) {
        require(maxReadBytes >= configuration.matchingLimits.maxSingleResultBytes) { "단일 정상 결과를 조회할 공간이 필요합니다" }
        val maximum =
            SplitResultDeliveryCodec.maximumResultFrameBytes(
                configuration.matchingLimits.maxSingleResultBytes,
                configuration.matchingLimits.maxResultEvents,
                configuration.inputContractVersion,
            )
        require(maximum <= SplitResultDeliveryCodec.MAX_MESSAGE_BYTES)
        require(Math.addExact(maximum, controlReserve(configuration)) <= maxInFlightBytes) {
            "단일 정상 결과와 정산 ACK 제어 공간을 함께 보관해야 합니다"
        }
    }

    fun controlReserve(configuration: SplitTradingConfiguration): Long {
        val codec = SplitResultDeliveryCodec(configuration.inputContractVersion)
        val contexts = configuration.matchingConfiguration.markets
        val ack =
            contexts.maxOf { context ->
                codec
                    .encode(
                        Long.MAX_VALUE,
                        SplitResultDeliveryCommand.RecordAck(
                            MatchingFundsSettledAck(
                                configuration.matchingConfiguration.resultStream(context.market.marketId),
                                Long.MAX_VALUE,
                                context,
                            ),
                        ),
                    ).size
            }
        val progress =
            contexts.maxOf { context ->
                codec
                    .encode(
                        Long.MAX_VALUE,
                        SplitResultDeliveryCommand.Progress(
                            configuration.matchingConfiguration.resultStream(context.market.marketId),
                            context,
                        ),
                    ).size
            }
        return 2L * codec.encode(Long.MAX_VALUE, SplitResultDeliveryCommand.DescribePeer).size + ack + progress
    }
}
