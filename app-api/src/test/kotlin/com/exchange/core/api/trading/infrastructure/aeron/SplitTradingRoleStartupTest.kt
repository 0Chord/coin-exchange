package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.trading.infrastructure.aeron.bootstrap.DevelopmentSplitTradingNode
import com.exchange.core.api.trading.infrastructure.aeron.bootstrap.isSplitNodeFatalError
import com.exchange.core.api.trading.infrastructure.aeron.configuration.FundsOrderDeliveryLimits
import com.exchange.core.api.trading.infrastructure.aeron.configuration.MatchingResultDeliveryLimits
import com.exchange.core.api.trading.infrastructure.aeron.configuration.SplitTradingConfiguration
import com.exchange.core.api.trading.infrastructure.aeron.identity.BoundedExecutionIdentity
import com.exchange.core.api.trading.infrastructure.aeron.settings.DevelopmentFundingSettings
import com.exchange.core.api.trading.infrastructure.aeron.settings.SplitClusterSettings
import com.exchange.core.api.trading.infrastructure.aeron.settings.SplitTradingNodeSettings
import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.fee.FeeProductType
import com.exchange.core.fee.FeeRate
import com.exchange.core.fee.FeeTier
import com.exchange.core.fee.MakerTakerFeeRates
import com.exchange.core.fee.TradingFeePolicySnapshot
import com.exchange.core.market.MarketDefinition
import com.exchange.core.trading.funding.ledger.FundsLedgerRecovery
import com.exchange.core.trading.funding.state.FundsResultLimits
import com.exchange.core.trading.protocol.MatchingIntakeLimits
import com.exchange.core.trading.protocol.dispatch.FundsDispatchConfiguration
import com.exchange.core.trading.protocol.dispatch.FundsDispatchLimits
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingClusterManifest
import com.exchange.core.trading.request.topology.TradingMarketAssignment
import com.exchange.core.trading.request.topology.TradingMarketContext
import com.exchange.core.trading.request.topology.TradingResourceLimits
import com.exchange.core.trading.request.topology.TradingRoleDeclaration
import com.exchange.core.trading.request.topology.TradingRoleTopology
import com.exchange.core.trading.request.topology.TradingServiceRole
import io.aeron.archive.client.ArchiveException
import io.aeron.driver.exceptions.InvalidChannelException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.UnknownHostException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 잘못된 설정·복구 기록은 Driver·Archive를 열기 전에 거절한다. 기존 일반 진입 차단도 별도로 회귀한다. */
class SplitTradingRoleStartupTest {
    @Test
    fun `주문 전송 창은 환경에서 명시한 건수만 늘리고 기본 예산과 지문을 보존한다`() {
        val manifest = configuration().topology.fundsManifest
        val environment =
            mapOf(
                "SPLIT_MATCHING_LINEAGE_HIGH" to matchingLineage.high.toString(),
                "SPLIT_MATCHING_LINEAGE_LOW" to matchingLineage.low.toString(),
                "SPLIT_OWNERSHIP_EPOCH" to "1",
            )
        val legacy = SplitClusterSettings(environment).configuration(manifest)
        val explicitLegacy = SplitClusterSettings(environment + ("SPLIT_ORDER_MAX_IN_FLIGHT_ENTRIES" to "64")).configuration(manifest)
        assertEquals(FundsOrderDeliveryLimits(), legacy.deliveryLimits)
        assertEquals(64, legacy.deliveryLimits.maxInFlightEntries)
        assertEquals(legacy.topologySha256, explicitLegacy.topologySha256)
        assertEquals(legacy.resultTopologySha256, explicitLegacy.resultTopologySha256)
        val root = directory.resolve("order-window")
        val originalRun = settings(root, legacy, mode = "RESULT_SETTLEMENT_DEV")
        val explicitRun = settings(root, explicitLegacy, mode = "RESULT_SETTLEMENT_DEV")
        assertContentEquals(originalRun.identityBytes(), explicitRun.identityBytes())

        for (entries in listOf(129, 512, 1_024)) {
            val expanded =
                SplitClusterSettings(
                    environment + ("SPLIT_ORDER_MAX_IN_FLIGHT_ENTRIES" to entries.toString()),
                ).configuration(manifest)
            assertEquals(legacy.deliveryLimits.copy(maxInFlightEntries = entries), expanded.deliveryLimits)
            assertEquals(expanded.deliveryLimits, expanded.forMatching(matchingLineage).orderDeliveryLimits())
            assertNotEquals(legacy.topologySha256, expanded.topologySha256)
            assertNotEquals(legacy.resultTopologySha256, expanded.resultTopologySha256)
            val expandedRun = settings(root, expanded, mode = "RESULT_SETTLEMENT_DEV")
            assertFalse(originalRun.identityBytes().contentEquals(expandedRun.identityBytes()))
        }
        for (invalid in listOf("0", "1025", "64.0", "")) {
            assertFailsWith<IllegalArgumentException> {
                SplitClusterSettings(environment + ("SPLIT_ORDER_MAX_IN_FLIGHT_ENTRIES" to invalid)).configuration(manifest)
            }
        }
        assertFalse(Files.exists(root))
    }

