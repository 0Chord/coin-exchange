package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.trading.infrastructure.aeron.settings.SplitTradingNodeSettings
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedMarketProgress
import com.exchange.core.api.trading.infrastructure.recovery.gate.SplitRemoteRecoveryFiles
import com.exchange.core.api.trading.infrastructure.recovery.gate.SplitRemoteRecoveryProgress
import com.exchange.core.api.trading.infrastructure.recovery.promotion.RemoteRecoveryPromotion
import com.exchange.core.api.trading.infrastructure.recovery.promotion.SplitRemoteRecoveryPromotion
import com.exchange.core.api.trading.infrastructure.recovery.proof.ArchiveRecoveryProof
import com.exchange.core.api.trading.infrastructure.recovery.proof.RemoteRecoveryFiles
import com.exchange.core.api.trading.infrastructure.recovery.run.PrimaryProcessFence
import com.exchange.core.order.Side
import com.exchange.core.trading.request.topology.TradingServiceRole
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.jdbc.core.JdbcTemplate
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

class GtcServerRestartTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `매칭 로그 확정 직후 강제 종료해도 원래 주문을 복원하고 재전송은 중복 정산하지 않는다`() {
        verifyGtcRestart(directory, matchingCrashDispatch = 2) { database, cluster, client ->
            val jdbc = database.jdbc()
            val http = TradingHttp(client, cluster.start(), cluster::recordHttp)
            for (user in listOf("buyer", "seller", "later-buyer")) http.openChannel(user)
            val sell = http.submit(order("seller", "SELL", quantity = 1, sequence = 1))
            http.awaitOrder(sell, "RESTING", filled = 0, remaining = 1, resultSequence = 1)
            http.awaitBook(resultSequence = 1, bids = 0, asks = 1)
            assertEquals(1L, readProgress(cluster).market.settledResultThrough)
            cluster.snapshot()

            val buy = http.submit(order("buyer", "BUY", quantity = 1, sequence = 1))
            http.awaitBalance("buyer", "USDT", 5, available = 898, reserved = 102)
            http.awaitBalance("seller", "BTC", 5, available = 2, reserved = 1)
            val beforeCrash = readDatabase(jdbc)
            assertLedger(beforeCrash, ledgerThrough = 5, reserveCount = 2, settlementCount = 0, releaseCount = 0, buyReserve = 102)
            assertTrue(beforeCrash.postings.isEmpty())
            val pending = readProgress(cluster)
            assertEquals(2L, pending.admissionSequence)
            assertEquals(2L, pending.market.dispatchIssued)
            assertEquals(1L, pending.market.settledResultThrough)

            cluster.crashAndRecoverMatching(buy.id)

            // 원래 명령으로 정산까지 끝나야 사용자 토큰을 다시 보낸다.
            http.awaitOrder(buy, "FILLED", filled = 1, remaining = 0, resultSequence = 2)
            http.awaitOrder(sell, "FILLED", filled = 1, remaining = 0, resultSequence = 2)
            http.awaitBook(resultSequence = 2, bids = 0)
            http.awaitBalance("buyer", "USDT", 6, available = 898, reserved = 0)
            http.awaitBalance("buyer", "BTC", 6, available = 1, reserved = 0)
            http.awaitBalance("seller", "USDT", 6, available = 99, reserved = 0)
            http.awaitBalance("seller", "BTC", 6, available = 2, reserved = 0)
            val buyFill = http.awaitFills(buy, 1, feeTotal = 2).single()
            val sellFill = http.awaitFills(sell, 1, feeTotal = 1).single()
            val trade = assertFill(buyFill, quantity = 1, role = "TAKER", fee = 2)
            assertEquals(trade, assertFill(sellFill, quantity = 1, role = "MAKER", fee = 1))
            val completed = readDatabase(jdbc)
            assertEquals(beforeCrash.ledger, completed.ledger.dropLast(1))
            assertEquals(listOf(sell.id, buy.id), completed.orders.map { it["order_id"] })
            assertLedger(completed, ledgerThrough = 6, reserveCount = 2, settlementCount = 1, releaseCount = 0, buyReserve = 102)
            assertSettlement(
                completed,
                trade,
                sell,
                buy,
                resultSequence = 2,
                quantity = 1,
                makerFee = 1,
                takerFee = 2,
                expectedPostings = firstFillPostings,
            )
            val settled = readProgress(cluster)
            assertEquals(pending.admissionSequence, settled.admissionSequence)
            assertEquals(pending.market.dispatchIssued, settled.market.dispatchIssued)
            assertEquals(2L, settled.market.settledResultThrough)

            val replay = http.submit(buy.body)
            assertEquals(buy, replay)
            assertEquals(settled, readProgress(cluster), "같은 토큰은 새 업무 순번을 만들지 않는다")

            // 재전송 뒤 별도 예약까지 반영해 오래된 조회가 중복 효과를 가리지 못하게 한다.
            val laterBid = http.submit(order("later-buyer", "BUY", quantity = 1, sequence = 1))
            assertEquals(buy.admissionSequence + 1, laterBid.admissionSequence)
            assertEquals(buy.marketAdmissionSequence + 1, laterBid.marketAdmissionSequence)
            http.awaitOrder(laterBid, "RESTING", filled = 0, remaining = 1, resultSequence = 3)
            http.awaitBook(resultSequence = 3, bids = 1)
            http.awaitBalance("later-buyer", "USDT", 7, available = 198, reserved = 102)
            http.awaitBalance("buyer", "USDT", 7, available = 898, reserved = 0)
            http.awaitOrder(buy, "FILLED", filled = 1, remaining = 0, resultSequence = 2)
            assertEquals(buyFill, http.awaitFills(buy, 1, feeTotal = 2).single())
            assertEquals(sellFill, http.awaitFills(sell, 1, feeTotal = 1).single())
            val afterReplay = readDatabase(jdbc)
            assertEquals(completed.ledger, afterReplay.ledger.dropLast(1))
            assertTransfer(afterReplay.entry(7), "RESERVE", "later-buyer", "USDT", 102)
            assertEquals(completed.orders, afterReplay.orders.filter { it["order_id"] != laterBid.id })
            assertEquals(completed.settlements, afterReplay.settlements)
            assertEquals(completed.postings, afterReplay.postings)
            println(
                "HTTP 202 동일 토큰 재전송 ${replay.body}\n" +
                    "주문 ${replay.id}, 접수 ${replay.admissionSequence}, 마켓 접수 ${replay.marketAdmissionSequence}, " +
                    "체결 $trade 1건, 예약 102 → 0 USDT, 원장 정산 ${completed.ledger.last().sequence}, " +
                    "재전송 이후 새 예약만 반영한 원장 ${afterReplay.ledger.last().sequence}",
            )
        }
    }

    @Test
    @Timeout(value = 5, unit = TimeUnit.MINUTES)
    fun `504 직후 두 볼륨을 잃어도 가격 차액을 정산하고 잔량 예약을 한번만 반환한다`() {
        GtcExternalBackupHost.fromEnvironment(directory).use { remoteHost ->
            val tradingHost = remoteHost?.tradingHost ?: "127.0.0.1"
            verifyGtcRestart(directory, controlFundsResults = true, advertisedHost = tradingHost) { database, cluster, client ->
                val jdbc = database.jdbc()
                val delivery = directory.resolve("original-proof")
                val fencePath = directory.resolve("original-fence.bin")
                val hostKey = "a".repeat(64)
                val targets: List<SplitTradingNodeSettings>
                var originalBackup: GtcExternalRecoveryBackup? = null
                val buy: AcceptedOrder
                val sell: AcceptedOrder
                val beforeBuy: DatabaseRows
                try {
                    val url =
                        cluster.start(protectedWasSettings(delivery, 1)) {
                            cluster.snapshot()
                            val backup =
                                GtcExternalRecoveryBackup.start(directory.resolve("original-backup"), delivery, cluster, 1, remoteHost)
                            originalBackup = backup
                            backup.awaitSaved()
                            cluster.capturePrimaryFence(backup.root).saveSplit(fencePath, hostKey)
                            backup.deliverAcknowledgements(true)
                        }
                    targets = cluster.recoveryTargets(directory.resolve("replacement"))
                    val first = TradingHttp(client, url, cluster::recordHttp, requestTimeout = Duration.ofSeconds(15))
                    first.awaitBalance("buyer", "USDT", 3, available = 1_000, reserved = 0)
                    first.openChannel("seller", awaitRecovery = true)
                    first.openChannel("buyer", awaitRecovery = true)
                    sell = first.submit(order("seller", "SELL", quantity = 1, sequence = 1))
                    first.awaitOrder(sell, "RESTING", filled = 0, remaining = 1, resultSequence = 1)
                    first.awaitBalance("seller", "BTC", 4, available = 2, reserved = 1)
                    cluster.awaitMatchingResultState(issued = 1, fundsSettledThrough = 1)
                    beforeBuy = readDatabase(jdbc)

                    val backup = checkNotNull(originalBackup)
                    cluster.allowFundsResultsThrough(1)
                    backup.deliverAcknowledgements(false)
                    val buyBody = order("buyer", "BUY", quantity = 3, price = 150, sequence = 1)
                    val waitingBuy = first.submitAsync(buyBody)
                    val buyPosition = awaitAdmissionPosition(cluster, 2)
                    cluster.awaitMatchingResultState(issued = 2, fundsSettledThrough = 1)
                    val funds = cluster.fundsState()
                    val reservation = funds.path("reservations").values().single { it.path("orderId").asString() != sell.id }
                    val orderId = reservation.path("orderId").asString()
                    assertTrue(orderId.isNotBlank())
                    buy = AcceptedOrder(buyBody, orderId, 2, 2)
                    assertFundsBalance(funds, "buyer", "USDT", available = 541, held = 459)
                    assertActiveReservation(funds, buy.id, quantity = 3, held = 459)
                    val saved = backup.awaitSaved(buyPosition, cluster.confirmedPosition(TradingServiceRole.MATCHING))
                    assertEquals(SplitRemoteRecoveryProgress(2, 2, 1, 5), saved.progress)
                    assertTrue(SplitRemoteRecoveryFiles.read(delivery).funds.appliedThrough < buyPosition)
                    val unknown = waitingBuy.get(15, TimeUnit.SECONDS)
                    cluster.recordHttp(unknown)
                    assertEquals(504, unknown.statusCode(), unknown.body())
                    assertEquals("OUTCOME_UNKNOWN", json.readTree(unknown.body()).path("status").asString())
                    assertEquals(beforeBuy, readDatabase(jdbc))

                    // 확인을 다시 전달하거나 같은 주문을 재전송하기 전에 원래 두 거래 볼륨을 제거한다.
                    cluster.discardAllPrimaryStorage()
                    backup.close()
                    val cut = SplitRemoteRecoveryFiles.read(backup.root)
                    assertEquals(saved.progress, cut.progress)
                    SplitRemoteRecoveryPromotion.prepare(
                        backupRoot = backup.root,
                        fundsBackupRoot = backup.fundsRoot,
                        matchingBackupRoot = backup.matchingRoot,
                        cut = cut,
                        fundsTarget = targets.single { it.role == TradingServiceRole.FUNDS },
                        matchingTarget = targets.single { it.role == TradingServiceRole.MATCHING },
                        fence = PrimaryProcessFence.loadSplit(fencePath, hostKey),
                    )
                } finally {
                    originalBackup?.close()
                }

                cluster.startRecoveryNodes(targets)
                cluster.awaitMatchingResultState(issued = 2, fundsSettledThrough = 1)
                val restored = cluster.fundsState()
                assertFundsBalance(restored, "buyer", "USDT", available = 541, held = 459)
                assertActiveReservation(restored, buy.id, quantity = 3, held = 459)
                assertEquals(beforeBuy, readDatabase(jdbc))

                // 복원된 매칭 결과를 정산한 뒤에 처음으로 같은 HTTP 주문을 다시 보낸다.
                cluster.allowFundsResultsThrough(Long.MAX_VALUE)
                cluster.awaitMatchingResultState(issued = 2, fundsSettledThrough = 2)
                cluster.snapshot()
                val fundsThrough = cluster.confirmedPosition(TradingServiceRole.FUNDS)
                val matchingThrough = cluster.confirmedPosition(TradingServiceRole.MATCHING)
                val recoveredDelivery = directory.resolve("replacement-proof")
                GtcExternalRecoveryBackup
                    .start(directory.resolve("replacement-backup"), recoveredDelivery, cluster, 2, remoteHost)
                    .use { backup ->
                        val recovered = backup.awaitSaved(fundsThrough, matchingThrough)
                        assertEquals(SplitRemoteRecoveryProgress(2, 2, 2, 6), recovered.progress)
                        cluster.capturePrimaryFence(backup.root).saveSplit(directory.resolve("replacement-fence.bin"), hostKey)
                        backup.deliverAcknowledgements(true)
                        val url = cluster.startRecoveryWas(protectedWasSettings(recoveredDelivery, 2))
                        val resumed = TradingHttp(client, url, cluster::recordHttp, requestTimeout = Duration.ofSeconds(15))
                        val tradeId = assertPartialTrade(resumed, buy, sell, ledgerSequence = 6, available = 592, reserved = 306)
                        resumed.awaitBook(resultSequence = 2, bids = 2, bidPrice = 150)
                        val settled = readDatabase(jdbc)
                        assertLedger(settled, ledgerThrough = 6, reserveCount = 2, settlementCount = 1, releaseCount = 0, buyReserve = 459)
                        assertSettlement(
                            settled,
                            tradeId,
                            sell,
                            buy,
                            resultSequence = 2,
                            quantity = 1,
                            makerFee = 1,
                            takerFee = 2,
                            expectedPostings =
                                firstFillPostings +
                                    listOf(
                                        Posting("USER:buyer:USDT:HOLD", "USDT", "DEBIT", 51),
                                        Posting("USER:buyer:USDT:AVAILABLE", "USDT", "CREDIT", 51),
                                    ),
                        )
                        val beforeOrderRetry = readProgress(cluster)
                        assertEquals(buy, resumed.submit(buy.body))
                        assertEquals(beforeOrderRetry, readProgress(cluster))
                        assertEquals(settled, readDatabase(jdbc))

                        val cancellation = resumed.cancel(buy.id, user = "buyer", sequence = 2)
                        resumed.awaitOrder(buy, "CANCELLED", filled = 1, remaining = 0, cancelled = 2, resultSequence = 3)
                        resumed.awaitBook(resultSequence = 3, bids = 0)
                        resumed.awaitBalance("buyer", "USDT", 7, available = 898, reserved = 0)
                        val beforeCancelRetry = readProgress(cluster)
                        assertEquals(cancellation, resumed.cancel(buy.id, user = "buyer", sequence = 2))
                        assertEquals(beforeCancelRetry, readProgress(cluster))
                        val returned = readDatabase(jdbc)
                        assertLedger(returned, ledgerThrough = 7, reserveCount = 2, settlementCount = 1, releaseCount = 1, buyReserve = 459)
                        assertEquals(settled.ledger, returned.ledger.dropLast(1))
                        assertEquals(settled.settlements, returned.settlements)
                        assertEquals(settled.postings, returned.postings)
                        assertTransfer(returned.entry(7), "RELEASE", "buyer", "USDT", 306)
                        val environment = if (remoteHost == null) "동일 호스트 로컬 시험" else "외부 백업 JVM 시험"
                        println("504 직후 두 원본 볼륨 유실 후 기존 체결 정산 1건, 차액 51, 취소 반환 306 한 건 ($environment)")
                    }
            }
        }
    }

    @Test
    @Timeout(value = 5, unit = TimeUnit.MINUTES)
    fun `외부 저장 확인 유실과 전체 거래 볼륨 유실 뒤 원래 주문의 잔량을 한번만 반환한다`() {
        GtcExternalBackupHost.fromEnvironment(directory).use { host -> verifyExternalRecovery(host) }
    }

    private fun verifyExternalRecovery(remoteHost: GtcExternalBackupHost?) {
        val tradingHost = remoteHost?.tradingHost ?: "127.0.0.1"
        verifyGtcRestart(directory, controlFundsResults = true, advertisedHost = tradingHost) { database, cluster, client ->
            val jdbc = database.jdbc()
            val backupRoot = directory.resolve("external-original")
            val deliveryRoot = directory.resolve("was-proof-original")
            val initialSettings = protectedWasSettings(deliveryRoot, 1)
            val fencePath = directory.resolve("split-primary-fence.bin")
            val hostKey = "a".repeat(64)
            var initialBackup: GtcExternalRecoveryBackup? = null
            val first: TradingHttp
            try {
                val url =
                    cluster.start(initialSettings) {
                        cluster.snapshot()
                        val backup =
                            GtcExternalRecoveryBackup.start(
                                backupRoot,
                                deliveryRoot,
                                cluster,
                                authorityEpoch = 1,
                                remoteHost = remoteHost,
                            )
                        initialBackup = backup
                        backup.awaitSaved()
                        val foreignProcess = ProcessHandle.current()
                        val wrongOwner =
                            assertFails {
                                PrimaryProcessFence.captureSplitHandles(
                                    listOf(
                                        foreignProcess to cluster.nodeSettings(TradingServiceRole.FUNDS),
                                        foreignProcess to cluster.nodeSettings(TradingServiceRole.MATCHING),
                                    ),
                                    backup.root,
                                )
                            }
                        assertTrue(wrongOwner.message.orEmpty().contains("현재 거래 기록의 소유자"))
                        cluster.capturePrimaryFence(backup.root).saveSplit(fencePath, hostKey)
                        val fundsSettings = cluster.nodeSettings(TradingServiceRole.FUNDS)
                        val reused = assertFails { PrimaryProcessFence.requireUnboundStartup(fundsSettings) }
                        assertTrue(reused.message.orEmpty().contains("원래 실행"))
                        backup.deliverAcknowledgements(true)
                    }
                first = TradingHttp(client, url, cluster::recordHttp, requestTimeout = Duration.ofSeconds(15))
            } catch (failure: Throwable) {
                initialBackup?.close()
                throw failure
            }

            val buy: AcceptedOrder
            val sell: AcceptedOrder
            val firstTrade: String
            val readyProgress: EngineProgress
            val beforeLoss: DatabaseRows
            val targets = cluster.recoveryTargets(directory.resolve("replacement"))
            val lossStarted: Long
            val damageCheckDuration: Long
            checkNotNull(initialBackup).use { external ->
                first.awaitBalance("buyer", "USDT", 3, available = 1_000, reserved = 0)
                for (user in listOf("buyer", "seller", "later-buyer")) first.openChannel(user, awaitRecovery = true)

                // 자금 JVM이 원래 접수를 처리하고 외부에 도달해도 WAS가 확인을 읽기 전에는 202가 오지 않는다.
                external.deliverAcknowledgements(false)
                val sellBody = order("seller", "SELL", quantity = 1, sequence = 1)
                val waitingSeller = first.submitAsync(sellBody)
                val sellerPosition = awaitAdmissionPosition(cluster, 1)
                val sellerCut = external.awaitSaved(fundsThrough = sellerPosition)
                assertFalse(waitingSeller.isDone, "외부 보존 확인을 전달하기 전에 접수 응답했습니다")
                external.deliverAcknowledgements(true)
                val sellerDelivered = external.awaitDelivered(fundsThrough = sellerPosition)
                println(
                    "최초 접수 로컬 위치 $sellerPosition, 외부 저장 위치 ${sellerCut.funds.appliedThrough}, " +
                        "WAS 전달 위치 ${sellerDelivered.funds.appliedThrough}",
                )
                sell = first.readAccepted(sellBody, waitingSeller.get(15, TimeUnit.SECONDS))
                first.awaitOrder(sell, "RESTING", filled = 0, remaining = 1, resultSequence = 1)
                val beforeBuy = readDatabase(jdbc)

                // 매칭까지 외부에 기록하고 자금 정산과 WAS에 전달하는 확인을 각각 보류한다.
                cluster.allowFundsResultsThrough(1)
                external.deliverAcknowledgements(false)
                val beforeBuyCut = SplitRemoteRecoveryFiles.read(deliveryRoot)
                val buyBody = order("buyer", "BUY", quantity = 3, sequence = 1)
                val waitingBuy = first.submitAsync(buyBody)
                val buyPosition = awaitAdmissionPosition(cluster, 2)
                cluster.awaitMatchingResultState(issued = 2, fundsSettledThrough = 1)
                val pendingMatchingPosition = cluster.confirmedPosition(TradingServiceRole.MATCHING)
                val pendingFunds = cluster.fundsState()
                val reservedBuy = pendingFunds.path("reservations").values().single { it.path("orderId").asString() != sell.id }
                val originalBuyId = reservedBuy.path("orderId").asString()
                assertTrue(originalBuyId.isNotBlank())
                assertFundsBalance(pendingFunds, "buyer", "USDT", available = 694, held = 306)
                assertActiveReservation(pendingFunds, originalBuyId, quantity = 3, held = 306)
                assertTrue(beforeBuyCut.funds.appliedThrough < buyPosition)
                external.awaitSaved(fundsThrough = buyPosition, matchingThrough = pendingMatchingPosition)
                assertEquals(beforeBuyCut, SplitRemoteRecoveryFiles.read(deliveryRoot))
                val unknown = waitingBuy.get(15, TimeUnit.SECONDS)
                cluster.recordHttp(unknown)
                assertEquals(504, unknown.statusCode(), unknown.body())
                assertEquals("OUTCOME_UNKNOWN", json.readTree(unknown.body()).path("status").asString())
                assertEquals(beforeBuy, readDatabase(jdbc), "외부 확인 상한을 넘어 조회에 반영했습니다")

                external.deliverAcknowledgements(true)
                val originalBuy = AcceptedOrder(buyBody, originalBuyId, sell.admissionSequence + 1, sell.marketAdmissionSequence + 1)
                first.awaitOrder(originalBuy, "PARTIALLY_FILLED", filled = 1, remaining = 2, resultSequence = 2, financial = "PENDING")
                val pendingBuyTrade = first.awaitPendingFill(originalBuy)
                assertEquals(pendingBuyTrade, first.awaitPendingFill(sell))
                assertTrue(readDatabase(jdbc).settlements.isEmpty())
                cluster.allowFundsResultsThrough(Long.MAX_VALUE)
                cluster.awaitMatchingResultState(issued = 2, fundsSettledThrough = 2)
                firstTrade = assertPartialTrade(first, originalBuy, sell, ledgerSequence = 6)
                assertEquals(pendingBuyTrade, firstTrade)

                // 초기 504 이후 이미 정산된 요청을 재전송해 같은 최초 응답과 원장을 대조한다.
                val settledBeforeRetry = readDatabase(jdbc)
                buy = first.submit(buyBody)
                assertEquals(originalBuy, buy)
                assertEquals(settledBeforeRetry, readDatabase(jdbc))
                readyProgress = readProgress(cluster)
                assertEquals(2L, readyProgress.admissionSequence)
                beforeLoss = readDatabase(jdbc)
                assertLedger(beforeLoss, ledgerThrough = 6, reserveCount = 2, settlementCount = 1, releaseCount = 0)
                val appliedPosition = cluster.progress().appliedLogPosition
                val matchingPosition = cluster.confirmedPosition(TradingServiceRole.MATCHING)
                external.awaitSaved(fundsThrough = appliedPosition, matchingThrough = matchingPosition)

                // 원본 경로 전체가 사라진 뒤에만 빈 교체 경로로 승격한다.
                lossStarted = System.nanoTime()
                cluster.discardAllPrimaryStorage()
                external.close()
                val damageCheckStarted = System.nanoTime()
                assertDamagedExternalArchiveIsRejected(external, targets.single { it.role == TradingServiceRole.MATCHING })
                damageCheckDuration = System.nanoTime() - damageCheckStarted
                val cut = SplitRemoteRecoveryFiles.read(external.root)
                assertFails { PrimaryProcessFence.loadSplit(fencePath, "b".repeat(64)) }
                val fence = PrimaryProcessFence.loadSplit(fencePath, hostKey)
                SplitRemoteRecoveryPromotion.prepare(
                    backupRoot = external.root,
                    fundsBackupRoot = external.fundsRoot,
                    matchingBackupRoot = external.matchingRoot,
                    cut = cut,
                    fundsTarget = targets.single { it.role == TradingServiceRole.FUNDS },
                    matchingTarget = targets.single { it.role == TradingServiceRole.MATCHING },
                    fence = fence,
                )
            }

            cluster.startRecoveryNodes(targets)
            val restoredFunds = cluster.fundsState()
            assertFundsBalance(restoredFunds, "buyer", "USDT", available = 694, held = 204)
            assertActiveReservation(restoredFunds, buy.id, quantity = 2, held = 204)
            cluster.awaitMatchingResultState(issued = 2, fundsSettledThrough = 2)
            assertEquals(readyProgress, readProgress(cluster))

            cluster.snapshot()
            val recoveredDelivery = directory.resolve("was-proof-recovered")
            val recoveredRoot = directory.resolve("external-recovered")
            val recoveredBackup =
                GtcExternalRecoveryBackup.start(
                    recoveredRoot,
                    recoveredDelivery,
                    cluster,
                    authorityEpoch = 2,
                    remoteHost = remoteHost,
                )
            recoveredBackup.use { external ->
                external.awaitSaved()
                val recoveredFence = directory.resolve("split-recovered-primary-fence.bin")
                cluster.capturePrimaryFence(external.root).saveSplit(recoveredFence, hostKey)
                val recoveredUrl = cluster.startRecoveryWas(protectedWasSettings(recoveredDelivery, 2))
                val resumed = TradingHttp(client, recoveredUrl, cluster::recordHttp, requestTimeout = Duration.ofSeconds(15))
                val laterBody = order("later-buyer", "BUY", quantity = 1, sequence = 1)
                val unopened = resumed.submitAsync(laterBody).get(15, TimeUnit.SECONDS)
                cluster.recordHttp(unopened)
                assertEquals(503, unopened.statusCode(), unopened.body())
                assertEquals("NOT_SUBMITTED", json.readTree(unopened.body()).path("status").asString())
                assertEquals(readyProgress, readProgress(cluster))
                assertEquals(beforeLoss, readDatabase(jdbc))

                external.deliverAcknowledgements(true)
                assertEquals(firstTrade, assertPartialTrade(resumed, buy, sell, ledgerSequence = 6))
                resumed.awaitBook(resultSequence = 2, bids = 2)
                assertEquals(beforeLoss, readDatabase(jdbc))
                assertEquals(buy, resumed.submit(buy.body))
                val beforeReturnCut = SplitRemoteRecoveryFiles.read(recoveredDelivery)

                val cancelled = resumed.cancel(buy.id, user = "buyer", sequence = 2)
                resumed.awaitOrder(buy, "CANCELLED", filled = 1, remaining = 0, cancelled = 2, resultSequence = 3)
                resumed.awaitBook(resultSequence = 3, bids = 0)
                resumed.awaitBalance("buyer", "USDT", 7, available = 898, reserved = 0)
                assertEquals(cancelled, resumed.cancel(buy.id, user = "buyer", sequence = 2))
                val returned = readDatabase(jdbc)
                assertEquals(beforeLoss.ledger, returned.ledger.dropLast(1))
                assertEquals(beforeLoss.settlements, returned.settlements)
                assertEquals(beforeLoss.postings, returned.postings)
                assertLedger(returned, ledgerThrough = 7, reserveCount = 2, settlementCount = 1, releaseCount = 1)
                assertTransfer(returned.entry(7), "RELEASE", "buyer", "USDT", 204)

                val later = resumed.submit(laterBody)
                assertEquals(buy.admissionSequence + 1, later.admissionSequence)
                resumed.awaitOrder(later, "RESTING", filled = 0, remaining = 1, resultSequence = 4)
                resumed.awaitBalance("later-buyer", "USDT", 8, available = 198, reserved = 102)
                val rtoMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - lossStarted - damageCheckDuration)
                val environment = if (remoteHost == null) "동일 호스트 로컬 시험" else "외부 백업 JVM 시험"
                println("기존 시험 볼륨 전부 유실 후 신규 HTTP 주문 조회까지 ${rtoMs}ms ($environment)")
                val latestRows = readDatabase(jdbc)
                assertEquals(returned.ledger, latestRows.ledger.dropLast(1))

                val beforeBlocked = readProgress(cluster)
                holdProjectionVerification(jdbc) {
                    resumed.awaitAdmissionUnavailable(buy.body)
                    val response = resumed.postCancellationAsync(later.id, user = "later-buyer", sequence = 2).get(15, TimeUnit.SECONDS)
                    cluster.recordHttp(response)
                    assertEquals(503, response.statusCode(), response.body())
                    assertEquals("NOT_SUBMITTED", json.readTree(response.body()).path("status").asString())
                    assertEquals(beforeBlocked, readProgress(cluster))
                    assertEquals(latestRows, readDatabase(jdbc))
                }
                resumed.awaitOrder(later, "RESTING", filled = 0, remaining = 1, resultSequence = 4)
                resumed.awaitAdmissionReady(buy.body)
                assertEquals(beforeBlocked, readProgress(cluster))
                assertEquals(latestRows, readDatabase(jdbc))

                external.withExternalCapacityPressure {
                    resumed.awaitAdmissionUnavailable(buy.body)
                    val limited =
                        resumed.postCancellationAsync(later.id, user = "later-buyer", sequence = 2).get(15, TimeUnit.SECONDS)
                    assertEquals(503, limited.statusCode(), limited.body())
                    assertEquals("NOT_SUBMITTED", json.readTree(limited.body()).path("status").asString())
                    assertEquals(beforeBlocked, readProgress(cluster))
                    assertEquals(latestRows, readDatabase(jdbc))
                    resumed.awaitOrder(later, "RESTING", filled = 0, remaining = 1, resultSequence = 4)
                }
                resumed.awaitOrder(later, "RESTING", filled = 0, remaining = 1, resultSequence = 4)

                external.deliverAcknowledgements(false)
                val proof = recoveredDelivery.resolve(SplitRemoteRecoveryFiles.FILE_NAME)
                val bytes = Files.readAllBytes(proof)
                bytes[0] = (bytes[0].toInt() xor 1).toByte()
                RemoteRecoveryFiles.writeForced(proof, bytes)
                resumed.awaitUnavailable(later.id)
                val blockedCancel =
                    resumed.postCancellationAsync(later.id, user = "later-buyer", sequence = 2).get(15, TimeUnit.SECONDS)
                cluster.recordHttp(blockedCancel)
                assertEquals(503, blockedCancel.statusCode(), blockedCancel.body())
                assertEquals("NOT_SUBMITTED", json.readTree(blockedCancel.body()).path("status").asString())
                assertEquals(beforeBlocked, readProgress(cluster))
                assertEquals(latestRows, readDatabase(jdbc))

                // 새 WAS에서 유효하지만 반환보다 앞선 외부 증명을 읽어 실제 DB 초과를 대조한다.
                val behindProof = Files.createDirectory(directory.resolve("was-proof-behind-db"))
                SplitRemoteRecoveryFiles.publish(behindProof, beforeReturnCut)
                val behindUrl = cluster.replaceRecoveredWas(protectedWasSettings(behindProof, 2))
                val behind = TradingHttp(client, behindUrl, cluster::recordHttp, requestTimeout = Duration.ofSeconds(15))
                awaitDatabaseAheadBlock(jdbc)
                behind.awaitUnavailable(later.id)
                val refused = behind.postCancellationAsync(later.id, user = "later-buyer", sequence = 2).get(15, TimeUnit.SECONDS)
                assertEquals(503, refused.statusCode(), refused.body())
                assertEquals("NOT_SUBMITTED", json.readTree(refused.body()).path("status").asString())
                assertEquals(beforeBlocked, readProgress(cluster))
                assertEquals(latestRows, readDatabase(jdbc))
            }
        }
    }

    private fun assertDamagedExternalArchiveIsRejected(
        backup: GtcExternalRecoveryBackup,
        matchingSettings: SplitTradingNodeSettings,
    ) {
        val cut = SplitRemoteRecoveryFiles.read(backup.root)
        val matchingCopy = Files.createDirectory(directory.resolve("damaged-external-copy"))
        for (name in listOf("archive", "cluster")) {
            Files.walk(backup.matchingRoot.resolve(name)).use { files ->
                files.forEach { entry ->
                    val target = matchingCopy.resolve(backup.matchingRoot.relativize(entry))
                    if (Files.isDirectory(entry)) Files.createDirectories(target) else Files.copy(entry, target)
                }
            }
        }

        val segment = matchingCopy.resolve("archive/${cut.matching.logRecordingId}-0.rec")
        FileChannel.open(segment, READ, WRITE).use { channel ->
            val frameHeader = ByteBuffer.allocate(Int.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(Int.SIZE_BYTES, channel.read(frameHeader, 0))
            val firstFrameLength = frameHeader.getInt(0)
            assertTrue(firstFrameLength > 32 && firstFrameLength.toLong() <= cut.matching.recoverableThrough)
            // 헤더는 유지하고 이미 증명한 첫 기록의 데이터 바이트만 바꾼다.
            val offset = firstFrameLength - 1L
            val original = ByteBuffer.allocate(1)
            assertEquals(1, channel.read(original, offset))
            val damaged = (original[0].toInt() xor 1).toByte()
            assertEquals(1, channel.write(ByteBuffer.wrap(byteArrayOf(damaged)), offset))
            channel.force(true)
            try {
                val failure =
                    assertFails {
                        val rejected = Files.createDirectory(directory.resolve("rejected-archive"))
                        RemoteRecoveryPromotion.prepareArchive(matchingCopy, rejected, cut.matching, logHashStart = 0) { archive ->
                            ArchiveRecoveryProof(archive, matchingSettings.role, matchingSettings.configuration)
                        }
                    }
                assertTrue(failure.message.orEmpty().contains("증명된 위치"), failure.stackTraceToString())
            } finally {
                original.flip()
                assertEquals(1, channel.write(original, offset))
                channel.force(true)
            }
        }

        // 데이터 검증만 다시 실행한다. 별도 복제본을 거래 노드로 승격하지 않는다.
        val verified = Files.createDirectory(directory.resolve("verified-archive"))
        RemoteRecoveryPromotion.prepareArchive(matchingCopy, verified, cut.matching, logHashStart = 0) { archive ->
            ArchiveRecoveryProof(archive, matchingSettings.role, matchingSettings.configuration)
        }
        assertTrue(Files.isRegularFile(verified.resolve("cluster/recording.log")))
    }

    private fun holdProjectionVerification(
        jdbc: JdbcTemplate,
        checkBlocked: () -> Unit,
    ) {
        jdbc.execute(
            """
            create function order_query.hold_verification() returns trigger language plpgsql as '
            begin
                raise exception ''projection verification is paused'' using errcode = ''57014'';
            end';
            """.trimIndent(),
        )
        try {
            jdbc.execute(
                """
                create trigger hold_verification before update of lifecycle on order_query.query_progress
                for each row when (old.lifecycle = 'INITIALIZING' and new.lifecycle = 'READY')
                execute function order_query.hold_verification()
                """.trimIndent(),
            )
            val sql = "update order_query.query_progress set lifecycle = 'INITIALIZING' where namespace = ? and lifecycle = 'READY'"
            assertEquals(1, jdbc.update(sql, NAMESPACE))
            checkBlocked()
        } finally {
            jdbc.execute("drop trigger if exists hold_verification on order_query.query_progress")
            jdbc.execute("drop function order_query.hold_verification()")
        }
    }

    private fun awaitDatabaseAheadBlock(jdbc: JdbcTemplate) {
        val sql = "select blocked_reason from order_query.feed_consumer where namespace = ?"
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        do {
            val reason = jdbc.queryForObject(sql, String::class.java, NAMESPACE)
            if (reason == "PostgreSQL 조회 기록이 외부 복원 범위보다 앞섭니다") return
            Thread.sleep(25)
        } while (System.nanoTime() < deadline)
        fail("PostgreSQL이 앞선 이유가 DB 조회 상태에 저장되지 않았습니다")
    }

    private fun awaitAdmissionPosition(
        cluster: GtcRestartCluster,
        sequence: Long,
    ): Long {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (System.nanoTime() < deadline) {
            val progress = cluster.progress()
            if (progress.lastAdmissionSequence == sequence) return progress.appliedLogPosition
            Thread.sleep(25)
        }
        error("원래 자금 접수 순번 $sequence 를 확인하지 못했습니다")
    }

    private fun protectedWasSettings(
        deliveryRoot: Path,
        authorityEpoch: Long,
    ): Map<String, String> =
        mapOf(
            "TRADING_GATEWAY_PROTECTION" to "split-remote",
            "TRADING_GATEWAY_RECOVERY_ROOT" to deliveryRoot.toString(),
            "TRADING_GATEWAY_RECOVERY_AUTHORITY_EPOCH" to authorityEpoch.toString(),
            "TRADING_GATEWAY_RESULT_TIMEOUT_MS" to "10000",
            "exchange.order-query.order-book-enabled" to "true",
        )

    @Test
    fun `정상 재기동 뒤 원래 주문이 먼저 체결되고 종료된 주문의 재전송은 중복 반영되지 않는다`() {
        verifyGtcRestart(directory) { database, cluster, client ->
            val jdbc = database.jdbc()
            val first = TradingHttp(client, cluster.start(), cluster::recordHttp)
            val (originalBuy, firstSell) = partiallyFill(first, cluster)
            val cancelledBid = first.submit(order("later-buyer", "BUY", quantity = 1, price = 150, sequence = 1))
            first.awaitOrder(cancelledBid, "RESTING", filled = 0, remaining = 1, resultSequence = 3)
            first.cancel(cancelledBid.id, user = "later-buyer", sequence = 2)
            first.awaitOrder(cancelledBid, "CANCELLED", filled = 0, remaining = 0, cancelled = 1, resultSequence = 4)
            val laterBid = first.submit(order("later-buyer", "BUY", quantity = 1, sequence = 3))
            first.awaitOrder(laterBid, "RESTING", filled = 0, remaining = 1, resultSequence = 5)
            val firstTrade = assertPartialTrade(first, originalBuy, firstSell, ledgerSequence = 9)
            first.awaitBalance("later-buyer", "USDT", 9, available = 198, reserved = 102)
            first.awaitBook(resultSequence = 5, bids = 3)
            val beforeRestart = readDatabase(jdbc)
            val progress = readProgress(cluster)

            val restarted = TradingHttp(client, cluster.restart(expectedThrough = 5), cluster::recordHttp)
            restarted.awaitOrder(cancelledBid, "CANCELLED", filled = 0, remaining = 0, cancelled = 1, resultSequence = 4)
            restarted.awaitOrder(laterBid, "RESTING", filled = 0, remaining = 1, resultSequence = 5)
            restarted.awaitBalance("later-buyer", "USDT", 9, available = 198, reserved = 102)
            restarted.awaitBook(resultSequence = 5, bids = 3)
            assertEquals(firstTrade, assertPartialTrade(restarted, originalBuy, firstSell, ledgerSequence = 9))
            assertEquals(progress, readProgress(cluster))
            assertEquals(beforeRestart, readDatabase(jdbc))

            // 주문 POST의 최초 토큰을 그대로 재전송한다. 취소 POST는 별도 요청이다.
            assertEquals(firstSell, restarted.submit(firstSell.body))
            assertEquals(cancelledBid, restarted.submit(cancelledBid.body))
            assertEquals(originalBuy, restarted.submit(originalBuy.body))
            restarted.awaitOrder(cancelledBid, "CANCELLED", filled = 0, remaining = 0, cancelled = 1, resultSequence = 4)
            restarted.awaitBook(resultSequence = 5, bids = 3)
            assertEquals(firstTrade, assertPartialTrade(restarted, originalBuy, firstSell, ledgerSequence = 9))
            assertEquals(progress, readProgress(cluster), "재전송은 접수·전달·정산 순번을 소비하지 않는다")
            assertEquals(beforeRestart, readDatabase(jdbc), "재전송은 새 예약·체결·분개를 만들지 않는다")

            val followUp = restarted.submit(order("seller", "SELL", quantity = 2, sequence = 2))
            assertEquals(laterBid.admissionSequence + 1, followUp.admissionSequence)
            assertEquals(laterBid.marketAdmissionSequence + 1, followUp.marketAdmissionSequence)
            restarted.awaitOrder(originalBuy, "FILLED", filled = 3, remaining = 0, resultSequence = 6)
            restarted.awaitOrder(followUp, "FILLED", filled = 2, remaining = 0, resultSequence = 6)
            restarted.awaitOrder(laterBid, "RESTING", filled = 0, remaining = 1, resultSequence = 5)
            restarted.awaitBook(resultSequence = 6, bids = 1)
            restarted.awaitBalance("buyer", "USDT", 11, available = 696, reserved = 0)
            restarted.awaitBalance("buyer", "BTC", 11, available = 3, reserved = 0)
            restarted.awaitBalance("seller", "USDT", 11, available = 295, reserved = 0)
            restarted.awaitBalance("seller", "BTC", 11, available = 0, reserved = 0)
            restarted.awaitBalance("later-buyer", "USDT", 11, available = 198, reserved = 102)
            val fills = restarted.awaitFills(originalBuy, 2, feeTotal = 4)
            assertEquals(firstTrade, assertFill(fills[0], quantity = 1, role = "TAKER", fee = 2))
            val secondTrade = assertFill(fills[1], quantity = 2, role = "MAKER", fee = 2)
            assertTrue(secondTrade != firstTrade)
            val laterSellFill = restarted.awaitFills(followUp, 1, feeTotal = 4).single()
            assertEquals(secondTrade, assertFill(laterSellFill, quantity = 2, role = "TAKER", fee = 4))

            val completed = readDatabase(jdbc)
            assertEquals(beforeRestart.ledger, completed.ledger.take(beforeRestart.ledger.size))
            assertLedger(completed, ledgerThrough = 11, reserveCount = 5, settlementCount = 2, releaseCount = 1)
            assertTransfer(completed.entry(7), "RESERVE", "later-buyer", "USDT", 153)
            assertTransfer(completed.entry(8), "RELEASE", "later-buyer", "USDT", 153)
            assertTransfer(completed.entry(9), "RESERVE", "later-buyer", "USDT", 102)
            assertTransfer(completed.entry(10), "RESERVE", "seller", "BTC", 2)
            assertSettlement(
                completed,
                firstTrade,
                firstSell,
                originalBuy,
                resultSequence = 2,
                quantity = 1,
                makerFee = 1,
                takerFee = 2,
                expectedPostings = firstFillPostings,
            )
            assertSettlement(
                completed,
                secondTrade,
                originalBuy,
                followUp,
                resultSequence = 6,
                quantity = 2,
                makerFee = 2,
                takerFee = 4,
                expectedPostings = remainingFillPostings,
            )
            assertEquals(beforeRestart.settlements, completed.settlements.take(1))
            assertEquals(beforeRestart.postings, completed.postings.filter { it["settlement_id"] == firstTrade })
            assertNextResult(progress, cluster)
        }
    }

    @Test
    fun `정상 재기동 뒤 남은 주문을 취소하면 같은 요청을 다시 보내도 204만 반환한다`() {
        verifyGtcRestart(directory) { database, cluster, client ->
            val jdbc = database.jdbc()
            val first = TradingHttp(client, cluster.start(), cluster::recordHttp)
            val (buy, firstSell) = partiallyFill(first, cluster)
            val firstTrade = assertPartialTrade(first, buy, firstSell, ledgerSequence = 6)
            first.awaitBook(resultSequence = 2, bids = 2)
            val beforeRestart = readDatabase(jdbc)
            val progress = readProgress(cluster)

            val restarted = TradingHttp(client, cluster.restart(expectedThrough = 2), cluster::recordHttp)
            assertEquals(firstTrade, assertPartialTrade(restarted, buy, firstSell, ledgerSequence = 6))
            restarted.awaitBook(resultSequence = 2, bids = 2)
            assertEquals(progress, readProgress(cluster))
            assertEquals(beforeRestart, readDatabase(jdbc))

            val cancelled = restarted.cancel(buy.id, user = "buyer", sequence = 2)
            restarted.awaitOrder(buy, "CANCELLED", filled = 1, remaining = 0, cancelled = 2, resultSequence = 3)
            restarted.awaitBook(resultSequence = 3, bids = 0)
            restarted.awaitBalance("buyer", "USDT", 7, available = 898, reserved = 0)
            restarted.awaitBalance("buyer", "BTC", 7, available = 1, reserved = 0)
            restarted.awaitBalance("seller", "USDT", 7, available = 99, reserved = 0)
            restarted.awaitBalance("seller", "BTC", 7, available = 2, reserved = 0)
            val retainedFill = restarted.awaitFills(buy, 1, feeTotal = 2).single()
            assertEquals(firstTrade, assertFill(retainedFill, quantity = 1, role = "TAKER", fee = 2))
            val returned = readDatabase(jdbc)
            assertEquals(beforeRestart.ledger, returned.ledger.take(beforeRestart.ledger.size))
            assertEquals(beforeRestart.settlements, returned.settlements)
            assertEquals(beforeRestart.postings, returned.postings)
            assertLedger(returned, ledgerThrough = 7, reserveCount = 2, settlementCount = 1, releaseCount = 1)
            assertTransfer(returned.entry(7), "RELEASE", "buyer", "USDT", 204)
            assertSettlement(
                returned,
                firstTrade,
                firstSell,
                buy,
                resultSequence = 2,
                quantity = 1,
                makerFee = 1,
                takerFee = 2,
                expectedPostings = firstFillPostings,
            )
            assertNextResult(progress, cluster)

            val afterCancellation = readProgress(cluster)
            assertEquals(progress.admissionSequence, afterCancellation.admissionSequence)
            assertEquals(cancelled, restarted.cancel(buy.id, user = "buyer", sequence = 2))
            restarted.awaitOrder(buy, "CANCELLED", filled = 1, remaining = 0, cancelled = 2, resultSequence = 3)
            restarted.awaitBalance("buyer", "USDT", 7, available = 898, reserved = 0)
            assertEquals(retainedFill, restarted.awaitFills(buy, 1, feeTotal = 2).single())
            assertEquals(afterCancellation, readProgress(cluster))
            assertEquals(returned, readDatabase(jdbc))

            // 재전송 이후의 실제 예약까지 반영돼야, 이전 조회 사본만 읽고 통과하지 않는다.
            val laterBid = restarted.submit(order("later-buyer", "BUY", quantity = 1, sequence = 1))
            restarted.awaitOrder(laterBid, "RESTING", filled = 0, remaining = 1, resultSequence = 4)
            restarted.awaitBook(resultSequence = 4, bids = 1)
            restarted.awaitBalance("later-buyer", "USDT", 8, available = 198, reserved = 102)
            restarted.awaitBalance("buyer", "USDT", 8, available = 898, reserved = 0)
            val afterReplay = readDatabase(jdbc)
            assertEquals(returned.ledger, afterReplay.ledger.dropLast(1))
            assertTransfer(afterReplay.entry(8), "RESERVE", "later-buyer", "USDT", 102)
            assertEquals(returned.settlements, afterReplay.settlements)
            assertEquals(returned.postings, afterReplay.postings)
            assertEquals(returned.orders, afterReplay.orders.filter { it["order_id"] != laterBid.id })
        }
    }

    @Test
    fun `자금 강제 종료를 반복해도 남은 세 체결만 순서대로 정산하고 신규 주문을 받는다`() {
        val uninterrupted = settleThreeTrades(Files.createDirectory(directory.resolve("uninterrupted")), crash = false)
        val recovered = settleThreeTrades(Files.createDirectory(directory.resolve("recovered")), crash = true)
        assertEquals(uninterrupted, recovered, "중단 없는 실행과 복구 실행의 원장 거래 유형·분개")
    }

    private fun settleThreeTrades(
        runDirectory: Path,
        crash: Boolean,
    ): List<Pair<String, List<Posting>>> =
        verifyGtcRestart(runDirectory, controlFundsResults = true) { database, cluster, client ->
            val http = TradingHttp(client, cluster.start(), cluster::recordHttp)
            val originalWasPid = cluster.wasPid
            val jdbc = database.jdbc()
            for (user in listOf("buyer", "seller", "later-buyer")) http.openChannel(user)
            val sell = http.submit(order("seller", "SELL", quantity = 3, sequence = 1))
            http.awaitOrder(sell, "RESTING", filled = 0, remaining = 3, resultSequence = 1)

            cluster.awaitMatchingResultState(issued = 1, fundsSettledThrough = 1)
            if (crash) cluster.snapshot()
            cluster.allowFundsResultsThrough(1)
            val buys = (1..3).map { sequence -> http.submit(order("buyer", "BUY", quantity = 1, sequence = sequence)) }
            http.awaitBook(resultSequence = 4, bids = 0)

            val beforeC =
                if (crash) {
                    cluster.awaitMatchingResultState(issued = 4, fundsSettledThrough = 1)
                    for ((index, buy) in buys.withIndex()) {
                        http.awaitOrder(buy, "FILLED", filled = 1, remaining = 0, resultSequence = index + 2L, financial = "PENDING")
                    }
                    val beforeSettlement = assertThreeTradeProgress(http, jdbc, cluster, sell, buys, completed = 0)
                    assertEquals(1L, readProgress(cluster).market.settledResultThrough)
                    cluster.crashAndRecoverFunds()
                    assertEquals(1L, readProgress(cluster).market.settledResultThrough)

                    cluster.allowFundsResultsThrough(2)
                    cluster.awaitMatchingResultState(issued = 4, fundsSettledThrough = 2)
                    val fillA = http.awaitFills(buys[0], count = 1, feeTotal = 2).single()
                    val afterA = assertThreeTradeProgress(http, jdbc, cluster, sell, buys, completed = 1)
                    val tradeA = assertFill(fillA, quantity = 1, role = "TAKER", fee = 2)
                    assertSettlement(
                        afterA,
                        tradeA,
                        sell,
                        buys[0],
                        resultSequence = 2,
                        quantity = 1,
                        makerFee = 1,
                        takerFee = 2,
                        firstFillPostings,
                    )
                    assertOnlyNextSettlement(beforeSettlement, afterA, tradeA)
                    cluster.crashAndRecoverFunds()
                    assertEquals(2L, readProgress(cluster).market.settledResultThrough)

                    cluster.allowFundsResultsThrough(3, withholdAcknowledgementsFrom = 3)
                    val withheldB = cluster.awaitWithheldFundsAcknowledgement(through = 3)
                    assertEquals(3L, readProgress(cluster).market.settledResultThrough)
                    cluster.awaitMatchingResultState(issued = 4, fundsSettledThrough = 2)
                    val fillB = http.awaitFills(buys[1], count = 1, feeTotal = 2).single()
                    val afterB = assertThreeTradeProgress(http, jdbc, cluster, sell, buys, completed = 2)
                    val tradeB = assertFill(fillB, quantity = 1, role = "TAKER", fee = 2)
                    assertSettlement(
                        afterB,
                        tradeB,
                        sell,
                        buys[1],
                        resultSequence = 3,
                        quantity = 1,
                        makerFee = 1,
                        takerFee = 2,
                        firstFillPostings,
                    )
                    assertOnlyNextSettlement(afterA, afterB, tradeB)
                    assertEquals(withheldB, afterB.ledger.last().position)
                    assertTrue(withheldB > afterA.ledger.last().position)
                    // 재전송을 막은 상태에서 B가 자금 원래 로그로 복원됐는지 확인한다.
                    cluster.allowFundsResultsThrough(2, withholdAcknowledgementsFrom = 3)
                    cluster.crashAndRecoverFunds()
                    assertEquals(3L, readProgress(cluster).market.settledResultThrough)

                    afterB
                } else {
                    null
                }

            cluster.allowFundsResultsThrough(Long.MAX_VALUE)
            cluster.awaitMatchingResultState(issued = 4, fundsSettledThrough = 4)
            http.awaitOrder(sell, "FILLED", filled = 3, remaining = 0, resultSequence = 4)
            val sellFills = http.awaitFills(sell, count = 3, feeTotal = 3)
            val completed = assertThreeTradeProgress(http, jdbc, cluster, sell, buys, completed = 3)
            if (beforeC != null) {
                val tradeC =
                    http
                        .awaitFills(buys[2], count = 1, feeTotal = 2)
                        .single()
                        .path("tradeId")
                        .asString()
                assertOnlyNextSettlement(beforeC, completed, tradeC)
                assertTrue(completed.ledger.last().position > beforeC.ledger.last().position)
            }
            for ((index, buy) in buys.withIndex()) {
                val resultSequence = index + 2L
                http.awaitOrder(buy, "FILLED", filled = 1, remaining = 0, resultSequence = resultSequence)
                val trade = assertFill(http.awaitFills(buy, count = 1, feeTotal = 2).single(), quantity = 1, role = "TAKER", fee = 2)
                val sellFill = sellFills.single { it.path("tradeId").asString() == trade }
                assertFill(sellFill, quantity = 1, role = "MAKER", fee = 1)
                assertSettlement(completed, trade, sell, buy, resultSequence, quantity = 1, makerFee = 1, takerFee = 2, firstFillPostings)
            }
            assertEquals(listOf(sell.id) + buys.map { it.id }, completed.orders.map { it["order_id"] })
            assertEquals(
                3,
                completed.ledger
                    .takeLast(3)
                    .map { it.position }
                    .distinct()
                    .size,
            )
            assertTransfer(completed.entry(4), "RESERVE", "seller", "BTC", 3)
            for (sequence in 5L..7L) assertTransfer(completed.entry(sequence), "RESERVE", "buyer", "USDT", 102)
            if (crash) {
                assertPostRecoveryOrder(http, jdbc, completed, resultSequence = 5)
                cluster.assertWasRemainedRunning(originalWasPid)
            }

            completed.ledger.flatMap { batch -> batch.entries.map { it.path("type").asString() to postings(it) } }
        }

    private fun assertThreeTradeProgress(
        http: TradingHttp,
        jdbc: JdbcTemplate,
        cluster: GtcRestartCluster,
        sell: AcceptedOrder,
        buys: List<AcceptedOrder>,
        completed: Int,
    ): DatabaseRows {
        val ledgerThrough = 7L + completed
        val remainingQuantity = 3L - completed
        val buyerHold = 102L * remainingQuantity
        val sellerProceeds = 99L * completed
        http.awaitBalance("buyer", "USDT", ledgerThrough, available = 694, reserved = buyerHold)
        http.awaitBalance("seller", "BTC", ledgerThrough, available = 0, reserved = remainingQuantity)
        http.awaitBalance("buyer", "BTC", ledgerThrough, available = completed.toLong(), reserved = 0)
        http.awaitBalance("seller", "USDT", ledgerThrough, available = sellerProceeds, reserved = 0)

        val funds = cluster.fundsState()
        assertFundsBalance(funds, "buyer", "USDT", available = 694, held = buyerHold)
        assertFundsBalance(funds, "seller", "BTC", available = 0, held = remainingQuantity)
        assertFundsBalance(funds, "buyer", "BTC", available = completed.toLong(), held = 0)
        assertFundsBalance(funds, "seller", "USDT", available = sellerProceeds, held = 0)
        val pendingBuys = buys.drop(completed)
        val activeOrders = funds.path("reservations").values()
        val expectedIds = if (pendingBuys.isEmpty()) emptySet() else (pendingBuys.map { it.id } + sell.id).toSet()
        assertEquals(expectedIds, activeOrders.map { it.path("orderId").asString() }.toSet())
        if (pendingBuys.isNotEmpty()) assertActiveReservation(funds, sell.id, remainingQuantity, held = remainingQuantity)
        for (buy in pendingBuys) assertActiveReservation(funds, buy.id, quantity = 1, held = 102)

        val rows = readDatabase(jdbc)
        assertEquals((1..ledgerThrough).toList(), rows.ledger.map { it.sequence })
        assertEquals(List(3) { "OPENING" } + List(4) { "RESERVE" } + List(completed) { "SETTLEMENT" }, ledgerTypes(rows))
        assertEquals((2L until (2L + completed)).toList(), rows.settlements.map { it["result_sequence"] })
        val feeCredits =
            rows.ledger
                .flatMap { batch -> batch.entries.flatMap(::postings) }
                .filter { it.account == "SYSTEM:USDT:FEE_REVENUE" && it.side == "CREDIT" }
        assertEquals(3L * completed, feeCredits.sumOf { it.amount })
        val tradeIds = rows.settlements.map { it["settlement_id"] }
        val positions = rows.ledger.drop(7).map { it.position }
        println("정산 ${tradeIds.size}건 $tradeIds, 정산 로그 $positions, 원장 $ledgerThrough, 매수 예약 $buyerHold USDT")
        return rows
    }

    private fun assertOnlyNextSettlement(
        before: DatabaseRows,
        after: DatabaseRows,
        tradeId: String,
    ) {
        assertEquals(before.ledger, after.ledger.dropLast(1))
        assertEquals(before.settlements, after.settlements.filter { it["settlement_id"] != tradeId })
        assertEquals(before.postings, after.postings.filter { it["settlement_id"] != tradeId })
    }

    @ParameterizedTest
    @EnumSource(Side::class)
    fun `자금 강제 종료 전후에 같은 잔량 취소를 한 번만 반환한다`(side: Side) {
        verifyGtcRestart(directory, controlFundsResults = true) { database, cluster, client ->
            val http = TradingHttp(client, cluster.start(), cluster::recordHttp)
            val originalWasPid = cluster.wasPid
            val jdbc = database.jdbc()
            for (user in listOf("buyer", "seller", "later-buyer")) http.openChannel(user)
            val cancelBuy = side == Side.BUY
            val user = if (cancelBuy) "buyer" else "seller"
            val asset = if (cancelBuy) "USDT" else "BTC"
            val held = if (cancelBuy) 204L else 2L
            val available = if (cancelBuy) 694L else 0L
            val sellerProceeds = if (cancelBuy) 99L else 98L
            val makerBody =
                if (cancelBuy) {
                    order("seller", "SELL", quantity = 1, sequence = 1)
                } else {
                    order("buyer", "BUY", quantity = 1, sequence = 1)
                }
            val maker = http.submit(makerBody)
            http.awaitOrder(maker, "RESTING", filled = 0, remaining = 1, resultSequence = 1)
            cluster.snapshot()

            val target = http.submit(order(user, side.name, quantity = 3, sequence = 1))
            http.awaitOrder(target, "PARTIALLY_FILLED", filled = 1, remaining = 2, resultSequence = 2)
            val targetFill = http.awaitFills(target, count = 1, feeTotal = 2).single()
            val makerFill = http.awaitFills(maker, count = 1, feeTotal = 1).single()
            val trade = assertFill(targetFill, quantity = 1, role = "TAKER", fee = 2)
            assertEquals(trade, assertFill(makerFill, quantity = 1, role = "MAKER", fee = 1))
            http.awaitBook(resultSequence = 2, bids = if (cancelBuy) 2 else 0, asks = if (cancelBuy) 0 else 2)
            http.awaitBalance(user, asset, 6, available, held)
            cluster.awaitMatchingResultState(issued = 2, fundsSettledThrough = 2)
            val afterTrade = readDatabase(jdbc)
            assertEquals(listOf("OPENING", "OPENING", "OPENING", "RESERVE", "RESERVE", "SETTLEMENT"), ledgerTypes(afterTrade))
            val expectedPostings = if (cancelBuy) firstFillPostings else sellTakerPostings
            assertSettlement(
                afterTrade,
                trade,
                maker,
                target,
                resultSequence = 2,
                quantity = 1,
                makerFee = 1,
                takerFee = 2,
                expectedPostings,
            )

            fun assertSettledBalances(
                readFrom: TradingHttp,
                ledgerSequence: Long,
                funds: JsonNode,
            ) {
                readFrom.awaitBalance("buyer", "BTC", ledgerSequence, available = 1, reserved = 0)
                readFrom.awaitBalance("seller", "USDT", ledgerSequence, available = sellerProceeds, reserved = 0)
                assertFundsBalance(funds, "buyer", "BTC", available = 1, held = 0)
                assertFundsBalance(funds, "seller", "USDT", available = sellerProceeds, held = 0)
                if (!cancelBuy) {
                    readFrom.awaitBalance("buyer", "USDT", ledgerSequence, available = 899, reserved = 0)
                    assertFundsBalance(funds, "buyer", "USDT", available = 899, held = 0)
                }
            }

            cluster.allowFundsResultsThrough(2)
            val cancelId = http.cancel(target.id, user, sequence = 2)
            http.awaitOrder(target, "CANCELLED", filled = 1, remaining = 0, cancelled = 2, resultSequence = 3, financial = "PENDING")
            http.awaitBook(resultSequence = 3, bids = 0)
            cluster.awaitMatchingResultState(issued = 3, fundsSettledThrough = 2)
            assertEquals(2L, readProgress(cluster).market.settledResultThrough)
            http.awaitBalance(user, asset, 6, available, held)
            val beforeReturn = cluster.fundsState()
            assertSettledBalances(http, 6, beforeReturn)
            assertFundsBalance(beforeReturn, user, asset, available, held)
            assertActiveReservation(beforeReturn, target.id, quantity = 2, held = held)
            assertEquals(afterTrade.ledger, readDatabase(jdbc).ledger)
            cluster.crashAndRecoverFunds()
            assertEquals(2L, readProgress(cluster).market.settledResultThrough)

            cluster.allowFundsResultsThrough(3, withholdAcknowledgementsFrom = 3)
            val withheldReturn = cluster.awaitWithheldFundsAcknowledgement(through = 3)
            assertEquals(3L, readProgress(cluster).market.settledResultThrough)
            cluster.awaitMatchingResultState(issued = 3, fundsSettledThrough = 2)
            http.awaitOrder(target, "CANCELLED", filled = 1, remaining = 0, cancelled = 2, resultSequence = 3)
            http.awaitBalance(user, asset, 7, available = available + held, reserved = 0)
            val returnedFunds = cluster.fundsState()
            assertSettledBalances(http, 7, returnedFunds)
            assertFundsBalance(returnedFunds, user, asset, available = available + held, held = 0)
            assertTrue(returnedFunds.path("reservations").values().none { it.path("orderId").asString() == target.id })
            val afterReturn = readDatabase(jdbc)
            assertEquals(afterTrade.ledger, afterReturn.ledger.dropLast(1))
            val release = afterReturn.entry(7)
            assertTransfer(release, "RELEASE", user, asset, held)
            val releaseId = "F4" + cancelId.substring(2)
            assertEquals(releaseId, release.path("id").asString())
            assertEquals("ORDER_CANCELLED:$releaseId", release.path("sourceEventId").asString())
            assertEquals(withheldReturn, afterReturn.ledger.last().position)
            assertTrue(withheldReturn > afterTrade.ledger.last().position)
            assertEquals(afterTrade.settlements, afterReturn.settlements)
            assertEquals(afterTrade.postings, afterReturn.postings)
            println("$side 취소 $cancelId, 체결 $trade, 반환 분개 $releaseId, 자금 로그 $withheldReturn, 반환 $held $asset")
            cluster.allowFundsResultsThrough(2, withholdAcknowledgementsFrom = 3)
            cluster.crashAndRecoverFunds()
            assertEquals(3L, readProgress(cluster).market.settledResultThrough)

            cluster.allowFundsResultsThrough(Long.MAX_VALUE)
            cluster.awaitMatchingResultState(issued = 3, fundsSettledThrough = 3)
            assertEquals(cancelId, http.cancel(target.id, user, sequence = 2, awaitReconnect = true))
            assertPostRecoveryOrder(http, jdbc, afterReturn, resultSequence = 4)
            http.awaitOrder(target, "CANCELLED", filled = 1, remaining = 0, cancelled = 2, resultSequence = 3)
            http.awaitBalance(user, asset, 8, available = available + held, reserved = 0)
            val recoveredFunds = cluster.fundsState()
            assertSettledBalances(http, 8, recoveredFunds)
            assertFundsBalance(recoveredFunds, user, asset, available = available + held, held = 0)
            assertTrue(recoveredFunds.path("reservations").values().none { it.path("orderId").asString() == target.id })
            assertEquals(targetFill, http.awaitFills(target, count = 1, feeTotal = 2).single())
            assertEquals(makerFill, http.awaitFills(maker, count = 1, feeTotal = 1).single())
            cluster.assertWasRemainedRunning(originalWasPid)
        }
    }

    private fun assertPostRecoveryOrder(
        http: TradingHttp,
        jdbc: JdbcTemplate,
        before: DatabaseRows,
        resultSequence: Long,
    ) {
        val laterBid = http.submit(order("later-buyer", "BUY", quantity = 1, sequence = 1), awaitReconnect = true)
        val nextLedger = before.ledger.last().sequence + 1
        http.awaitOrder(laterBid, "RESTING", filled = 0, remaining = 1, resultSequence = resultSequence)
        http.awaitBook(resultSequence, bids = 1)
        http.awaitBalance("later-buyer", "USDT", nextLedger, available = 198, reserved = 102)
        val after = readDatabase(jdbc)
        assertEquals(before.ledger, after.ledger.dropLast(1))
        assertTransfer(after.entry(nextLedger), "RESERVE", "later-buyer", "USDT", 102)
        assertEquals(before.settlements, after.settlements)
        assertEquals(before.postings, after.postings)
        assertTrue(after.orders.any { it["order_id"] == laterBid.id })
        assertEquals(before.orders, after.orders.filter { it["order_id"] != laterBid.id })
    }

    private fun ledgerTypes(rows: DatabaseRows): List<String> =
        rows.ledger.flatMap { batch -> batch.entries.map { it.path("type").asString() } }

    private fun assertFundsBalance(
        state: JsonNode,
        user: String,
        asset: String,
        available: Long,
        held: Long,
    ) {
        val balance =
            state.path("balances").values().singleOrNull {
                it.path("userId").asString() == user &&
                    it.path("assetId").asString() == asset
            }
        assertEquals(available, balance?.path("available")?.longValue(-1) ?: 0L, "$user $asset 자금 가용")
        assertEquals(held, balance?.path("hold")?.longValue(-1) ?: 0L, "$user $asset 자금 예약")
    }

    private fun assertActiveReservation(
        funds: JsonNode,
        orderId: String,
        quantity: Long,
        held: Long,
    ) {
        val reservation = funds.path("reservations").values().single { it.path("orderId").asString() == orderId }
        assertEquals(quantity, reservation.path("remainingQuantity").longValue(-1), "$orderId 잔량")
        assertEquals(held, reservation.path("remainingAmount").longValue(-1), "$orderId 예약")
    }

    private fun partiallyFill(
        http: TradingHttp,
        cluster: GtcRestartCluster,
    ): Pair<AcceptedOrder, AcceptedOrder> {
        for (user in listOf("buyer", "seller", "later-buyer")) http.openChannel(user)
        val sell = http.submit(order("seller", "SELL", quantity = 1, sequence = 1))
        http.awaitOrder(sell, "RESTING", filled = 0, remaining = 1, resultSequence = 1)
        http.awaitBook(resultSequence = 1, bids = 0, asks = 1)
        cluster.snapshot()
        val buy = http.submit(order("buyer", "BUY", quantity = 3, sequence = 1))
        http.awaitOrder(buy, "PARTIALLY_FILLED", filled = 1, remaining = 2, resultSequence = 2)
        return buy to sell
    }

    private fun assertPartialTrade(
        http: TradingHttp,
        buy: AcceptedOrder,
        sell: AcceptedOrder,
        ledgerSequence: Long,
        available: Long = 694,
        reserved: Long = 204,
    ): String {
        http.awaitOrder(buy, "PARTIALLY_FILLED", filled = 1, remaining = 2, resultSequence = 2)
        http.awaitOrder(sell, "FILLED", filled = 1, remaining = 0, resultSequence = 2)
        http.awaitBalance("buyer", "USDT", ledgerSequence, available, reserved)
        http.awaitBalance("buyer", "BTC", ledgerSequence, available = 1, reserved = 0)
        http.awaitBalance("seller", "USDT", ledgerSequence, available = 99, reserved = 0)
        http.awaitBalance("seller", "BTC", ledgerSequence, available = 2, reserved = 0)
        val buyFill = http.awaitFills(buy, 1, feeTotal = 2).single()
        val sellFill = http.awaitFills(sell, 1, feeTotal = 1).single()
        val trade = assertFill(buyFill, quantity = 1, role = "TAKER", fee = 2)
        assertEquals(trade, assertFill(sellFill, quantity = 1, role = "MAKER", fee = 1))
        return trade
    }

    private fun assertFill(
        fill: JsonNode,
        quantity: Long,
        role: String,
        fee: Long,
    ): String {
        assertEquals(100L, fill.path("price").longValue())
        assertEquals(quantity, fill.path("quantity").longValue())
        assertEquals(role, fill.path("role").asString())
        assertEquals("COMPLETED", fill.path("settlementStatus").asString())
        assertEquals(fee.toString(), fill.path("chargedFee").path("amount").asString())
        assertEquals("USDT", fill.path("chargedFee").path("assetId").asString())
        return fill.path("tradeId").asString().also { assertTrue(it.isNotBlank(), fill.toString()) }
    }

    private fun assertLedger(
        database: DatabaseRows,
        ledgerThrough: Long,
        reserveCount: Int,
        settlementCount: Int,
        releaseCount: Int,
        buyReserve: Long = 306,
    ) {
        assertEquals((1..ledgerThrough).toList(), database.ledger.map { it.sequence })
        assertTrue(database.ledger.zipWithNext().all { (first, second) -> first.position <= second.position })
        val entries = database.ledger.flatMap { it.entries }
        assertEquals(
            mapOf("OPENING" to 3, "RESERVE" to reserveCount, "SETTLEMENT" to settlementCount, "RELEASE" to releaseCount)
                .filterValues { it > 0 },
            entries.groupingBy { it.path("type").asString() }.eachCount(),
        )
        assertEquals(entries.size, entries.map { it.path("id").asString() }.toSet().size)
        assertEquals(entries.size, entries.map { it.path("sourceEventId").asString() }.toSet().size)
        assertEquals(settlementCount, database.settlements.size)
        val initialBalances = listOf(Triple("buyer", "USDT", 1_000L), Triple("seller", "BTC", 3L), Triple("later-buyer", "USDT", 300L))
        for ((user, asset, amount) in initialBalances) {
            val credit = Posting("USER:$user:$asset:AVAILABLE", asset, "CREDIT", amount)
            val opening = entries.single { it.path("type").asString() == "OPENING" && credit in postings(it) }
            assertEquals(listOf(Posting("SYSTEM:$asset:DEVELOPMENT_FUNDING", asset, "DEBIT", amount), credit), postings(opening))
        }
        assertTransfer(database.entry(4), "RESERVE", "seller", "BTC", 1)
        assertTransfer(database.entry(5), "RESERVE", "buyer", "USDT", buyReserve)
    }

    private fun assertTransfer(
        entry: JsonNode,
        type: String,
        user: String,
        asset: String,
        amount: Long,
    ) {
        assertEquals(type, entry.path("type").asString())
        val (debit, credit) = if (type == "RESERVE") "AVAILABLE" to "HOLD" else "HOLD" to "AVAILABLE"
        assertEquals(
            listOf(
                Posting("USER:$user:$asset:$debit", asset, "DEBIT", amount),
                Posting("USER:$user:$asset:$credit", asset, "CREDIT", amount),
            ),
            postings(entry),
        )
    }

    private fun assertSettlement(
        database: DatabaseRows,
        trade: String,
        maker: AcceptedOrder,
        taker: AcceptedOrder,
        resultSequence: Long,
        quantity: Long,
        makerFee: Long,
        takerFee: Long,
        expectedPostings: List<Posting>,
    ) {
        val header = database.settlements.single { it["settlement_id"] == trade }
        assertEquals(maker.id, header["maker_order_id"])
        assertEquals(taker.id, header["taker_order_id"])
        assertEquals(resultSequence, header["result_sequence"])
        assertEquals(100L, header["price"])
        assertEquals(quantity, header["quantity"])
        assertEquals(makerFee, header["maker_fee"])
        assertEquals(takerFee, header["taker_fee"])

        val entry = database.ledger.flatMap { it.entries }.single { it.path("id").asString() == trade }
        assertEquals("SETTLEMENT", entry.path("type").asString())
        assertEquals(header["source_event_id"], entry.path("sourceEventId").asString())
        val stored =
            database.postings.filter { it["settlement_id"] == trade }.map { row ->
                Posting(row["account_id"] as String, row["asset_id"] as String, row["side"] as String, row["amount"] as Long)
            }
        assertEquals(postings(entry), stored)
        assertEquals(expectedPostings.groupingBy { it }.eachCount(), stored.groupingBy { it }.eachCount(), "체결 $trade 분개")
    }

    private fun assertNextResult(
        before: EngineProgress,
        cluster: GtcRestartCluster,
    ) {
        val after = readProgress(cluster)
        assertEquals(checkNotNull(before.market.dispatchIssued) + 1, after.market.dispatchIssued)
        assertEquals(checkNotNull(before.market.settledResultThrough) + 1, after.market.settledResultThrough)
    }

    private fun readProgress(cluster: GtcRestartCluster): EngineProgress {
        val reply = cluster.progress()
        assertEquals("PROGRESS", reply.code)
        return EngineProgress(checkNotNull(reply.lastAdmissionSequence), reply.markets.single { it.marketId == MARKET })
    }

    private data class EngineProgress(
        val admissionSequence: Long,
        val market: BoundedMarketProgress,
    )

    private data class AcceptedOrder(
        val body: String,
        val id: String,
        val admissionSequence: Long,
        val marketAdmissionSequence: Long,
    )

    private data class Posting(
        val account: String,
        val asset: String,
        val side: String,
        val amount: Long,
    )

    private data class Batch(
        val sequence: Long,
        val position: Long,
        val entries: List<JsonNode>,
    )

    private data class DatabaseRows(
        val ledger: List<Batch>,
        val settlements: List<Map<String, Any?>>,
        val postings: List<Map<String, Any?>>,
        val orders: List<Map<String, Any?>>,
    ) {
        fun entry(sequence: Long): JsonNode = ledger.single { it.sequence == sequence }.entries.single()
    }

    private class TradingHttp(
        private val client: HttpClient,
        private val url: String,
        private val recordResponse: (HttpResponse<String>) -> Unit,
        // 엔진 결과의 5초 마감 뒤에도 WAS가 반환하는 HTTP 응답을 관측한다.
        private val requestTimeout: Duration = Duration.ofSeconds(10),
    ) {
        fun openChannel(
            user: String,
            awaitRecovery: Boolean = false,
        ) {
            val receipt =
                post(
                    "/channels/0/epoch",
                    """{"userId":"$user","expectedEpoch":0}""",
                    expectedStatus = 200,
                    awaitRecovery = awaitRecovery,
                )
            assertEquals("ISSUED", receipt.path("status").asString())
            assertEquals(1L, receipt.path("epoch").longValue())
        }

        fun submit(
            body: String,
            awaitReconnect: Boolean = false,
        ): AcceptedOrder {
            val receipt = post(ORDERS, body, expectedStatus = 202, awaitReconnect = awaitReconnect)
            return readAccepted(body, receipt)
        }

        fun submitAsync(body: String): CompletableFuture<HttpResponse<String>> = postAsync(ORDERS, body)

        fun postCancellationAsync(
            id: String,
            user: String,
            sequence: Int,
        ): CompletableFuture<HttpResponse<String>> = postAsync("$ORDERS/$id/cancel", cancellationBody(user, sequence))

        fun readAccepted(
            body: String,
            response: HttpResponse<String>,
        ): AcceptedOrder {
            recordResponse(response)
            assertEquals(202, response.statusCode(), response.body())
            return readAccepted(body, json.readTree(response.body()))
        }

        private fun readAccepted(
            body: String,
            receipt: JsonNode,
        ): AcceptedOrder {
            assertEquals("ACCEPTED", receipt.path("status").asString())
            val id = receipt.path("orderId").asString()
            assertTrue(id.isNotBlank(), receipt.toString())
            val admission = receipt.path("admissionSequence").longValue()
            val marketAdmission = receipt.path("marketAdmissionSequence").longValue()
            assertTrue(admission > 0 && marketAdmission > 0, receipt.toString())
            return AcceptedOrder(body, id, admission, marketAdmission)
        }

        fun cancel(
            id: String,
            user: String,
            sequence: Int,
            awaitReconnect: Boolean = false,
        ): String {
            val receipt =
                post("$ORDERS/$id/cancel", cancellationBody(user, sequence), expectedStatus = 202, awaitReconnect = awaitReconnect)
            assertEquals("ACCEPTED", receipt.path("status").asString())
            assertEquals(id, receipt.path("orderId").asString())
            return receipt.path("cancelId").asString().also { assertTrue(it.isNotBlank(), receipt.toString()) }
        }

        fun awaitOrder(
            order: AcceptedOrder,
            state: String,
            filled: Long,
            remaining: Long,
            resultSequence: Long,
            cancelled: Long = 0,
            financial: String = "APPLIED",
        ) {
            awaitGet("$ORDERS/${order.id}", "$state / $financial, 체결 $filled, 잔량 $remaining, 취소 $cancelled, 결과 $resultSequence") { body ->
                body.path("code").asString() == "ORDER_FOUND" && body.path("orderId").asString() == order.id &&
                    body.path("state").asString() == state && body.path("financialStatus").asString() == financial &&
                    body.path("admissionSequence").longValue() == order.admissionSequence &&
                    body.path("marketAdmissionSequence").longValue() == order.marketAdmissionSequence &&
                    body.path("filledQuantity").longValue(-1) == filled &&
                    body.path("remainingQuantity").longValue(-1) == remaining &&
                    body.path("cancelledQuantity").longValue(-1) == cancelled &&
                    body.path("lastAffectedResultSequence").longValue() == resultSequence
            }
        }

        fun awaitPendingFill(order: AcceptedOrder): String {
            val result =
                awaitGet("$ORDERS/${order.id}/fills", "정산을 기다리는 체결 1건") { body ->
                    val fills = body.path("fills")
                    val fill = fills.path(0)
                    body.path("orderId").asString() == order.id && fills.size() == 1 &&
                        fill.path("settlementStatus").asString() == "PENDING" && !fill.path("chargedFee").isObject
                }
            val fill = result.path("fills").path(0)
            val tradeId = fill.path("tradeId").asString()
            assertTrue(tradeId.isNotBlank())
            return tradeId
        }

        fun awaitFills(
            order: AcceptedOrder,
            count: Int,
            feeTotal: Long,
        ): List<JsonNode> {
            val result =
                awaitGet("$ORDERS/${order.id}/fills", "체결 $count 건과 확정 수수료 $feeTotal USDT") { body ->
                    body.path("orderId").asString() == order.id && body.path("fills").size() == count &&
                        body.path("fills").values().all { it.path("settlementStatus").asString() == "COMPLETED" } &&
                        body.path("settledFeeTotal").path("assetId").asString() == "USDT" &&
                        body.path("settledFeeTotal").path("amount").asString() == feeTotal.toString()
                }
            return result.path("fills").values().toList()
        }

        fun awaitBalance(
            user: String,
            asset: String,
            ledgerSequence: Long,
            available: Long,
            reserved: Long,
        ) {
            awaitGet("/users/$user/balances/$asset", "가용 $available, 예약 $reserved, 원장 $ledgerSequence") { body ->
                body.path("code").asString() == "BALANCE_FOUND" && body.path("userId").asString() == user &&
                    body.path("assetId").asString() == asset && body.path("asOfLedgerSequence").longValue() == ledgerSequence &&
                    body.path("available").longValue(-1) == available && body.path("reserved").longValue(-1) == reserved
            }
        }

        fun awaitBook(
            resultSequence: Long,
            bids: Int,
            asks: Int = 0,
            bidPrice: Long = 100,
        ) {
            fun levels(
                quantity: Int,
                price: Long,
            ) = json.readTree(if (quantity == 0) "[]" else """[{"price":$price,"quantity":"$quantity"}]""")
            val bidLevels = levels(bids, bidPrice)
            val askLevels = levels(asks, 100)
            awaitGet("/markets/$MARKET/order-book", "결과 $resultSequence, 매수 $bids, 매도 $asks") { body ->
                body.path("code").asString() == "ORDER_BOOK_FOUND" && body.path("marketId").asString() == MARKET &&
                    body.path("asOfMatchingResultSequence").longValue() == resultSequence &&
                    body.path("bids") == bidLevels && body.path("asks") == askLevels
            }
        }

        fun awaitUnavailable(id: String) {
            val read = request("$ORDERS/$id").GET().build()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
            do {
                val response = client.send(read, HttpResponse.BodyHandlers.ofString())
                recordResponse(response)
                if (response.statusCode() == 503) return
                Thread.sleep(25)
            } while (System.nanoTime() < deadline)
            fail("손상된 외부 기록으로 조회가 계속 열려 있습니다")
        }

        fun awaitAdmissionUnavailable(duplicateBody: String) = awaitDuplicateStatus(duplicateBody, expected = 503)

        fun awaitAdmissionReady(duplicateBody: String) = awaitDuplicateStatus(duplicateBody, expected = 202)

        private fun awaitDuplicateStatus(
            body: String,
            expected: Int,
        ) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
            do {
                val response = submitAsync(body).get(15, TimeUnit.SECONDS)
                recordResponse(response)
                if (response.statusCode() == expected) return
                assertTrue(response.statusCode() in setOf(202, 503, 504), response.body())
                Thread.sleep(25)
            } while (System.nanoTime() < deadline)
            fail("동일 요청의 보호 상태가 $expected 로 바뀌지 않았습니다")
        }

        private fun cancellationBody(
            user: String,
            sequence: Int,
        ) = """{"userId":"$user","channel":0,"epoch":1,"sequence":$sequence,"expectedConfigurationVersion":1}"""

        private fun postAsync(
            path: String,
            body: String,
        ): CompletableFuture<HttpResponse<String>> {
            val request =
                request(path)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build()
            return client.sendAsync(request, HttpResponse.BodyHandlers.ofString())
        }

        private fun post(
            path: String,
            body: String,
            expectedStatus: Int,
            awaitReconnect: Boolean = false,
            awaitRecovery: Boolean = false,
        ): JsonNode {
            val request =
                request(path)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build()
            val deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos()
            while (true) {
                val response = client.send(request, HttpResponse.BodyHandlers.ofString())
                recordResponse(response)
                if (response.statusCode() == expectedStatus) return json.readTree(response.body())

                // 원본 자금 명령이 제출되지 않았다고 확정된 요청만 동일 본문으로 다시 보낸다.
                if ((awaitReconnect || awaitRecovery) && response.statusCode() == 503 && System.nanoTime() < deadline) {
                    val rejection = json.readTree(response.body())
                    val reason = rejection.path("reason").asString()
                    val retryableAfterReconnect = reason == "GATEWAY_UNAVAILABLE" || reason == "QUEUE_TIMEOUT"
                    if (rejection.path("status").asString() == "NOT_SUBMITTED" && (awaitRecovery || retryableAfterReconnect)) {
                        Thread.sleep(100)
                        continue
                    }
                }
                fail("POST $path 기대 상태 $expectedStatus. 마지막 응답 ${response.statusCode()}: ${response.body()}")
            }
        }

        private fun awaitGet(
            path: String,
            expected: String,
            matches: (JsonNode) -> Boolean,
        ): JsonNode {
            val request = request(path).GET().build()
            val deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos()
            do {
                val response = client.send(request, HttpResponse.BodyHandlers.ofString())
                recordResponse(response)
                val body = json.readTree(response.body())
                if (response.statusCode() == 200 && matches(body)) return body
                if (System.nanoTime() >= deadline) {
                    fail("GET $path 기대값 $expected. 마지막 응답 ${response.statusCode()}: ${response.body()}")
                }
                Thread.sleep(25)
            } while (true)
        }

        private fun request(path: String) = HttpRequest.newBuilder(URI.create("$url/api/trading/v3$path")).timeout(requestTimeout)
    }

    companion object {
        private const val MARKET = "BTC-USDT"
        private const val ORDERS = "/markets/$MARKET/orders"
        private const val NAMESPACE = "41:42"
        private val json = JsonMapper.builder().build()
        private val firstFillPostings =
            listOf(
                Posting("USER:seller:BTC:HOLD", "BTC", "DEBIT", 1),
                Posting("USER:seller:USDT:AVAILABLE", "USDT", "CREDIT", 99),
                Posting("SYSTEM:USDT:FEE_REVENUE", "USDT", "CREDIT", 1),
                Posting("USER:buyer:USDT:HOLD", "USDT", "DEBIT", 102),
                Posting("USER:buyer:BTC:AVAILABLE", "BTC", "CREDIT", 1),
                Posting("SYSTEM:USDT:FEE_REVENUE", "USDT", "CREDIT", 2),
            )
        private val sellTakerPostings =
            listOf(
                Posting("USER:buyer:USDT:HOLD", "USDT", "DEBIT", 101),
                Posting("USER:buyer:USDT:HOLD", "USDT", "DEBIT", 1),
                Posting("USER:buyer:USDT:AVAILABLE", "USDT", "CREDIT", 1),
                Posting("USER:buyer:BTC:AVAILABLE", "BTC", "CREDIT", 1),
                Posting("SYSTEM:USDT:FEE_REVENUE", "USDT", "CREDIT", 1),
                Posting("USER:seller:BTC:HOLD", "BTC", "DEBIT", 1),
                Posting("USER:seller:USDT:AVAILABLE", "USDT", "CREDIT", 98),
                Posting("SYSTEM:USDT:FEE_REVENUE", "USDT", "CREDIT", 2),
            )
        private val remainingFillPostings =
            listOf(
                Posting("USER:buyer:USDT:HOLD", "USDT", "DEBIT", 202),
                // 남은 예약 204 중 202를 쓰고 초과 예약 2를 가용 잔고로 돌린다.
                Posting("USER:buyer:USDT:HOLD", "USDT", "DEBIT", 2),
                Posting("USER:buyer:USDT:AVAILABLE", "USDT", "CREDIT", 2),
                Posting("USER:buyer:BTC:AVAILABLE", "BTC", "CREDIT", 2),
                Posting("SYSTEM:USDT:FEE_REVENUE", "USDT", "CREDIT", 2),
                Posting("USER:seller:BTC:HOLD", "BTC", "DEBIT", 2),
                Posting("USER:seller:USDT:AVAILABLE", "USDT", "CREDIT", 196),
                Posting("SYSTEM:USDT:FEE_REVENUE", "USDT", "CREDIT", 4),
            )

        private fun order(
            user: String,
            side: String,
            quantity: Int,
            sequence: Int,
            price: Int = 100,
        ) = """{"userId":"$user","channel":0,"epoch":1,"sequence":$sequence,"expectedConfigurationVersion":1,""" +
            """"side":"$side","orderType":"LIMIT","timeInForce":"GTC","price":$price,"quantity":$quantity}"""

        private fun readDatabase(jdbc: JdbcTemplate): DatabaseRows {
            val ledger =
                jdbc.query(
                    "select sequence, log_position, transactions::text from order_query.funds_ledger_batch " +
                        "where namespace = ? order by sequence",
                    { row, _ ->
                        val entries = json.readTree(row.getString("transactions")).values().toList()
                        Batch(row.getLong("sequence"), row.getLong("log_position"), entries)
                    },
                    NAMESPACE,
                )
            val settlements =
                jdbc.queryForList(
                    "select * from order_query.settlement_transaction where namespace = ? and market_id = ? order by engine_sequence",
                    NAMESPACE,
                    MARKET,
                )
            val postings =
                jdbc.queryForList(
                    "select * from order_query.settlement_posting where namespace = ? order by settlement_id, posting_sequence",
                    NAMESPACE,
                )
            val orders =
                jdbc.queryForList(
                    "select order_id, admission_sequence, record_payload::text from order_query.order_record " +
                        "where namespace = ? and market_id = ? order by admission_sequence",
                    NAMESPACE,
                    MARKET,
                )
            return DatabaseRows(ledger, settlements, postings, orders)
        }

        private fun postings(entry: JsonNode): List<Posting> =
            entry.path("postings").values().map { row ->
                Posting(
                    account = row.path("accountId").asString(),
                    asset = row.path("assetId").asString(),
                    side = row.path("side").asString(),
                    amount = row.path("amount").longValue(),
                )
            }
    }
}
