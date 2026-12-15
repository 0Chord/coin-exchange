package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.trading.application.port.OrderQueryMarketActivation
import com.exchange.core.api.trading.infrastructure.codec.SplitBatchCompression
import com.exchange.core.api.trading.infrastructure.codec.SplitOrderDeliveryCodec
import com.exchange.core.api.trading.infrastructure.codec.SplitOrderDeliveryCommand
import com.exchange.core.api.trading.infrastructure.codec.SplitResultDeliveryCodec
import com.exchange.core.api.trading.infrastructure.history.FundsRoleSnapshotCodec
import com.exchange.core.api.trading.infrastructure.history.MatchingRoleSnapshotCodec
import com.exchange.core.fee.TradingFeeCalculator
import com.exchange.core.fee.TradingFeeReserveCalculator
import com.exchange.core.order.reservation.OrderReservationCalculator
import com.exchange.core.order.settlement.OrderFillSettlementCalculator
import com.exchange.core.trading.admission.OrderAdmissionCalculator
import com.exchange.core.trading.funding.BoundedFundingState
import com.exchange.core.trading.funding.ledger.FundsLedgerRecovery
import com.exchange.core.trading.funding.state.FundsArchiveFacts
import com.exchange.core.trading.funding.state.FundsResultLimits
import com.exchange.core.trading.history.query.QueryRetentionConfiguration
import com.exchange.core.trading.history.query.QueryRetentionLimits
import com.exchange.core.trading.matching.ReservedMatchingState
import com.exchange.core.trading.protocol.MatchingIntakeConfiguration
import com.exchange.core.trading.protocol.MatchingIntakeLimits
import com.exchange.core.trading.protocol.dispatch.FundsDispatchConfiguration
import com.exchange.core.trading.protocol.dispatch.FundsDispatchLimits
import com.exchange.core.trading.protocol.dispatch.FundsMatchingAppliedAck
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingRoleDeclaration
import com.exchange.core.trading.request.topology.TradingRoleTopology
import com.exchange.core.trading.request.topology.TradingServiceRole
import com.exchange.core.trading.runtime.TradingRoleAssembly
import com.exchange.core.trading.settlement.OrderSettlementCalculator
import com.exchange.core.trading.settlement.SettlementLedgerTransactions
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.MessageDigest
import java.util.Collections