    @Test
    fun `결과 배치 압축은 명시한 계약2 환경과 결과 지문에만 결속한다`() {
        val manifest = configuration().topology.fundsManifest
        val environment =
            mapOf(
                "SPLIT_MATCHING_LINEAGE_HIGH" to matchingLineage.high.toString(),
                "SPLIT_MATCHING_LINEAGE_LOW" to matchingLineage.low.toString(),
                "SPLIT_OWNERSHIP_EPOCH" to "1",
                "SPLIT_INPUT_CONTRACT_VERSION" to "2",
                "SPLIT_MAX_FUNDS_DISPATCH_BYTES" to "65536",
                "SPLIT_MAX_FUNDS_ACTIVE_BYTES" to "65536",
            )
        val legacy = SplitClusterSettings(environment).configuration(manifest)
        val disabled = SplitClusterSettings(environment + ("SPLIT_RESULT_BATCH_COMPRESSION" to "false")).configuration(manifest)
        assertFalse(legacy.resultBatchCompressionEnabled)
        assertEquals(legacy.topologySha256, disabled.topologySha256)
        assertEquals(legacy.resultTopologySha256, disabled.resultTopologySha256)
        val root = directory.resolve("compressed-result")
        val originalRun = settings(root, legacy, mode = "RESULT_SETTLEMENT_DEV")
        val disabledRun = settings(root, disabled, mode = "RESULT_SETTLEMENT_DEV")
        assertContentEquals(originalRun.identityBytes(), disabledRun.identityBytes())

        val enabled = SplitClusterSettings(environment + ("SPLIT_RESULT_BATCH_COMPRESSION" to "true")).configuration(manifest)
        assertTrue(enabled.resultBatchCompressionEnabled)
        assertTrue(enabled.forMatching(matchingLineage).resultBatchCompressionEnabled)
        assertEquals(legacy.topologySha256, enabled.topologySha256)
        assertNotEquals(legacy.resultTopologySha256, enabled.resultTopologySha256)
        assertEquals(legacy.resultDeliveryLimits, enabled.resultDeliveryLimits)
        val enabledRun = settings(root, enabled, mode = "RESULT_SETTLEMENT_DEV")
        assertFalse(originalRun.identityBytes().contentEquals(enabledRun.identityBytes()))
        for (invalid in listOf("TRUE", "1", "")) {
            assertFailsWith<IllegalArgumentException> {
                SplitClusterSettings(environment + ("SPLIT_RESULT_BATCH_COMPRESSION" to invalid)).configuration(manifest)
            }
        }
        assertFailsWith<IllegalArgumentException> {
            SplitClusterSettings(
                environment + mapOf("SPLIT_INPUT_CONTRACT_VERSION" to "1", "SPLIT_RESULT_BATCH_COMPRESSION" to "true"),
            ).configuration(manifest)
        }
        assertFalse(Files.exists(root))
    }

    @Test
    fun `96건 정산 형식과 지정가 IOC 묶음은 활성화한 계약2 지문을 쓴다`() {
        val manifest = configuration().topology.fundsManifest
        val environment =
            mapOf(
                "SPLIT_MATCHING_LINEAGE_HIGH" to matchingLineage.high.toString(),
                "SPLIT_MATCHING_LINEAGE_LOW" to matchingLineage.low.toString(),
                "SPLIT_OWNERSHIP_EPOCH" to "1",
                "SPLIT_INPUT_CONTRACT_VERSION" to "2",
                "SPLIT_TRANSFER_BATCH_ENABLED" to "true",
                "SPLIT_MAX_FUNDS_DISPATCH_BYTES" to "65536",
                "SPLIT_MAX_FUNDS_ACTIVE_BYTES" to "65536",
            )
        val legacy = SplitClusterSettings(environment).configuration(manifest)
        val compact = SplitClusterSettings(environment + ("SPLIT_COMPACT_RESULT_BATCH" to "true")).configuration(manifest)
        assertNotEquals(legacy.topologySha256, compact.topologySha256)
        assertNotEquals(legacy.resultTopologySha256, compact.resultTopologySha256)
        assertTrue(compact.forMatching(matchingLineage).compactResultBatchEnabled)
        assertFailsWith<IllegalArgumentException> {
            SplitClusterSettings(environment + ("SPLIT_RESULT_MAX_READ_ENTRIES" to "96")).configuration(manifest)
        }
        val expanded =
            SplitClusterSettings(
                environment + mapOf("SPLIT_COMPACT_RESULT_BATCH" to "true", "SPLIT_RESULT_MAX_READ_ENTRIES" to "96"),
            ).configuration(manifest)
        assertEquals(96, expanded.resultDeliveryLimits.maxReadEntries)
        assertFalse(expanded.compactGtcResult32Enabled)
        val small =
            SplitClusterSettings(
                environment +
                    mapOf(
                        "SPLIT_COMPACT_RESULT_BATCH" to "true",
                        "SPLIT_RESULT_MAX_READ_ENTRIES" to "96",
                        "SPLIT_COMPACT_GTC_RESULT_32" to "true",
                    ),
            ).configuration(manifest)
        assertEquals(expanded.resultDeliveryLimits, small.resultDeliveryLimits)
        assertEquals(expanded.topologySha256, small.topologySha256)
        assertNotEquals(expanded.resultTopologySha256, small.resultTopologySha256)
        assertTrue(small.forMatching(matchingLineage).compactGtcResult32Enabled)
        assertFailsWith<IllegalArgumentException> {
            SplitClusterSettings(environment + ("SPLIT_COMPACT_GTC_RESULT_32" to "true")).configuration(manifest)
        }
        val marketCompact =
            SplitClusterSettings(
                environment + mapOf("SPLIT_COMPACT_RESULT_BATCH" to "true", "SPLIT_COMPACT_MARKET_BATCHES" to "true"),
            ).configuration(manifest)
        assertNotEquals(compact.topologySha256, marketCompact.topologySha256)
        assertNotEquals(compact.resultTopologySha256, marketCompact.resultTopologySha256)
        assertTrue(marketCompact.forMatching(matchingLineage).compactMarketBatchesEnabled)
        val limitDispatch = SplitClusterSettings(environment + ("SPLIT_COMPACT_LIMIT_DISPATCH" to "true")).configuration(manifest)
        assertNotEquals(legacy.topologySha256, limitDispatch.topologySha256)
        assertNotEquals(legacy.resultTopologySha256, limitDispatch.resultTopologySha256)
        assertTrue(limitDispatch.forMatching(matchingLineage).compactLimitDispatchEnabled)
        assertFailsWith<IllegalArgumentException> {
            SplitClusterSettings(environment + ("SPLIT_COMPACT_MARKET_BATCHES" to "true")).configuration(manifest)
        }
        assertFailsWith<IllegalArgumentException> {
            SplitClusterSettings(
                environment + mapOf("SPLIT_COMPACT_RESULT_BATCH" to "true", "SPLIT_TRANSFER_BATCH_ENABLED" to "false"),
            ).configuration(manifest)
        }
        assertFailsWith<IllegalArgumentException> {
            SplitClusterSettings(
                environment + mapOf("SPLIT_COMPACT_LIMIT_DISPATCH" to "true", "SPLIT_TRANSFER_BATCH_ENABLED" to "false"),
            ).configuration(manifest)
        }
    }

