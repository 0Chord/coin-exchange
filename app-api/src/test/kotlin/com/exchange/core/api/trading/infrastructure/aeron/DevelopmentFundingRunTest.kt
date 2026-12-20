package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.market.application.model.MarketRegistry
import com.exchange.core.api.market.fixture.MarketFixtures
import com.exchange.core.api.market.infrastructure.configuration.MarketConfigurationDocument
import com.exchange.core.api.trading.infrastructure.aeron.settings.DevelopmentFundingSettings
import com.exchange.core.api.trading.infrastructure.recovery.run.DevelopmentFundingRun
import com.exchange.core.fee.FeeRate
import com.exchange.core.market.OrderRules
import org.junit.jupiter.api.io.TempDir
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class DevelopmentFundingRunTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `원화 주문 정책과 시장가 보호 비율은 버전 없는 기록과 스냅샷의 복구 설정에 속한다`() {
        val markets = MarketConfigurationDocument.parse(MarketFixtures.krwRulesDocument)
        val config = DevelopmentFundingSettings(directory.resolve("krw"), markets = markets)
        val original =
            DevelopmentFundingRun.open(config).use { run ->
                createRecordedDirectories(config)
                run.identitySha256 to run.snapshotIdentitySha256
            }
        val (btc, pepe) = markets.all()
        val changes =
            listOf(pepe.market.copy(rules = OrderRules.fixed(pepe.market.priceTick)), pepe.market.copy(marketOrderProtectionBps = 500))
        changes.forEachIndexed { index, changed ->
            val other = config.copy(markets = MarketRegistry(listOf(btc, pepe.copy(market = changed))))
            assertFailsWith<IllegalArgumentException> { DevelopmentFundingRun.open(other.copy(recoverExisting = true)) }
            DevelopmentFundingRun.open(other.copy(runRoot = directory.resolve("changed-$index"))).use { run ->
                assertNotEquals(original.first, run.identitySha256)
                assertNotEquals(original.second, run.snapshotIdentitySha256)
            }
        }
        DevelopmentFundingRun.open(config.copy(recoverExisting = true)).use { run ->
            assertEquals(original, run.identitySha256 to run.snapshotIdentitySha256)
        }
    }

    @Test
    fun `복구 잠금은 설정 검사와 이력 생성 전 같은 루트의 두 소유자를 막는다`() {
        val config = DevelopmentFundingSettings(directory.resolve("run"), markets = MarketFixtures.btcOnly)
        DevelopmentFundingRun.open(config).use {
            createRecordedDirectories(config)
            val before = files(config.runRoot)
            assertFailsWith<OverlappingFileLockException> { DevelopmentFundingRun.open(config.copy(recoverExisting = true)) }
            assertEquals(before, files(config.runRoot))
        }
        DevelopmentFundingRun.open(config.copy(recoverExisting = true)).close()
    }

    @Test
    fun `버전 없는 기존 기록은 같은 마켓에 새 DB 버전을 지정해도 이어 쓰지 않는다`() {
        val original = DevelopmentFundingSettings(directory.resolve("legacy-market"), markets = MarketFixtures.btcOnly)
        DevelopmentFundingRun.open(original).use { createRecordedDirectories(original) }
        val before = files(original.runRoot)
        val identity = original.runRoot.resolve("recovery-identity.bin")
        val bytes = Files.readAllBytes(identity)
        val versioned = MarketRegistry(original.markets.all(), 1, "a".repeat(64))

        val failure =
            assertFailsWith<IllegalArgumentException> {
                DevelopmentFundingRun.open(original.copy(recoverExisting = true, markets = versioned))
            }
        assertTrue(failure.message.orEmpty().contains("복구 설정"))
        assertEquals(before, files(original.runRoot))
        assertContentEquals(bytes, Files.readAllBytes(identity))
    }

    @Test
    fun `복구는 정확한 정책과 구성 버전을 검증하고 새 이력 세대만 연다`() {
        val context = MarketFixtures.btcUsdt
        val config =
            DevelopmentFundingSettings(
                directory.resolve("run"),
                markets = MarketRegistry(listOf(context), 3, "a".repeat(64)),
            )
        lateinit var previous: Path
        lateinit var fingerprint: String
        DevelopmentFundingRun.open(config).use { run ->
            previous = run.historyDirectory
            fingerprint = run.identitySha256
            createRecordedDirectories(config)
            Files.writeString(config.archiveDirectory.resolve("sentinel"), "preserve")
            Files.writeString(config.clusterDirectory.resolve("sentinel"), "preserve")
        }
        assertFalse(Files.exists(previous.parent))
        val bytes = Files.readAllBytes(config.runRoot.resolve("recovery-identity.bin"))
        val before = files(config.runRoot)
        val changedPolicy =
            context.copy(
                feePolicySnapshot =
                    context.feePolicySnapshot.copy(
                        feeRates = context.feePolicySnapshot.feeRates.copy(makerFeeRate = FeeRate(1)),
                    ),
            )
        listOf(
            config.copy(markets = MarketRegistry(listOf(changedPolicy), 3, "a".repeat(64))),
            config.copy(markets = MarketRegistry(listOf(context), 4, "a".repeat(64))),
            config.copy(markets = MarketRegistry(listOf(context), 3, "b".repeat(64))),
            config.copy(basePort = config.basePort + 10),
        ).forEach { changed ->
            assertFailsWith<IllegalArgumentException> { DevelopmentFundingRun.open(changed.copy(recoverExisting = true)) }
            assertEquals(before, files(config.runRoot))
            assertContentEquals(bytes, Files.readAllBytes(config.runRoot.resolve("recovery-identity.bin")))
        }
        DevelopmentFundingRun.open(config.copy(recoverExisting = true)).use { recovered ->
            assertNotEquals(previous, recovered.historyDirectory)
            assertFalse(Files.exists(recovered.historyDirectory), "RocksDB는 존재하지 않는 새 store 경로만 받는다")
            assertEquals(fingerprint, recovered.identitySha256)
        }
        assertEquals("preserve", Files.readString(config.archiveDirectory.resolve("sentinel")))
        assertEquals("preserve", Files.readString(config.clusterDirectory.resolve("sentinel")))
        assertTrue(Files.exists(config.runRoot.resolve("recovery-identity.bin")))
    }

    @Test
    fun `없는 정체성과 손상된 정체성은 복구 전에 거절한다`() {
        val config = DevelopmentFundingSettings(directory.resolve("run"), markets = MarketFixtures.btcOnly)
        DevelopmentFundingRun.open(config).use {
            createRecordedDirectories(config)
        }
        val identity = config.runRoot.resolve("recovery-identity.bin")
        Files.write(identity, byteArrayOf(1, 2, 3))
        assertFailsWith<IllegalArgumentException> { DevelopmentFundingRun.open(config.copy(recoverExisting = true)) }
        Files.delete(identity)
        assertFailsWith<IllegalArgumentException> { DevelopmentFundingRun.open(config.copy(recoverExisting = true)) }
    }

    @Test
    fun `한도형 제어 설정은 복구 정체성에 포함하고 변경된 설정은 기록을 열기 전에 거절한다`() {
        val manifest = haBoundedProbeManifest()
        val identities =
            listOf(false, true).map { trusted ->
                val config =
                    DevelopmentFundingSettings(
                        directory.resolve("bounded-$trusted"),
                        markets = DevelopmentFundingSettings.marketsFrom(manifest),
                        boundedManifest = manifest,
                        trustedBoundedControl = trusted,
                    )
                val original =
                    DevelopmentFundingRun.open(config).use { run ->
                        createRecordedDirectories(config)
                        run.identitySha256 to run.snapshotIdentitySha256
                    }
                val identityFile = config.runRoot.resolve("recovery-identity.bin")
                val identityBytes = Files.readAllBytes(identityFile)
                val before = files(config.runRoot)
                val failure =
                    assertFailsWith<IllegalArgumentException> {
                        DevelopmentFundingRun.open(config.copy(recoverExisting = true, trustedBoundedControl = !trusted))
                    }
                assertTrue(failure.message.orEmpty().contains("복구 설정"))
                assertEquals(before, files(config.runRoot))
                assertContentEquals(identityBytes, Files.readAllBytes(identityFile))
                DevelopmentFundingRun.open(config.copy(recoverExisting = true)).use { recovered ->
                    assertEquals(original.first, recovered.identitySha256)
                    assertEquals(original.second, recovered.snapshotIdentitySha256)
                }
                original
            }
        assertNotEquals(identities[0].first, identities[1].first)
        assertNotEquals(identities[0].second, identities[1].second)
    }

    @Test
    fun `한도형이 아닌 실행의 복구 정체성은 사용하지 않는 제어 설정에 영향받지 않는다`() {
        val config = DevelopmentFundingSettings(directory.resolve("legacy"), markets = MarketFixtures.btcOnly)
        val original =
            DevelopmentFundingRun.open(config).use { run ->
                createRecordedDirectories(config)
                run.identitySha256 to run.snapshotIdentitySha256
            }
        DevelopmentFundingRun.open(config.copy(recoverExisting = true, trustedBoundedControl = true)).use { recovered ->
            assertEquals(original.first, recovered.identitySha256)
            assertEquals(original.second, recovered.snapshotIdentitySha256)
        }
    }

    @Test
    fun `세 멤버의 Snapshot 정체성은 같고 로컬 기록의 주소 변경은 거절한다`() {
        val members =
            (0..2).joinToString("|") { member ->
                "$member," + (0..4).joinToString(",") { "node$member:${19700 + member * 10 + it}" }
            }
        val settings =
            (0..2).map { member ->
                DevelopmentFundingSettings(
                    directory.resolve("member-$member"),
                    markets = MarketFixtures.btcOnly,
                    basePort = 19700 + member * 10,
                    memberId = member,
                    advertisedHost = "node$member",
                    bindHost = if (member == 0) "127.0.0.1" else "0.0.0.0",
                    clusterMembers = members,
                    runId = "shared-recovery",
                    archiveFileSyncLevel = member,
                )
            }
        val identities =
            settings.map { config ->
                DevelopmentFundingRun.open(config).use { run ->
                    createRecordedDirectories(config)
                    run.identitySha256 to run.snapshotIdentitySha256
                }
            }
        assertEquals(3, identities.map { it.first }.distinct().size)
        assertEquals(1, identities.map { it.second }.distinct().size)

        val original = settings.first()
        listOf(
            original.copy(memberId = 1),
            original.copy(basePort = original.basePort + 1),
            original.copy(bindHost = "0.0.0.0"),
            original.copy(advertisedHost = "changed-node0"),
        ).forEach { changed ->
            assertFailsWith<IllegalArgumentException> { DevelopmentFundingRun.open(changed.copy(recoverExisting = true)) }
        }
        val changedContext = original.markets.single().let { it.copy(feePolicySnapshot = it.feePolicySnapshot.copy(scheduleVersion = 2)) }
        val changedPolicy =
            original.copy(
                runRoot = directory.resolve("changed-policy"),
                markets = MarketRegistry(listOf(changedContext)),
            )
        DevelopmentFundingRun.open(changedPolicy).use { changed ->
            assertNotEquals(identities.first().second, changed.snapshotIdentitySha256)
        }
        DevelopmentFundingRun.open(original.copy(recoverExisting = true)).use { recovered ->
            assertEquals(identities.first().first, recovered.identitySha256)
            assertEquals(identities.first().second, recovered.snapshotIdentitySha256)
        }
    }

    private fun createRecordedDirectories(config: DevelopmentFundingSettings) {
        Files.createDirectory(config.archiveDirectory)
        Files.createDirectory(config.clusterDirectory)
        Files.writeString(config.archiveDirectory.resolve("archive.catalog"), "metadata")
        Files.writeString(config.clusterDirectory.resolve("recording.log"), "metadata")
    }

    private fun files(root: Path): Set<Path> = Files.walk(root).use { it.toList().toSet() }
}