/** 개발용 고정 배치와 한도를 양쪽 역할 및 복구 기록에 같은 바이트로 결속한다. */
internal class SplitTradingConfiguration(
    val topology: TradingRoleTopology,
    val fundsDeclaration: TradingRoleDeclaration,
    val matchingDeclaration: TradingRoleDeclaration,
    val dispatchLimits: FundsDispatchLimits = FundsDispatchLimits.defaults(topology.fundsManifest),
    val matchingLimits: MatchingIntakeLimits = MatchingIntakeLimits.defaults(topology, matchingDeclaration),
    val resultLimits: FundsResultLimits = FundsResultLimits(),
    val deliveryLimits: FundsOrderDeliveryLimits = FundsOrderDeliveryLimits(),
    val resultDeliveryLimits: MatchingResultDeliveryLimits = MatchingResultDeliveryLimits(),
    val inputContractVersion: Int = 1,
    matchingDeclarations: List<TradingRoleDeclaration> = listOf(matchingDeclaration),
    matchingLimitsByLineage: Map<ClusterLineage, MatchingIntakeLimits> =
        matchingDeclarations.associate { declaration ->
            declaration.lineage to
                if (declaration.lineage ==
                    matchingDeclaration.lineage
                ) {
                    matchingLimits
                } else {
                    MatchingIntakeLimits.defaults(topology, declaration)
                }
        },
    val queryRetention: QueryRetentionConfiguration? = null,
    val transferBatchEnabled: Boolean = false,
    val archiveQueryEnabled: Boolean = false,
    val resultBatchCompressionEnabled: Boolean = false,
    val compactResultBatchEnabled: Boolean = false,
    val directResultReads: Boolean = false,
    val dispatchBatchCompressionEnabled: Boolean = false,
    val compactMarketBatchesEnabled: Boolean = false,
    val compactLimitDispatchEnabled: Boolean = false,
    val compactGtcResult32Enabled: Boolean = false,
    val compactGtcAdmission64Enabled: Boolean = false,
    val previousConfiguration: SplitTradingConfiguration? = null,
) {
    val matchingDeclarations: List<TradingRoleDeclaration> =
        Collections.unmodifiableList(matchingDeclarations.sortedWith(compareBy({ it.lineage.high }, { it.lineage.low })))
    val matchingLimitsByLineage: Map<ClusterLineage, MatchingIntakeLimits> =
        Collections.unmodifiableMap(LinkedHashMap(matchingLimitsByLineage))
    val genesisConfiguration: SplitTradingConfiguration get() = previousConfiguration?.genesisConfiguration ?: this
    val fundsLineage get() = topology.fundsManifest.lineage
    val matchingLineage get() = matchingDeclaration.lineage
    val dispatchConfiguration = FundsDispatchConfiguration(topology, dispatchLimits, inputContractVersion, queryRetention)
    val matchingConfiguration =
        MatchingIntakeConfiguration(
            topology,
            matchingDeclaration,
            matchingLimits,
            inputContractVersion,
            queryRetention,
            archiveQueryEnabled,
        )
    val recoveryLedgerConfigured = queryRetention?.capabilityVersion == 2 && topology.fundsManifest.markets.size == 1
    val topologySha256: String
    val resultTopologySha256: String

    fun orderQueryMarketActivation(): OrderQueryMarketActivation? {
        val previous = previousConfiguration ?: return null
        val genesis = genesisConfiguration.topology.fundsManifest
        val requiredPreviousAssetScales =
            genesis.markets
                .map { it.market.quoteAssetId }
                .filterNot(genesis.assetScales::containsKey)
                .map { it.value }
                .toSet()
        return OrderQueryMarketActivation(
            previousSourceIdentities = generateSequence(previous) { it.previousConfiguration }.map { it.topologySha256 }.toSet(),
            requiredPreviousAssetScales = requiredPreviousAssetScales,
            assetScales = topology.fundsManifest.assetScales.mapKeys { it.key.value },
        )
    }

    /** 자기 담당만 고르되 전체 배치·한도·공통 지문은 모든 노드에 보존한다. */
    fun forMatching(lineage: ClusterLineage): SplitTradingConfiguration {
        val declaration = matchingDeclarations.single { it.lineage == lineage }
        return SplitTradingConfiguration(
            topology,
            fundsDeclaration,
            declaration,
            dispatchLimits,
            matchingLimitsByLineage.getValue(lineage),
            resultLimits,
            deliveryLimits,
            resultDeliveryLimits,
            inputContractVersion,
            matchingDeclarations,
            matchingLimitsByLineage,
            queryRetention,
            transferBatchEnabled,
            archiveQueryEnabled,
            resultBatchCompressionEnabled,
            compactResultBatchEnabled,
            directResultReads,
            dispatchBatchCompressionEnabled,
            compactMarketBatchesEnabled,
            compactLimitDispatchEnabled,
            compactGtcResult32Enabled,
            compactGtcAdmission64Enabled,
            previousConfiguration?.forMatching(lineage),
        )
    }

    /** 담당별 worker의 합계가 기존 공통 조회·송신 상한을 넘지 않도록 나눈다. */
    fun orderDeliveryLimits(): FundsOrderDeliveryLimits {
        val owners = matchingDeclarations.size
        if (owners == 1) return deliveryLimits
        require(owners in 1..2) { "매칭 담당은 1~2개만 지원합니다" }
        return deliveryLimits.copy(
            maxReadEntries = deliveryLimits.maxReadEntries / owners,
            maxReadBytes = deliveryLimits.maxReadBytes / owners,
            maxInFlightEntries = deliveryLimits.maxInFlightEntries / owners,
            maxInFlightBytes = deliveryLimits.maxInFlightBytes / owners,
        )
    }

    /** 단일 담당의 기존 창은 유지하고 복수 담당 worker는 자기 ACK·연결 제어 공간을 남긴다. */
    fun orderDeliveryControlReserve(): Long = if (matchingDeclarations.size == 1) 0 else orderDeliveryControlReserve(matchingLineage)

    private fun orderDeliveryControlReserve(lineage: ClusterLineage): Long {
        val codec = SplitOrderDeliveryCodec(inputContractVersion)
        val maximumAck =
            topology.fundsManifest.markets
                .filter { dispatchConfiguration.stream(it.market.marketId).matchingLineage == lineage }
                .maxOf { context ->
                    codec
                        .encode(
                            Long.MAX_VALUE,
                            SplitOrderDeliveryCommand.RecordAck(
                                FundsMatchingAppliedAck(dispatchConfiguration.stream(context.market.marketId), Long.MAX_VALUE, context),
                            ),
                        ).size
                }
        return 2L * codec.encode(Long.MAX_VALUE, SplitOrderDeliveryCommand.DescribePeer).size + maximumAck
    }

    init {
        require(!transferBatchEnabled || inputContractVersion == 2) { "전송 배치는 입력 계약 2가 필요합니다" }
        require(!resultBatchCompressionEnabled || inputContractVersion == 2) { "결과 배치 압축은 입력 계약 2가 필요합니다" }
        require(!dispatchBatchCompressionEnabled || transferBatchEnabled) { "주문 배치 압축은 전송 배치가 필요합니다" }
        require(!compactResultBatchEnabled || transferBatchEnabled) { "압축 정산 형식은 전송 배치가 필요합니다" }
        require(!compactGtcAdmission64Enabled || inputContractVersion == 2) { "64건 GTC 접수에는 입력 계약 2가 필요합니다" }
        require(!compactGtcResult32Enabled || compactResultBatchEnabled) { "32건 GTC 묶음에는 압축 정산 설정이 필요합니다" }
        require(!compactMarketBatchesEnabled || compactResultBatchEnabled) { "시장가 묶음 전송에는 압축 정산 설정이 필요합니다" }
        require(!compactLimitDispatchEnabled || transferBatchEnabled) { "지정가 묶음 형식은 전송 배치가 필요합니다" }
        require(compactResultBatchEnabled || resultDeliveryLimits.maxReadEntries <= SplitResultDeliveryCodec.MAX_BATCH_ENTRIES) {
            "64건을 넘는 결과 조회는 압축 정산 형식이 필요합니다"
        }
        require(!directResultReads || (matchingDeclarations.size == 1 && topology.fundsManifest.markets.size == 1)) {
            "결과 직접 읽기는 단일 마켓에서 사용합니다"
        }
        if (archiveQueryEnabled) {
            require(inputContractVersion == 2 && queryRetention == null) {
                "Archive 조회는 입력 계약 2에서 실시간 원본 보관 없이 사용합니다"
            }
        }
        validateRoleAssembly()
        previousConfiguration?.let(::requireAppendOnlyActivation)
            ?: require(topology.fundsManifest.configurationMarkets.size == 1) { "마켓 구성 이력에 선행 증명이 필요합니다" }
        topologySha256 = sha256(orderDeliveryConfigurationBytes())
        resultTopologySha256 = sha256(resultDeliveryConfigurationBytes())
    }

    private fun requireAppendOnlyActivation(previous: SplitTradingConfiguration) {
        val before = previous.topology.fundsManifest
        val after = topology.fundsManifest
        require(archiveQueryEnabled && previous.archiveQueryEnabled) { "마켓 추가에는 Archive 조회 구성이 필요합니다" }
        require(before.lineage == after.lineage && before.algorithmId == after.algorithmId)
        require(before.executionArtifactSha256 == after.executionArtifactSha256 && before.schemaSha256 == after.schemaSha256)
        require(after.configurationVersion > before.configurationVersion && after.markets.size > before.markets.size)
        require(after.markets.take(before.markets.size) == before.markets) { "기존 마켓 설정·순서를 변경할 수 없습니다" }
        require(
            after.configurationMarkets.entries
                .toList()
                .dropLast(1)
                .associate { it.toPair() } == before.configurationMarkets,
        ) {
            "선행 거래 구성 이력이 다릅니다"
        }
        val marketPairs = after.markets.map { it.market.baseAssetId to it.market.quoteAssetId }
        require(marketPairs.distinct().size == marketPairs.size) { "중복 거래쌍을 활성화할 수 없습니다" }
        require(before.assetScales.all { (asset, scale) -> after.assetScales[asset] == scale })
        require(after.markets.all { it.market.quoteAssetId in after.assetScales }) { "거래 자산의 소수 자릿수가 필요합니다" }
        require(before.limits.copy(maxMarkets = after.limits.maxMarkets, maxAssets = after.limits.maxAssets) == after.limits)
        require(after.limits.maxMarkets >= before.limits.maxMarkets && after.limits.maxAssets >= before.limits.maxAssets)
        require(previous.matchingDeclarations.map { it.lineage } == matchingDeclarations.map { it.lineage }) {
            "마켓 추가는 기존 매칭 담당에서 실행해야 합니다"
        }
        require(previous.topology.assignments.all { it in topology.assignments }) { "기존 매칭 담당이나 소유 epoch가 다릅니다" }
        require(previous.inputContractVersion == inputContractVersion)
        require(
            previous.resultLimits == resultLimits && previous.deliveryLimits == deliveryLimits &&
                previous.resultDeliveryLimits == resultDeliveryLimits,
        )
        require(
            previous.dispatchLimits.marketLimits.all { (market, limit) -> dispatchLimits.marketLimits[market] == limit } &&
                previous.dispatchLimits.maxDispatchEntries == dispatchLimits.maxDispatchEntries &&
                previous.dispatchLimits.maxDispatchBytes == dispatchLimits.maxDispatchBytes &&
                previous.dispatchLimits.maxActiveOrders == dispatchLimits.maxActiveOrders &&
                previous.dispatchLimits.maxActiveBytes == dispatchLimits.maxActiveBytes,
        )
        require(
            previous.matchingLimitsByLineage.all { (lineage, beforeLimits) ->
                val afterLimits = matchingLimitsByLineage.getValue(lineage)
                beforeLimits.marketLimits.all { (market, limit) -> afterLimits.marketLimits[market] == limit } &&
                    beforeLimits.maxResultEntries == afterLimits.maxResultEntries &&
                    beforeLimits.maxResultBytes == afterLimits.maxResultBytes &&
                    beforeLimits.maxActiveOrders == afterLimits.maxActiveOrders &&
                    beforeLimits.maxActiveBytes == afterLimits.maxActiveBytes &&
                    beforeLimits.maxSingleResultBytes == afterLimits.maxSingleResultBytes &&
                    beforeLimits.maxResultEvents == afterLimits.maxResultEvents &&
                    beforeLimits.maxCandidateEvents == afterLimits.maxCandidateEvents
            },
        )
        require(
            previous.transferBatchEnabled == transferBatchEnabled && previous.directResultReads == directResultReads &&
                previous.resultBatchCompressionEnabled == resultBatchCompressionEnabled &&
                previous.compactResultBatchEnabled == compactResultBatchEnabled &&
                previous.dispatchBatchCompressionEnabled == dispatchBatchCompressionEnabled &&
                previous.compactMarketBatchesEnabled == compactMarketBatchesEnabled &&
                previous.compactLimitDispatchEnabled == compactLimitDispatchEnabled &&
                previous.compactGtcResult32Enabled == compactGtcResult32Enabled &&
                previous.compactGtcAdmission64Enabled == compactGtcAdmission64Enabled,
        ) {
            "마켓 추가 중 거래·정산 전송 형식을 바꿀 수 없습니다"
        }
    }

    /** 취소는 결과의 자금 반영까지 이어지는 명시적 양방향 실행에서만 활성화한다. */
    fun requireTransportCompatible(resultDeliveryEnabled: Boolean = false) {
        require(inputContractVersion == 1 || resultDeliveryEnabled) { "취소 입력 계약은 양방향 정산 개발 모드가 필요합니다" }
    }

    /** 기존 한 방향 실행의 한도를 바꾸지 않고 새 양방향 모드만 자원 생성 전에 검사한다. */
    fun requireResultDeliveryCompatible() {
        for (declaration in matchingDeclarations) {
            val selected = if (declaration.lineage == matchingLineage) this else forMatching(declaration.lineage)
            resultLimits.requireCompatible(selected.matchingLimits)
            require(resultDeliveryLimits.maxReadBytes >= selected.matchingLimits.maxSingleResultBytes) { "단일 최대 결과를 조회할 공간이 필요합니다" }
            require(
                SplitResultDeliveryCodec.maximumResultFrameBytes(
                    selected.matchingLimits.maxSingleResultBytes,
                    selected.matchingLimits.maxResultEvents,
                    inputContractVersion,
                ) <= SplitResultDeliveryCodec.MAX_MESSAGE_BYTES,
            ) { "허용된 전체 결과가 전송 한도를 넘습니다" }
            resultDeliveryLimits.requireCompatible(selected)
        }
    }

    fun funds(
        persistRecoveryLedger: Boolean = false,
        archiveFacts: FundsArchiveFacts? = null,
        directDispatchReads: Boolean = false,
    ): BoundedFundingState =
        TradingRoleAssembly.funds(
            topology,
            fundsDeclaration,
            OrderAdmissionCalculator(reservations()),
            dispatchLimits,
            resultLimits,
            inputContractVersion,
            queryRetention,
            persistRecoveryLedger = persistRecoveryLedger,
            archiveFacts = archiveFacts,
            directDispatchReads = directDispatchReads,
        )

    fun matching(): ReservedMatchingState =
        TradingRoleAssembly.reservedMatching(
            topology,
            matchingDeclaration,
            matchingLimits,
            inputContractVersion,
            queryRetention,
            archiveQueryEnabled,
        )

    fun settlementCalculator(reuseSettlementPostings: Boolean = false): OrderSettlementCalculator {
        val fees = TradingFeeReserveCalculator()
        return OrderSettlementCalculator(
            OrderFillSettlementCalculator(TradingFeeCalculator(), fees),
            reservations(),
            fees,
            SettlementLedgerTransactions(reusePostingLists = reuseSettlementPostings),
        )
    }

    private fun validateRoleAssembly() {
        require(fundsDeclaration.serviceRole == TradingServiceRole.FUNDS)
        require(matchingDeclaration.serviceRole == TradingServiceRole.MATCHING)
        require(matchingDeclarations.size in 1..2) { "매칭 담당은 1~2개만 지원합니다" }
        val lineages = matchingDeclarations.map { it.lineage }
        require(lineages.distinct().size == lineages.size) { "중복 매칭 담당 선언입니다" }
        require(lineages.toSet() == topology.assignments.map { it.matchingLineage }.toSet()) { "전체 배치와 매칭 담당 선언이 다릅니다" }
        require(matchingLineage in lineages) { "자기 매칭 담당이 전체 선언에 없습니다" }
        require(matchingLimitsByLineage.keys == lineages.toSet()) { "매칭 한도는 전체 담당을 정확히 포함해야 합니다" }
        require(matchingLimits == matchingLimitsByLineage.getValue(matchingLineage)) { "자기 매칭 한도가 전체 구성과 다릅니다" }
        // declaration의 전체 context와 담당 세대는 기존 역할 조립 검사를 그대로 통과해야 한다.
        funds(persistRecoveryLedger = recoveryLedgerConfigured)
        matching()
        for (declaration in matchingDeclarations) {
            val limits = matchingLimitsByLineage.getValue(declaration.lineage)
            TradingRoleAssembly.reservedMatching(topology, declaration, limits, inputContractVersion, queryRetention, archiveQueryEnabled)
            resultLimits.requireCompatible(limits)
        }
        // FundsDispatchCharge의 고정245byte와 최대256byte인 문자열12개(길이4byte 포함)의 보수적 상한이다.
        val cancellationBytes = if (inputContractVersion == 2) 96L + 256L else 0L
        val workerLimits = orderDeliveryLimits()
        require(workerLimits.maxReadBytes >= 245L + 12L * (4L + 256L) + cancellationBytes) { "단일 정상 승인 원본을 조회할 공간이 필요합니다" }
        require(SplitOrderDeliveryCodec.maximumDispatchFrameBytes(inputContractVersion) <= SplitOrderDeliveryCodec.MAX_MESSAGE_BYTES)
        if (matchingDeclarations.size > 1) {
            require(workerLimits.maxInFlightEntries >= 2) { "담당마다 주문 한 건과 ACK 공간이 필요합니다" }
            val controlBytes = matchingDeclarations.maxOf { orderDeliveryControlReserve(it.lineage) }
            require(
                workerLimits.maxInFlightBytes >= SplitOrderDeliveryCodec.maximumDispatchFrameBytes(inputContractVersion) + controlBytes,
            ) {
                "담당마다 단일 정상 주문과 ACK 제어 공간을 함께 보관해야 합니다"
            }
        }
    }

    /** 프로토콜, 두 역할의 구성, 수신 한도, 주문 전달 한도 순서를 기존 지문과 같게 유지한다. */
    private fun orderDeliveryConfigurationBytes(): ByteArray {
        val multipleOwners = matchingDeclarations.size > 1
        val matchingConfigurations =
            if (multipleOwners) {
                matchingDeclarations.map { declaration ->
                    MatchingIntakeConfiguration(
                        topology,
                        declaration,
                        matchingLimitsByLineage.getValue(declaration.lineage),
                        inputContractVersion,
                        queryRetention,
                        archiveQueryEnabled,
                    )
                }
            } else {
                listOf(matchingConfiguration)
            }
        val roleConfigurations =
            listOf(FundsRoleSnapshotCodec().configurationBytes(dispatchConfiguration)) +
                matchingConfigurations.map { MatchingRoleSnapshotCodec().configurationBytes(it) }
        return encodeConfiguration { out ->
            val prefix = if (multipleOwners) "split-multi-order-delivery" else "split-order-delivery"
            out.writeUTF("$prefix-v$inputContractVersion;schema=88;version=$inputContractVersion;frame=32768;session-limit=16")
            if (multipleOwners) out.writeInt(matchingDeclarations.size)
            for (part in roleConfigurations) {
                out.writeInt(part.size)
                out.write(part)
            }
            out.writeInt(resultLimits.maxResultEvents)
            out.writeLong(resultLimits.maxSingleResultBytes)
            out.writeInt(resultLimits.maxReceiptEntries)
            out.writeLong(resultLimits.maxReceiptBytes)
            out.writeInt(resultLimits.maxMarketReceiptEntries)
            out.writeLong(resultLimits.maxMarketReceiptBytes)
            writeOrderDeliveryLimits(out)
            if (archiveQueryEnabled) out.writeUTF("archive-query-v1")
            if (dispatchBatchCompressionEnabled) out.writeUTF("compressed-dispatch-batch-v1")
            if (compactMarketBatchesEnabled) out.writeUTF("market-transport-batches-v1")
            if (compactLimitDispatchEnabled) out.writeUTF("limit-gtc-dispatch-batch-v1")
            if (compactGtcAdmission64Enabled) out.writeUTF("compact-gtc-admission-64-v1;version=0x5402")
            if (compactResultBatchEnabled) out.writeUTF("limit-ioc-admission-batch-v1")
            if (inputContractVersion == 2) out.writeUTF("limit-fok-admission-batch-v1")
        }
    }

    /** 기존 주문 지문에 결과 프로토콜과 별도 전달 한도를 묶어 결과 모드 지문을 만든다. */
    private fun resultDeliveryConfigurationBytes(): ByteArray =
        encodeConfiguration { out ->
            val prefix = if (matchingDeclarations.size > 1) "split-multi-result-delivery" else "split-result-delivery"
            out.writeUTF("$prefix-v$inputContractVersion;schema=89;version=$inputContractVersion;header=12;session-limit=16")
            out.writeUTF(topologySha256)
            out.writeInt(SplitResultDeliveryCodec.MAX_MESSAGE_BYTES)
            writeResultDeliveryLimits(out)
            if (recoveryLedgerConfigured) out.writeUTF("funds-recovery-ledger-v1")
            if (resultBatchCompressionEnabled) out.writeUTF(SplitBatchCompression.WIRE_CAPABILITY)
            if (compactResultBatchEnabled) out.writeUTF("compact-result-batch-v3;limit-fok=16,17")
            if (compactGtcResult32Enabled) out.writeUTF("compact-result-gtc-32-v1;flags=20,21")
        }

    private fun writeOrderDeliveryLimits(out: DataOutputStream) =
        with(deliveryLimits) {
            out.writeInt(maxReadEntries)
            out.writeLong(maxReadBytes)
            out.writeInt(maxInFlightEntries)
            out.writeLong(maxInFlightBytes)
            out.writeInt(ackBatchSize)
            out.writeLong(ackDelayNs)
            out.writeLong(attemptTimeoutNs)
            out.writeLong(reconnectDelayNs)
            out.writeLong(busyMinDelayNs)
            out.writeLong(busyMaxDelayNs)
            out.writeLong(keepAliveNs)
            out.writeLong(shutdownTimeoutMs)
        }

    private fun writeResultDeliveryLimits(out: DataOutputStream) =
        with(resultDeliveryLimits) {
            out.writeInt(maxReadEntries)
            out.writeLong(maxReadBytes)
            out.writeInt(maxInFlightEntries)
            out.writeLong(maxInFlightBytes)
            out.writeInt(ackBatchSize)
            out.writeLong(ackDelayNs)
            out.writeLong(attemptTimeoutNs)
            out.writeLong(reconnectDelayNs)
            out.writeLong(busyMinDelayNs)
            out.writeLong(busyMaxDelayNs)
            out.writeLong(keepAliveNs)
            out.writeLong(shutdownTimeoutMs)
        }

    private fun encodeConfiguration(write: (DataOutputStream) -> Unit): ByteArray =
        ByteArrayOutputStream().use { bytes ->
            DataOutputStream(bytes).use { out -> write(out) }
            bytes.toByteArray()
        }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun reservations() = OrderReservationCalculator(TradingFeeReserveCalculator())
}