    @Test
    fun `결과 전송 창은 명시한 환경 설정만 확장하고 기존 기본 지문을 보존한다`() {
        val manifest = configuration().topology.fundsManifest
        val environment =
            mapOf(
                "SPLIT_MATCHING_LINEAGE_HIGH" to matchingLineage.high.toString(),
                "SPLIT_MATCHING_LINEAGE_LOW" to matchingLineage.low.toString(),
                "SPLIT_OWNERSHIP_EPOCH" to "1",
            )
        val legacy = SplitClusterSettings(environment).configuration(manifest)
        val explicitLegacy =
            SplitClusterSettings(
                environment + mapOf("SPLIT_RESULT_MAX_READ_ENTRIES" to "8", "SPLIT_RESULT_MAX_IN_FLIGHT_ENTRIES" to "8"),
            ).configuration(manifest)
        val legacyLimits = MatchingResultDeliveryLimits(maxReadEntries = 8, maxInFlightEntries = 8)
        assertEquals(legacyLimits, MatchingResultDeliveryLimits())
        assertEquals(legacyLimits, legacy.resultDeliveryLimits)
        assertEquals(legacy.topologySha256, explicitLegacy.topologySha256)
        assertEquals(legacy.resultTopologySha256, explicitLegacy.resultTopologySha256)
        val root = directory.resolve("result-window")
        val originalRun = settings(root, legacy, mode = "RESULT_SETTLEMENT_DEV")
        val explicitRun = settings(root, explicitLegacy, mode = "RESULT_SETTLEMENT_DEV")
        assertContentEquals(originalRun.identityBytes(), explicitRun.identityBytes())

        val expanded =
            SplitClusterSettings(
                environment + mapOf("SPLIT_RESULT_MAX_READ_ENTRIES" to "64", "SPLIT_RESULT_MAX_IN_FLIGHT_ENTRIES" to "128"),
            ).configuration(manifest)
        assertEquals(legacyLimits.copy(maxReadEntries = 64, maxInFlightEntries = 128), expanded.resultDeliveryLimits)
        assertEquals(legacy.topologySha256, expanded.topologySha256)
        assertNotEquals(legacy.resultTopologySha256, expanded.resultTopologySha256)
        val expandedRun = settings(root, expanded, mode = "RESULT_SETTLEMENT_DEV")
        assertFalse(originalRun.identityBytes().contentEquals(expandedRun.identityBytes()))
        val maximumWindow = SplitClusterSettings(environment + ("SPLIT_RESULT_MAX_IN_FLIGHT_ENTRIES" to "1024")).configuration(manifest)
        assertEquals(1_024, maximumWindow.resultDeliveryLimits.maxInFlightEntries)
        assertEquals(legacyLimits.copy(maxInFlightEntries = 1_024), maximumWindow.resultDeliveryLimits)
        val intermediateWindow = SplitClusterSettings(environment + ("SPLIT_RESULT_MAX_IN_FLIGHT_ENTRIES" to "129")).configuration(manifest)
        assertEquals(129, intermediateWindow.resultDeliveryLimits.maxInFlightEntries)
        assertFalse(Files.exists(root))
    }

    @Test
    fun `환경의 결과 조회와 전송 창은 각 상한 밖의 값과 잘못된 정수를 거절한다`() {
        val manifest = configuration().topology.fundsManifest
        val environment =
            mapOf(
                "SPLIT_MATCHING_LINEAGE_HIGH" to matchingLineage.high.toString(),
                "SPLIT_MATCHING_LINEAGE_LOW" to matchingLineage.low.toString(),
                "SPLIT_OWNERSHIP_EPOCH" to "1",
            )
        val invalid =
            listOf(
                "SPLIT_RESULT_MAX_READ_ENTRIES" to "0",
                "SPLIT_RESULT_MAX_READ_ENTRIES" to "65",
                "SPLIT_RESULT_MAX_READ_ENTRIES" to "64.0",
                "SPLIT_RESULT_MAX_IN_FLIGHT_ENTRIES" to "0",
                "SPLIT_RESULT_MAX_IN_FLIGHT_ENTRIES" to "1025",
                "SPLIT_RESULT_MAX_IN_FLIGHT_ENTRIES" to "",
            )
        for ((name, value) in invalid) {
            assertFailsWith<IllegalArgumentException>("$name=$value") {
                SplitClusterSettings(environment + (name to value)).configuration(manifest)
            }
        }
    }

    @Test
    fun `기본 자금 예산의 남은 snapshot 공간에서 조회 기본 한도를 정하고 실제 양쪽 역할을 초기화한다`() {
        val manifest = configuration().topology.fundsManifest
        val base =
            mapOf(
                "SPLIT_MATCHING_LINEAGE_HIGH" to matchingLineage.high.toString(),
                "SPLIT_MATCHING_LINEAGE_LOW" to matchingLineage.low.toString(),
                "SPLIT_OWNERSHIP_EPOCH" to "1",
            )
        val legacy = SplitClusterSettings(base).configuration(manifest)
        assertEquals(1, legacy.inputContractVersion)
        val baseSnapshot = FundsResultLimits().snapshotByteUpperBound(legacy.dispatchConfiguration)
        val room = (FundsDispatchConfiguration.MAX_SNAPSHOT_BYTES - baseSnapshot) / 4L
        val environment = base + ("EXCHANGE_ORDER_QUERY_CONSUMER_ID" to "default-budget-was")
        val enabled = SplitClusterSettings(environment).configuration(manifest)
        val retained = assertNotNull(enabled.queryRetention)
        assertEquals(minOf(4L * 1_024 * 1_024, room), retained.maxBytes)
        assertTrue(retained.maxBytes < 4L * 1_024 * 1_024, "기존 기본 자금·receipt 예산에는 고정 4MiB를 추가할 수 없다")
        assertEquals(minOf(2L * 1_024 * 1_024, retained.maxBytes), retained.marketLimits.getValue(market.marketId).maxBytes)
        assertTrue(retained.maxBytes >= enabled.matchingLimits.maxSingleResultBytes)
        assertTrue(
            FundsResultLimits().snapshotByteUpperBound(enabled.dispatchConfiguration) <= FundsDispatchConfiguration.MAX_SNAPSHOT_BYTES,
        )
        val funds = enabled.funds().also { it.initialize(manifest) }
        val matching = enabled.matching().also { it.initialize() }
        assertEquals(retained, funds.queryRetentionConfiguration)
        assertEquals(retained, matching.queryRetentionConfiguration)
        assertEquals(0L, assertNotNull(funds.queryAdmissionsProgress()).issued)
        assertEquals(0L, assertNotNull(matching.queryResultsProgress(enabled.matchingConfiguration.resultStream(market.marketId))).issued)
        assertFailsWith<IllegalArgumentException> {
            SplitClusterSettings(environment + ("EXCHANGE_ORDER_QUERY_MAX_BYTES" to "4194304")).configuration(manifest)
        }
    }

    @Test
    fun `정산 조회의 기본 예산은 자금 원장 보존 공간을 남기며 초과 설정은 기동 전에 거절한다`() {
        val manifest = configuration().topology.fundsManifest
        val oneMiB = 1_024L * 1_024L
        val environment =
            mapOf(
                "SPLIT_MATCHING_LINEAGE_HIGH" to matchingLineage.high.toString(),
                "SPLIT_MATCHING_LINEAGE_LOW" to matchingLineage.low.toString(),
                "SPLIT_OWNERSHIP_EPOCH" to "1",
                "SPLIT_INPUT_CONTRACT_VERSION" to "2",
                "SPLIT_MAX_FUNDS_DISPATCH_BYTES" to "65536",
                "SPLIT_MAX_FUNDS_ACTIVE_BYTES" to "65536",
            )
        val small = SplitClusterSettings(environment).configuration(manifest)
        val snapshotBytes = FundsResultLimits().snapshotByteUpperBound(small.dispatchConfiguration)
        val availableBytes = FundsDispatchConfiguration.MAX_SNAPSHOT_BYTES - snapshotBytes
        // 입력 계약 2의 스냅샷 상한은 전달 원문 1byte마다 6byte를 예산으로 잡는다.
        val tightDispatchBytes = small.dispatchLimits.maxDispatchBytes + (availableBytes - 20 * oneMiB) / 6L
        val tight = environment + ("SPLIT_MAX_FUNDS_DISPATCH_BYTES" to tightDispatchBytes.toString())
        val base = SplitClusterSettings(tight).configuration(manifest)
        val baseSnapshot = FundsResultLimits().snapshotByteUpperBound(base.dispatchConfiguration)
        val room = FundsDispatchConfiguration.MAX_SNAPSHOT_BYTES - baseSnapshot
        val settlement = tight + mapOf("EXCHANGE_ORDER_QUERY_CONSUMER_ID" to "ledger", "EXCHANGE_ORDER_QUERY_PERSIST_SETTLEMENTS" to "true")
        val configured = SplitClusterSettings(settlement).configuration(manifest)
        assertTrue(configured.recoveryLedgerConfigured)
        assertEquals((room - FundsLedgerRecovery.SNAPSHOT_BYTES) / 8L, assertNotNull(configured.queryRetention).maxBytes)
        val fullSnapshot = FundsResultLimits().snapshotByteUpperBound(configured.dispatchConfiguration)
        assertTrue(fullSnapshot + FundsLedgerRecovery.SNAPSHOT_BYTES <= FundsDispatchConfiguration.MAX_SNAPSHOT_BYTES)
        assertFailsWith<IllegalArgumentException> {
            SplitClusterSettings(settlement + ("EXCHANGE_ORDER_QUERY_MAX_BYTES" to (room / 8L).toString())).configuration(manifest)
        }
    }

    @Test
    fun `조회 원본은 고정 소비자 환경 설정으로 활성화하고 두 역할과 실행 지문에 함께 결속한다`() {
        val manifest = configuration().topology.fundsManifest
        val base =
            mapOf(
                "SPLIT_MATCHING_LINEAGE_HIGH" to matchingLineage.high.toString(),
                "SPLIT_MATCHING_LINEAGE_LOW" to matchingLineage.low.toString(),
                "SPLIT_OWNERSHIP_EPOCH" to "1",
                "SPLIT_MAX_FUNDS_DISPATCH_BYTES" to "65536",
                "SPLIT_MAX_FUNDS_ACTIVE_BYTES" to "65536",
            )
        val legacy = SplitClusterSettings(base).configuration(manifest)
        assertNull(legacy.queryRetention)
        val environment = base + ("EXCHANGE_ORDER_QUERY_CONSUMER_ID" to "same-was")
        val enabled = SplitClusterSettings(environment).configuration(manifest)
        val retained = assertNotNull(enabled.queryRetention)
        assertEquals("same-was", retained.consumerId)
        assertEquals(4_096, retained.maxEntries)
        assertEquals(4L * 1_024 * 1_024, retained.maxBytes)
        assertEquals(retained, enabled.dispatchConfiguration.queryRetention)
        assertEquals(retained, enabled.matchingConfiguration.queryRetention)
        assertEquals(retained, enabled.forMatching(matchingLineage).queryRetention)
        assertNotEquals(legacy.topologySha256, enabled.topologySha256)
        assertNotEquals(legacy.resultTopologySha256, enabled.resultTopologySha256)
        val variants =
            listOf(
                environment + ("EXCHANGE_ORDER_QUERY_CONSUMER_ID" to "other-was"),
                environment + ("EXCHANGE_ORDER_QUERY_MAX_ENTRIES" to "4095"),
                environment + ("EXCHANGE_ORDER_QUERY_MAX_BYTES" to "4194303"),
                environment + ("EXCHANGE_ORDER_QUERY_MAX_MARKET_ENTRIES" to "2047"),
                environment + ("EXCHANGE_ORDER_QUERY_MAX_MARKET_BYTES" to "2097151"),
            )
        for (variant in variants) {
            val different = SplitClusterSettings(variant).configuration(manifest)
            assertNotEquals(enabled.topologySha256, different.topologySha256)
            assertNotEquals(enabled.resultTopologySha256, different.resultTopologySha256)
        }
        for (invalid in listOf(
            environment + ("EXCHANGE_ORDER_QUERY_CONSUMER_ID" to ""),
            environment + ("EXCHANGE_ORDER_QUERY_MAX_ENTRIES" to "0"),
            environment + ("EXCHANGE_ORDER_QUERY_MAX_MARKET_BYTES" to "1"),
        )) {
            assertFailsWith<IllegalArgumentException> { SplitClusterSettings(invalid).configuration(manifest) }
        }
    }