/** 고정 consumer를 명시할 때만 원본 보관을 활성화한다. 모든 멤버가 같은 구성 지문을 사용한다. */
internal fun splitQueryRetentionConfiguration(
    topology: TradingRoleTopology,
    environment: Map<String, String>,
    dispatchLimits: FundsDispatchLimits,
    inputContractVersion: Int,
): QueryRetentionConfiguration? {
    val persistSettlements = environment["EXCHANGE_ORDER_QUERY_PERSIST_SETTLEMENTS"]?.toBooleanStrict() ?: false
    require(!persistSettlements || inputContractVersion == 2) { "정산 기록 저장에는 분리 입력 계약 2가 필요합니다" }
    val consumerId = environment["EXCHANGE_ORDER_QUERY_CONSUMER_ID"]
    if (consumerId == null) {
        require(!persistSettlements) { "정산 기록 저장에는 EXCHANGE_ORDER_QUERY_CONSUMER_ID 설정이 필요합니다" }
        return null
    }
    require(consumerId.isNotBlank()) { "EXCHANGE_ORDER_QUERY_CONSUMER_ID 설정이 비어 있습니다" }
    val baseBytes =
        FundsResultLimits().snapshotByteUpperBound(FundsDispatchConfiguration(topology, dispatchLimits, inputContractVersion))
    val sourceCount = if (persistSettlements) 1 + topology.fundsManifest.markets.size else 1
    val ledgerBytes = if (persistSettlements && topology.fundsManifest.markets.size == 1) FundsLedgerRecovery.SNAPSHOT_BYTES else 0L
    val room = (FundsDispatchConfiguration.MAX_SNAPSHOT_BYTES - baseBytes - ledgerBytes) / (4L * sourceCount)
    val defaultBytes = minOf(4L * 1_024 * 1_024, room)
    require(defaultBytes > 0) { "자금 snapshot 예산에 조회 원본을 보관할 여유가 없습니다" }
    val marketEntries = environment["EXCHANGE_ORDER_QUERY_MAX_MARKET_ENTRIES"]?.toInt() ?: 2_048
    val marketBytes = environment["EXCHANGE_ORDER_QUERY_MAX_MARKET_BYTES"]?.toLong() ?: minOf(2L * 1_024 * 1_024, defaultBytes)
    return QueryRetentionConfiguration(
        consumerId,
        topology.fundsManifest.markets.associate { it.market.marketId to QueryRetentionLimits(marketEntries, marketBytes) },
        environment["EXCHANGE_ORDER_QUERY_MAX_ENTRIES"]?.toInt() ?: 4_096,
        environment["EXCHANGE_ORDER_QUERY_MAX_BYTES"]?.toLong() ?: defaultBytes,
        capabilityVersion = if (persistSettlements) 2 else 1,
    )
}