    @Test
    fun `취소 계약은 양방향 정산 모드에서만 선택하며 기존 root를 자동 승격하지 않는다`() {
        val original = configuration().dispatchLimits
        val bounded =
            FundsDispatchLimits(
                original.marketLimits.mapValues { (_, limits) -> limits.copy(maxDispatchBytes = 65_536, maxActiveBytes = 65_536) },
                maxDispatchBytes = 65_536,
                maxActiveBytes = 65_536,
            )
        val legacy = configuration(dispatchLimits = bounded)
        val fresh = configuration(dispatchLimits = bounded, inputContractVersion = 2)
        assertNotEquals(legacy.topologySha256, fresh.topologySha256)
        assertNotEquals(legacy.resultTopologySha256, fresh.resultTopologySha256)
        for (role in listOf(TradingServiceRole.FUNDS, TradingServiceRole.MATCHING)) {
            val freshRoot = directory.resolve("cancellation-result-${role.name}")
            val enabled = settings(freshRoot, fresh, role, "RESULT_SETTLEMENT_DEV")
            assertEquals(2, enabled.endpoint(false).inputContractVersion)
            assertEquals(2, enabled.endpoint(true).inputContractVersion)
            assertTrue(enabled.resultDeliveryEnabled)
            assertFalse(Files.exists(freshRoot))
            for (mode in listOf("ORDER_DELIVERY_DEV")) {
                val root = directory.resolve("unsupported-cancellation-${role.name}-$mode")
                val failure = assertFailsWith<IllegalArgumentException> { settings(root, fresh, role, mode) }
                assertTrue(failure.message.orEmpty().contains("양방향 정산 개발 모드"))
                assertFalse(Files.exists(root))
                val existing = Files.createDirectory(root)
                val sentinel = existing.resolve("sentinel.bin")
                val bytes = byteArrayOf(2, 7, 1, 8)
                Files.write(sentinel, bytes)
                assertFailsWith<IllegalArgumentException> {
                    settings(root, fresh, role, mode, transport(root, fresh, role).copy(recoverExisting = true))
                }
                assertEquals(setOf(sentinel), Files.list(root).use { it.toList().toSet() })
                assertContentEquals(bytes, Files.readAllBytes(sentinel))
            }
        }
    }

    @Test
    fun `입력 계약과 자금 예산은 명시한 개발 설정으로 선택하고 모르는 버전은 거절한다`() {
        val manifest = configuration().topology.fundsManifest
        val environment =
            mapOf(
                "SPLIT_MATCHING_LINEAGE_HIGH" to matchingLineage.high.toString(),
                "SPLIT_MATCHING_LINEAGE_LOW" to matchingLineage.low.toString(),
                "SPLIT_OWNERSHIP_EPOCH" to "1",
            )
        assertEquals(1, SplitClusterSettings(environment).configuration(manifest).inputContractVersion)
        val explicit =
            environment +
                mapOf(
                    "SPLIT_INPUT_CONTRACT_VERSION" to "2",
                    "SPLIT_MAX_FUNDS_DISPATCH_BYTES" to "65536",
                    "SPLIT_MAX_FUNDS_ACTIVE_BYTES" to "65536",
                )
        val mixed = SplitClusterSettings(explicit).configuration(manifest)
        assertEquals(2, mixed.inputContractVersion)
        assertEquals(65_536L, mixed.dispatchLimits.maxDispatchBytes)
        assertEquals(65_536L, mixed.dispatchLimits.maxActiveBytes)
        val settlementSettings = mapOf("EXCHANGE_ORDER_QUERY_PERSIST_SETTLEMENTS" to "true", "EXCHANGE_ORDER_QUERY_CONSUMER_ID" to "ledger")
        assertFailsWith<IllegalArgumentException> { SplitClusterSettings(environment + settlementSettings).configuration(manifest) }
        assertEquals(2, SplitClusterSettings(explicit + settlementSettings).configuration(manifest).queryRetention?.capabilityVersion)
        assertFailsWith<IllegalArgumentException> {
            SplitClusterSettings(
                explicit + ("SPLIT_INPUT_CONTRACT_VERSION" to "3"),
            ).configuration(manifest)
        }
        assertFailsWith<IllegalArgumentException> {
            SplitClusterSettings(
                explicit + ("SPLIT_MAX_FUNDS_DISPATCH_BYTES" to "0"),
            ).configuration(manifest)
        }
    }

    @Test
    fun `일시적 peer DNS 단절과 실제 채널 설정 업무 오류를 구분한다`() {
        assertFalse(isSplitNodeFatalError(InvalidChannelException("remote endpoint unavailable", UnknownHostException("matching0"))))
        assertTrue(isSplitNodeFatalError(InvalidChannelException("malformed channel", IllegalArgumentException("bad port"))))
        assertTrue(isSplitNodeFatalError(IllegalStateException("financial failure", UnknownHostException("business"))))
    }

    @Test
    fun `구독자가 사라진 조회 재생과 Archive 기록 오류를 구분한다`() {
        val replay = "aeron:ipc?term-length=16m|session-id=202|alias=split-query-replay-202"
        val absentSubscriber = "no connection established for replayChannel=$replay, replayStreamId=19999, recordingId=0"
        val otherStream = absentSubscriber.replace("19999", "19998")
        val otherReplay = absentSubscriber.replace("split-query-replay-", "cluster-")
        assertFalse(isSplitNodeFatalError(ArchiveException(absentSubscriber, ArchiveException.GENERIC)))
        assertTrue(isSplitNodeFatalError(ArchiveException(otherStream, ArchiveException.GENERIC)))
        assertTrue(isSplitNodeFatalError(ArchiveException(otherReplay, ArchiveException.GENERIC)))
        assertTrue(isSplitNodeFatalError(ArchiveException("unexpected end of recording at position=96", ArchiveException.GENERIC)))
    }

    @TempDir lateinit var directory: Path
    private val market = MarketDefinition(MarketId("BASE-QUOTE"), AssetId("BASE"), AssetId("QUOTE"), 0)
    private val fundsLineage = ClusterLineage(101, 102)
    private val matchingLineage = ClusterLineage(201, 202)
    private val fundsIngress = "0=127.0.0.1:19700"
    private val matchingIngress = "0=127.0.0.1:20700"

    @Test
    fun `명시적 개발 모드만 분리 역할 설정을 만들고 초기화나 경로 생성은 하지 않는다`() {
        val configuration = configuration()
        listOf(TradingServiceRole.FUNDS, TradingServiceRole.MATCHING).forEach { role ->
            val root = directory.resolve("valid-${role.name}")
            val settings = settings(root, configuration, role)
            assertEquals(role, settings.role)
            assertEquals(if (role == TradingServiceRole.FUNDS) 198 else 199, settings.clusterId)
            assertNotEquals(settings.endpoint(false).clusterId, settings.endpoint(true).clusterId)
            assertEquals(settings.endpoint(false).driverDirectory, settings.endpoint(true).driverDirectory)
            assertNotEquals(settings.endpoint(false).egressEndpoint, settings.endpoint(true).egressEndpoint)
            assertFalse(Files.exists(root))
            assertEquals("UNINITIALIZED", configuration.funds().lifecycle.name)
            assertEquals("UNINITIALIZED", configuration.matching().lifecycle.name)
        }
    }

    @Test
    fun `개발 모드 누락과 통합 역할 및 기존 설정의 분리 역할은 경로 접근 전에 거절한다`() {
        val configuration = configuration()
        val cases: List<(Path) -> Unit> =
            listOf(
                { root ->
                    SplitTradingNodeSettings(
                        transport(root, configuration),
                        TradingServiceRole.FUNDS,
                        configuration,
                        fundsIngress,
                        matchingIngress,
                    )
                },
                { root -> settings(root, configuration, mode = "DISABLED") },
                { root -> settings(root, configuration, role = TradingServiceRole.INTEGRATED) },
                { root ->
                    val legacy = transport(root, configuration).copy(serviceRole = TradingServiceRole.FUNDS)
                    settings(root, configuration, transport = legacy)
                },
                { root ->
                    val legacy = transport(root, configuration).copy(serviceRole = TradingServiceRole.MATCHING)
                    settings(root, configuration, transport = legacy)
                },
            )
        cases.forEachIndexed { index, invalid ->
            val root = directory.resolve("disabled-$index")
            assertFailsWith<IllegalArgumentException> { invalid(root) }
            assertFalse(Files.exists(root))
        }
    }

    @Test
    fun `동일 버전의 다른 manifest와 잘못된 선언은 실행 루트와 기존 sentinel을 변경하지 않는다`() {
        val configuration = configuration()
        val root = Files.createDirectory(directory.resolve("existing"))
        val sentinel = root.resolve("sentinel.bin")
        val bytes = byteArrayOf(3, 1, 4, 1, 5)
        Files.write(sentinel, bytes)
        val before = Files.list(root).use { it.toList().toSet() }
        val different = configuration(policyVersion = 2)
        assertFailsWith<IllegalArgumentException> {
            settings(root, different, transport = transport(root, configuration).copy(recoverExisting = true))
        }
        val wrongFunds = declaration(TradingServiceRole.FUNDS, matchingLineage, configuration.topology.fundsManifest.markets)
        assertFailsWith<IllegalArgumentException> {
            SplitTradingConfiguration(configuration.topology, wrongFunds, configuration.matchingDeclaration)
        }
        val wrongMatching = declaration(TradingServiceRole.MATCHING, matchingLineage, different.topology.fundsManifest.markets)
        assertFailsWith<IllegalArgumentException> {
            SplitTradingConfiguration(configuration.topology, configuration.fundsDeclaration, wrongMatching)
        }
        assertEquals(before, Files.list(root).use { it.toList().toSet() })
        assertContentEquals(bytes, Files.readAllBytes(sentinel))
    }

    @Test
    fun `같은 endpoint와 중복 ingress 및 노드 포트와 겹친 상대 ingress는 시작 전에 거절한다`() {
        val configuration = configuration()
        val peers =
            listOf(
                fundsIngress to fundsIngress,
                fundsIngress to "1=127.0.0.1:19700",
                fundsIngress to "0=127.0.0.1:19707",
                fundsIngress to "0=127.0.0.1:19708",
                fundsIngress to "0=127.0.0.1:20700,0=127.0.0.1:20710",
                fundsIngress to "0=not-an-endpoint",
                "0=127.0.0.1:19701" to matchingIngress,
            )
        peers.forEachIndexed { index, (funds, matching) ->
            val root = directory.resolve("overlap-$index")
            assertFailsWith<IllegalArgumentException>("funds=$funds matching=$matching") {
                SplitTradingNodeSettings(
                    transport(root, configuration),
                    TradingServiceRole.FUNDS,
                    configuration,
                    funds,
                    matching,
                    "ORDER_DELIVERY_DEV",
                )
            }
            assertFalse(Files.exists(root))
        }
    }

    @Test
    fun `연속 client 포트 범위와 정규 경로를 검사하며 링크를 복구 루트로 받지 않는다`() {
        val configuration = configuration()
        val highPortRoot = directory.resolve("high-port")
        assertFailsWith<IllegalArgumentException> {
            settings(highPortRoot, configuration, transport = transport(highPortRoot, configuration).copy(basePort = 65528))
        }
        assertFalse(Files.exists(highPortRoot))
        val indirect = directory.resolve("intermediate/../indirect")
        assertFailsWith<IllegalArgumentException> { settings(indirect, configuration) }
        assertFalse(Files.exists(directory.resolve("intermediate")))
        val original = Files.createDirectory(directory.resolve("recording"))
        val link = Files.createSymbolicLink(directory.resolve("recording-link"), original)
        assertFailsWith<IllegalArgumentException> { settings(link, configuration) }
        assertTrue(Files.list(original).use { it.findAny().isEmpty })
    }

    @Test
    fun `정상 단일 원본도 읽을 수 없는 batch 예산은 구성 단계에서 거절한다`() {
        val root = directory.resolve("undersized-read")
        assertFailsWith<IllegalArgumentException> { configuration(deliveryLimits = FundsOrderDeliveryLimits(maxReadBytes = 1)) }
        assertFalse(Files.exists(root))
    }

    @Test
    fun `주문과 결과 구성 지문은 기존 바이트의 SHA256을 보존한다`() {
        // 실행물 자체의 지문은 빌드마다 달라지므로 고정된 manifest 입력으로 인코딩 계약을 검사한다.
        val configuration =
            configuration(
                artifactSha256 = "a".repeat(64),
                schemaSha256 = "b".repeat(64),
                deliveryLimits = FundsOrderDeliveryLimits(maxReadEntries = 31, maxInFlightEntries = 47, ackBatchSize = 13),
                resultDeliveryLimits = MatchingResultDeliveryLimits(maxReadEntries = 3, maxInFlightEntries = 5, ackBatchSize = 11),
            )
        // dbf021c의 기존 writer를 이 입력으로 실행해 얻은 두 지문이다.
        assertEquals("cf97094917f8cd11f86a79e16267038d4d3fb35891d5289c3033152bb3234535", configuration.topologySha256)
        assertEquals("d81ee8995db8f2d2977b79a67368c3eb80785b1900ad9ad43b20c633ace36876", configuration.resultTopologySha256)
    }

    @Test
    fun `구성 지문은 정책 담당 세대와 금융 전달 매칭 결과 및 worker 한도에 결속한다`() {
        val baseline = configuration()
        val dispatch = baseline.dispatchLimits
        val matching = baseline.matchingLimits
        val fewerDispatches = FundsDispatchLimits(dispatch.marketLimits, maxDispatchEntries = dispatch.maxDispatchEntries - 1)
        val fewerResults = MatchingIntakeLimits(matching.marketLimits, maxResultEntries = matching.maxResultEntries - 1)
        val variants =
            listOf(
                configuration(policyVersion = 2),
                configuration(ownershipEpoch = 2),
                configuration(resourceLimits = TradingResourceLimits(maxInboxEntries = 32_767)),
                configuration(dispatchLimits = fewerDispatches),
                configuration(matchingLimits = fewerResults),
                configuration(resultLimits = FundsResultLimits(maxReceiptEntries = 4_095)),
                configuration(deliveryLimits = FundsOrderDeliveryLimits(maxInFlightEntries = 63)),
                configuration(deliveryLimits = FundsOrderDeliveryLimits(attemptTimeoutNs = 2_999_999_999)),
            )
        assertEquals(baseline.topologySha256, configuration().topologySha256)
        assertTrue(baseline.topologySha256.matches(Regex("[0-9a-f]{64}")))
        variants.forEach { changed -> assertNotEquals(baseline.topologySha256, changed.topologySha256) }
        assertEquals(variants.size, variants.map { it.topologySha256 }.toSet().size)
    }

    @Test
    fun `복구 identity는 역할 상대 연결과 고정 구성의 변경을 구별한다`() {
        val root = directory.resolve("identity")
        val baseline = settings(root, configuration())
        val same = settings(root, configuration())
        assertContentEquals(baseline.identityBytes(), same.identityBytes())
        val changedPeer = baseline.copy(matchingIngressEndpoints = "0=127.0.0.1:21700")
        val changedRole = settings(root, configuration(), TradingServiceRole.MATCHING)
        val changedLimits = settings(root, configuration(deliveryLimits = FundsOrderDeliveryLimits(ackBatchSize = 15)))
        for (changed in listOf(changedPeer, changedRole, changedLimits)) {
            assertFalse(baseline.identityBytes().contentEquals(changed.identityBytes()))
        }
        val encoded = baseline.identityBytes().toString(Charsets.ISO_8859_1)
        assertTrue(encoded.contains(BoundedExecutionIdentity.artifactSha256))
        assertTrue(encoded.contains(BoundedExecutionIdentity.schemaSha256))
        assertTrue(encoded.contains(baseline.configuration.topologySha256))
        assertFalse(Files.exists(root))
    }

    @Test
    fun `다른 실행물 배치와 손상 identity의 분리 복구는 기록을 바꾸거나 빈 상태로 재개하지 않는다`() {
        for (role in listOf(TradingServiceRole.FUNDS, TradingServiceRole.MATCHING)) {
            for (variant in listOf("artifact", "topology", "truncated", "corrupted")) {
                val root = Files.createDirectory(directory.resolve("recovery-${role.name}-$variant"))
                val normal = settings(root, configuration(), role)
                val recovering = normal.copy(transport = normal.transport.copy(recoverExisting = true))
                val original = normal.identityBytes()
                val stored =
                    when (variant) {
                        "artifact" -> replaceIdentityText(original, BoundedExecutionIdentity.artifactSha256)
                        "topology" -> replaceIdentityText(original, normal.configuration.topologySha256)
                        "truncated" -> original.copyOf(original.size - 1)
                        else -> original.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
                    }
                val identity = root.resolve("split-recovery-identity.bin")
                Files.write(identity, stored)
                val sentinel = root.resolve("sentinel.bin")
                val preserved = byteArrayOf(3, 1, 4, 1, 5)
                Files.write(sentinel, preserved)
                val before = Files.list(root).use { it.toList().toSet() }
                val error = assertFailsWith<IllegalArgumentException> { DevelopmentSplitTradingNode.start(recovering) }
                assertTrue(error.message.orEmpty().contains("원래 기록과 다릅니다"), variant)
                assertEquals(before, Files.list(root).use { it.toList().toSet() })
                assertContentEquals(stored, Files.readAllBytes(identity))
                assertContentEquals(preserved, Files.readAllBytes(sentinel))
                assertFalse(Files.exists(Path.of(recovering.transport.driverDirectory)))
            }
        }
    }

    @Test
    fun `같은 identity라도 Archive나 recording log가 없으면 분리 복구를 거절하고 기록을 보존한다`() {
        for (role in listOf(TradingServiceRole.FUNDS, TradingServiceRole.MATCHING)) {
            for (missing in listOf("archive", "recording")) {
                val root = Files.createDirectory(directory.resolve("missing-${role.name}-$missing"))
                val normal = settings(root, configuration(), role)
                val recovering = normal.copy(transport = normal.transport.copy(recoverExisting = true))
                val identity = root.resolve("split-recovery-identity.bin")
                val bytes = normal.identityBytes()
                Files.write(identity, bytes)
                val present =
                    if (missing == "archive") {
                        normal.transport.clusterDirectory.resolve("recording.log")
                    } else {
                        normal.transport.archiveDirectory.resolve("archive.catalog")
                    }
                Files.createDirectories(present.parent)
                Files.write(present, byteArrayOf(7))
                val before = Files.walk(root).use { it.toList().toSet() }
                val error = assertFailsWith<IllegalArgumentException> { DevelopmentSplitTradingNode.start(recovering) }
                assertTrue(error.message.orEmpty().contains("복구 기록이 없습니다"), missing)
                assertEquals(before, Files.walk(root).use { it.toList().toSet() })
                assertContentEquals(bytes, Files.readAllBytes(identity))
                assertContentEquals(byteArrayOf(7), Files.readAllBytes(present))
                assertFalse(Files.exists(Path.of(recovering.transport.driverDirectory)))
            }
        }
    }

    @Test
    fun `양방향 결과 모드는 결과 작업 지문과 복구 identity를 별도로 결속한다`() {
        val baseline = configuration()
        val changed = configuration(resultDeliveryLimits = MatchingResultDeliveryLimits(maxInFlightEntries = 7))
        assertEquals(baseline.topologySha256, changed.topologySha256, "기존 schema88 배치 지문은 바꾸지 않는다")
        assertNotEquals(baseline.resultTopologySha256, changed.resultTopologySha256)
        val root = directory.resolve("result-mode")
        val old = settings(root, baseline)
        val fresh = settings(root, baseline, mode = "RESULT_SETTLEMENT_DEV")
        assertFalse(old.resultDeliveryEnabled)
        assertTrue(fresh.resultDeliveryEnabled)
        assertFalse(old.identityBytes().contentEquals(fresh.identityBytes()))
        assertTrue(fresh.identityBytes().toString(Charsets.ISO_8859_1).contains(baseline.resultTopologySha256))
        assertFalse(old.identityBytes().toString(Charsets.ISO_8859_1).contains(baseline.resultTopologySha256))
        val different = settings(root, changed, mode = "RESULT_SETTLEMENT_DEV")
        assertFalse(fresh.identityBytes().contentEquals(different.identityBytes()))
        assertFalse(Files.exists(root))
    }

    @Test
    fun `정상 결과 한 건이나 ACK 공간을 수용하지 못하는 새 모드는 자원 생성 전에 거절한다`() {
        val variants =
            listOf(
                MatchingResultDeliveryLimits(maxReadBytes = 1),
                MatchingResultDeliveryLimits(maxInFlightBytes = 1024),
            )
        variants.forEachIndexed { index, limits ->
            val root = directory.resolve("undersized-result-$index")
            val configuration = configuration(resultDeliveryLimits = limits)
            // 한 방향 실행은 이 별도 결과 한도를 사용하지 않는다.
            assertFalse(settings(root, configuration).resultDeliveryEnabled)
            assertFailsWith<IllegalArgumentException> { settings(root, configuration, mode = "RESULT_SETTLEMENT_DEV") }
            assertFalse(Files.exists(root))
        }
    }

    @Test
    fun `양방향 지문은 결과 조회 전송 ACK 재시도 종료의 모든 한도 변경을 구분한다`() {
        val limits = MatchingResultDeliveryLimits()
        val baseline = configuration(resultDeliveryLimits = limits)
        val variants =
            listOf(
                limits.copy(maxReadEntries = 7),
                limits.copy(maxReadBytes = limits.maxReadBytes - 1),
                limits.copy(maxInFlightEntries = 7),
                limits.copy(maxInFlightBytes = limits.maxInFlightBytes - 1),
                limits.copy(ackBatchSize = 15),
                limits.copy(ackDelayNs = limits.ackDelayNs - 1),
                limits.copy(attemptTimeoutNs = limits.attemptTimeoutNs - 1),
                limits.copy(reconnectDelayNs = limits.reconnectDelayNs - 1),
                limits.copy(busyMinDelayNs = limits.busyMinDelayNs - 1),
                limits.copy(busyMaxDelayNs = limits.busyMaxDelayNs - 1),
                limits.copy(keepAliveNs = limits.keepAliveNs - 1),
                limits.copy(shutdownTimeoutMs = limits.shutdownTimeoutMs - 1),
            ).map { configuration(resultDeliveryLimits = it) }
        variants.forEach {
            assertEquals(baseline.topologySha256, it.topologySha256)
            assertNotEquals(baseline.resultTopologySha256, it.resultTopologySha256)
        }
        assertEquals(variants.size, variants.map { it.resultTopologySha256 }.toSet().size)
    }

    private fun replaceIdentityText(
        original: ByteArray,
        text: String,
    ): ByteArray {
        val encoded = original.toString(Charsets.ISO_8859_1)
        check(encoded.contains(text))
        val replacement = (if (text.first() == '0') "1" else "0") + text.drop(1)
        return encoded.replace(text, replacement).toByteArray(Charsets.ISO_8859_1)
    }

    private fun settings(
        root: Path,
        configuration: SplitTradingConfiguration,
        role: TradingServiceRole = TradingServiceRole.FUNDS,
        mode: String = "ORDER_DELIVERY_DEV",
        transport: DevelopmentFundingSettings = transport(root, configuration, role),
    ) = SplitTradingNodeSettings(transport, role, configuration, fundsIngress, matchingIngress, mode)

    private fun transport(
        root: Path,
        configuration: SplitTradingConfiguration,
        role: TradingServiceRole = TradingServiceRole.FUNDS,
    ) = DevelopmentFundingSettings(
        root,
        markets = DevelopmentFundingSettings.marketsFrom(configuration.topology.fundsManifest),
        basePort =
            if (role ==
                TradingServiceRole.MATCHING
            ) {
                20700
            } else {
                19700
            },
        boundedManifest = configuration.topology.fundsManifest,
    )

    private fun configuration(
        policyVersion: Long = 1,
        ownershipEpoch: Long = 1,
        resourceLimits: TradingResourceLimits = TradingResourceLimits(),
        artifactSha256: String = BoundedExecutionIdentity.artifactSha256,
        schemaSha256: String = BoundedExecutionIdentity.schemaSha256,
        dispatchLimits: FundsDispatchLimits? = null,
        matchingLimits: MatchingIntakeLimits? = null,
        resultLimits: FundsResultLimits = FundsResultLimits(),
        deliveryLimits: FundsOrderDeliveryLimits = FundsOrderDeliveryLimits(),
        resultDeliveryLimits: MatchingResultDeliveryLimits = MatchingResultDeliveryLimits(),
        inputContractVersion: Int = 1,
        resultBatchCompressionEnabled: Boolean = false,
    ): SplitTradingConfiguration {
        val context =
            TradingMarketContext(
                market,
                TradingFeePolicySnapshot(
                    FeeProductType.SPOT,
                    FeeTier.NORMAL,
                    policyVersion,
                    MakerTakerFeeRates(FeeRate.ZERO, FeeRate.ZERO),
                ),
                0,
            )
        val manifest =
            TradingClusterManifest(
                fundsLineage,
                "split-startup-test",
                artifactSha256,
                schemaSha256,
                7,
                listOf(context),
                resourceLimits,
            )
        val topology = TradingRoleTopology(manifest, listOf(TradingMarketAssignment(market.marketId, matchingLineage, ownershipEpoch)))
        val funds = declaration(TradingServiceRole.FUNDS, fundsLineage, manifest.markets, ownershipEpoch)
        val matching = declaration(TradingServiceRole.MATCHING, matchingLineage, manifest.markets, ownershipEpoch)
        return SplitTradingConfiguration(
            topology,
            funds,
            matching,
            dispatchLimits ?: FundsDispatchLimits.defaults(manifest),
            matchingLimits ?: MatchingIntakeLimits.defaults(topology, matching),
            resultLimits,
            deliveryLimits,
            resultDeliveryLimits,
            inputContractVersion,
            resultBatchCompressionEnabled = resultBatchCompressionEnabled,
        )
    }

    private fun declaration(
        role: TradingServiceRole,
        lineage: ClusterLineage,
        contexts: List<TradingMarketContext>,
        ownershipEpoch: Long = 1,
    ) = TradingRoleDeclaration(role, lineage, 7, contexts, mapOf(market.marketId to ownershipEpoch))
}
