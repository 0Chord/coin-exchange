package com.exchange.core.api.trading.infrastructure.codec

import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedCommandEnvelope
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingCommand
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingReply
import com.exchange.core.api.trading.infrastructure.codec.order.AdmissionSettlementProgress
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCommand
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryEnvelope
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryReply
import com.exchange.core.common.Amount
import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.trading.request.AdmissionCode
import com.exchange.core.trading.request.AdmissionReceipt
import com.exchange.core.trading.request.OrderIntent
import com.exchange.core.trading.request.RequestToken
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.PolicyStamp
import com.exchange.core.trading.request.topology.TradingServiceRole
import org.junit.jupiter.api.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SharedAdmissionBatchCodecTest {
    private val codec = SplitOrderDeliveryCodec(inputContractVersion = 2, sharedAdmissionRequests = true)
    private val intent = OrderIntent(MarketId("BTC-USDT"), 1, Side.BUY, OrderType.LIMIT, TimeInForce.GTC, Price(100), Quantity(1))

    @Test
    fun `공유 원문의 시장과 회원 기대 버전이 다르면 묶음을 거부한다`() {
        val initial = intent.copy(expectedMarketRevision = 15, expectedMemberRevision = 0)
        for (count in listOf(32, 64)) {
            val commands = admissions(initial, count = count)

            fun encode(batch: List<SplitOrderDeliveryCommand.Control>) =
                codec.encodeSharedAdmissionBatch(1, batch, 1_344, true, true, allowCompactGtc64 = true)
            val decoded = assertIs<SplitOrderDeliveryCommand.ControlBatch>(codec.decode(assertNotNull(encode(commands))).command)
            assertEquals(commands.map { it.command }, decoded.commands.map { it.command })
            for (different in listOf(intent, initial.copy(expectedMarketRevision = 16), initial.copy(expectedMemberRevision = 1))) {
                assertNull(encode(commands.dropLast(1) + withIntent(commands.last(), different)))
            }
            assertFailsWith<IllegalArgumentException> { SplitOrderDeliveryCodec(1).encode(1, commands.first()) }
        }
    }

    @Test
    fun `정책이 있는 승인과 없는 승인이 섞이면 건별로 원문을 보낸다`() {
        val replies = acceptedReplies()
        val last = replies.last()
        val control = assertNotNull(last.control)
        val stamp = PolicyStamp(1, 4, 3, 1, "FREQUENT", true, "SPOT", "a".repeat(64), "b".repeat(64), "c".repeat(64))
        val receipt = assertNotNull(control.admission).copy(stamp = stamp)
        val revised = last.copy(control = control.copy(admission = receipt))
        assertNull(codec.encodeAcceptedReplies(replies.dropLast(1) + revised))
        val bytes = codec.encodeReply(revised)
        assertEquals(revised, codec.decodeReply(bytes))
        assertFailsWith<IllegalArgumentException> { SplitOrderDeliveryCodec(1).encodeReply(revised) }
    }

    @Test
    fun `같은 정책의 승인 32건은 개별 지문과 진행 순번을 보존하며 재시도 행에는 정책을 붙이지 않는다`() {
        val replies = policyReplies()
        val progress = AdmissionSettlementProgress(intent.marketId, 17)
        val retries =
            replies.map { row ->
                row.copy(code = "RETRYABLE_CAPACITY", control = row.control?.copy(code = "RETRYABLE_CAPACITY", admission = null))
            }
        val retryRows = replies.mapIndexed { index, row -> if (index in setOf(0, 9, 31)) retries[index] else row }
        val onlyLast = retries.dropLast(1) + replies.last()
        for ((page, frontier) in listOf(replies to null, replies to progress, retryRows to progress, onlyLast to progress)) {
            assertNull(codec.encodeAcceptedReplies(page, frontier, acceptsPolicyReplies = false))
            val bytes = assertNotNull(codec.encodeAcceptedReplies(page, frontier))
            val padded = byteArrayOf(1, 2) + bytes + 3.toByte()
            val expected = listOf(page.first().copy(settlementProgress = frontier)) + page.drop(1)
            assertEquals(expected, SplitOrderDeliveryCodec(2).decodeReplies(padded, 2, bytes.size))
            assertTrue(bytes.size < page.sumOf { codec.encodeReply(it).size })
            assertFailsWith<AdmissionMessageException> { SplitOrderDeliveryCodec(1).decodeReplies(bytes) }
            for (malformed in listOf(bytes.copyOf(bytes.size - 1), bytes + 0.toByte())) {
                buffer(malformed).putShort(0, (malformed.size - 8).toShort())
                assertFailsWith<AdmissionMessageException> { codec.decodeReplies(malformed) }
            }
            val downgraded = bytes.copyOf()
            buffer(downgraded).putShort(6, if (frontier == null) 0x7202 else 0x7302)
            assertFailsWith<AdmissionMessageException> { codec.decodeReplies(downgraded) }
        }
    }

    @Test
    fun `공유할 정책의 버전이나 회원 조건이 하나라도 다르면 개별 영수증을 유지한다`() {
        val replies = policyReplies()
        val last = replies.last()
        val control = assertNotNull(last.control)
        val receipt = assertNotNull(control.admission)
        val stamp = assertNotNull(receipt.stamp)
        val different =
            listOf(
                null,
                stamp.copy(configurationVersion = 2),
                stamp.copy(policyVersion = 5),
                stamp.copy(marketRevision = 2),
                stamp.copy(memberRevision = 7),
                stamp.copy(tierId = "VIP"),
                stamp.copy(assigned = false),
                stamp.copy(scheduleId = "OTHER"),
                stamp.copy(releaseHash = "4".repeat(64)),
                stamp.copy(configurationHash = "5".repeat(64)),
            )
        for (other in different) {
            val changed = last.copy(control = control.copy(admission = receipt.copy(stamp = other)))
            assertNull(codec.encodeAcceptedReplies(replies.dropLast(1) + changed))
            assertEquals(changed, codec.decodeReply(codec.encodeReply(changed)))
        }
    }

    @Test
    fun `정책 포함 응답을 받는 접수는 기존 요청과 버전으로 구분하고 두 버전 모두 재생한다`() {
        val policy = intent.copy(expectedMarketRevision = 3, expectedMemberRevision = 1)
        for ((count, progress) in listOf(32 to false, 32 to true, 64 to true)) {
            val commands = admissions(policy, count = count)
            val current = assertNotNull(codec.encodeSharedAdmissionBatch(1, commands, 1_344, true, progress, true))
            val previous = current.copyOf()
            val version =
                when {
                    count == 64 -> 0x5402
                    progress -> 0x5302
                    else -> 0x5202
                }
            buffer(previous).putShort(6, version.toShort())
            assertTrue(!current.contentEquals(previous))
            for (bytes in listOf(previous, current)) {
                val decoded = assertIs<SplitOrderDeliveryCommand.ControlBatch>(codec.decode(bytes).command)
                assertEquals(commands.map { it.command }, decoded.commands.map { it.command })
                assertEquals(bytes === current, decoded.acceptsPolicyReplies)
                assertContentEquals(bytes, codec.encode(1, decoded))
            }
        }
    }

    private fun policyReplies(): List<SplitOrderDeliveryReply> =
        acceptedReplies().mapIndexed { index, row ->
            val hash = (index + 1).toString(16).padStart(64, '0')
            val stamp = PolicyStamp(1, 4, 3, 1, "FREQUENT", true, "SPOT", "a".repeat(64), "b".repeat(64), hash)
            val control = assertNotNull(row.control)
            row.copy(control = control.copy(admission = assertNotNull(control.admission).copy(stamp = stamp)))
        }

    @Test
    fun `공통 접수 32건은 개별 correlation과 token을 보존하고 1344 byte 안에 들어간다`() {
        val commands = admissions()
        val bytes = assertNotNull(codec.encodeSharedAdmissionBatch(100, commands, 1_344))
        assertTrue(bytes.size <= 1_344)
        assertEquals(0x5102, buffer(bytes).getShort(6).toInt() and 65_535)
        val expected = commands.mapIndexed { index, command -> BoundedCommandEnvelope(100L + index, command.command) }
        val envelope = codec.decode(bytes)
        assertEquals(100L, envelope.correlationId)
        assertEquals(expected, assertIs<SplitOrderDeliveryCommand.ControlBatch>(envelope.command).commands)
        assertContentEquals(bytes, codec.encode(100, envelope.command))
        val padded = ByteArray(bytes.size + 7)
        bytes.copyInto(padded, 3)
        assertEquals(envelope, codec.decode(padded, 3, bytes.size))
        assertNull(codec.encodeSharedAdmissionBatch(100, commands, bytes.size - 1))
        val replayCodec = SplitOrderDeliveryCodec(2)
        assertEquals(envelope, replayCodec.decode(bytes))
        assertFailsWith<IllegalArgumentException> { replayCodec.encode(100, envelope.command) }
        assertFailsWith<IllegalArgumentException> { replayCodec.encodeSharedAdmissionBatch(100, commands, 1_344) }
        assertFailsWith<AdmissionMessageException> { SplitOrderDeliveryCodec(1).decode(bytes) }
        assertFailsWith<IllegalArgumentException> { SplitOrderDeliveryCodec(1, true) }
    }

    @Test
    fun `지정가 64건은 한 단편에서 기존 32건 두 묶음과 동일한 입력을 재생한다`() {
        val commands = admissions(count = 64)
        val first = 50_000L
        val replay = SplitOrderDeliveryCodec(2)
        val compact = assertNotNull(codec.encodeSharedAdmissionBatch(first, commands, 1_344, true, true, allowCompactGtc64 = true))
        val legacy =
            listOf(
                assertNotNull(codec.encodeSharedAdmissionBatch(first, commands.take(32), 1_344, true, true)),
                assertNotNull(codec.encodeSharedAdmissionBatch(first + 32, commands.drop(32), 1_344, true, true)),
            )
        assertEquals(0x5402, buffer(compact).getShort(6).toInt() and 65_535)
        assertTrue(compact.size <= 1_344 && compact.size < legacy.sumOf { it.size })
        val padded = byteArrayOf(1, 2) + compact + byteArrayOf(3)
        val decoded = assertIs<SplitOrderDeliveryCommand.ControlBatch>(replay.decode(padded, 2, compact.size).command)
        val separate = legacy.flatMap { assertIs<SplitOrderDeliveryCommand.ControlBatch>(replay.decode(it).command).commands }
        assertEquals(separate, decoded.commands)
        assertTrue(decoded.batchAcceptedReplies && decoded.includeSettlementProgress)
        assertContentEquals(compact, codec.encode(first, decoded))
        assertFailsWith<AdmissionMessageException> { SplitOrderDeliveryCodec(1).decode(compact) }
        assertFailsWith<IllegalArgumentException> { replay.encode(first, decoded) }
    }

    @Test
    fun `64건은 GTC 옵션과 전송 한도가 맞을 때만 사용하고 기존 32건은 그대로 보낸다`() {
        val commands = admissions(count = 64)
        val bytes = assertNotNull(codec.encodeSharedAdmissionBatch(100, commands, 1_344, true, true, allowCompactGtc64 = true))
        assertNull(codec.encodeSharedAdmissionBatch(100, commands, 1_344, true, true))
        assertNull(codec.encodeSharedAdmissionBatch(100, commands, bytes.size - 1, true, true, allowCompactGtc64 = true))
        assertNull(codec.encodeSharedAdmissionBatch(100, commands.dropLast(1), 1_344, true, true, allowCompactGtc64 = true))
        assertNull(codec.encodeSharedAdmissionBatch(100, commands, 1_344, true, false, allowCompactGtc64 = true))
        val changedPrice = withIntent(commands.last(), intent.copy(price = Price(101)))
        assertNull(codec.encodeSharedAdmissionBatch(100, commands.dropLast(1) + changedPrice, 1_344, true, true, allowCompactGtc64 = true))
        val market = admissions(marketBuyIntent(), count = 64)
        assertNull(codec.encodeSharedAdmissionBatch(100, market, 1_344, true, true, allowCompactGtc64 = true))
        val firstHalf = commands.take(32)
        assertContentEquals(
            codec.encodeSharedAdmissionBatch(100, firstHalf, 1_344, true, true),
            codec.encodeSharedAdmissionBatch(100, firstHalf, 1_344, true, true, allowCompactGtc64 = true),
        )
    }

    @Test
    fun `64건 접수의 비정규 정수와 마지막 행 손상은 전체 프레임을 거절한다`() {
        val commands = admissions(count = 64)
        val bytes =
            assertNotNull(codec.encodeSharedAdmissionBatch(Long.MAX_VALUE - 63, commands, 1_344, true, true, allowCompactGtc64 = true))
        val firstRow = 11 + (buffer(bytes).getShort(9).toInt() and 65_535)
        assertEquals(1, bytes[firstRow].toInt())
        val expandedDelta = bytes.copyOfRange(0, firstRow) + byteArrayOf(0x81.toByte(), 0) + bytes.copyOfRange(firstRow + 1, bytes.size)
        val malformed =
            listOf(
                expandedDelta,
                bytes.copyOf().also { it[firstRow] = 0 },
                bytes.copyOf().also { it[firstRow] = 2 },
                bytes.copyOf().also { it[8] = 63 },
                bytes.copyOf().also { it[it.lastIndex] = 0 },
                bytes.copyOf(bytes.size - 1),
                bytes.copyOf(bytes.size + 1),
            )
        for (frame in malformed) {
            buffer(frame).putShort(0, (frame.size - 8).toShort())
            assertFailsWith<AdmissionMessageException> { SplitOrderDeliveryCodec(2).decode(frame) }
        }
        val marketSeed = codec.encode(Long.MAX_VALUE - 63, admissions(marketBuyIntent()).first())
        assertFailsWith<AdmissionMessageException> { SplitOrderDeliveryCodec(2).decode(replaceSeed(bytes, marketSeed)) }
    }

    @Test
    fun `명시한 correlation의 증가 간격은 유지하고 중복 역순과 overflow는 거절한다`() {
        val commands = admissions().mapIndexed { index, command -> BoundedCommandEnvelope(100L + index * 2, command.command) }
        val batch = SplitOrderDeliveryCommand.ControlBatch(commands)
        assertEquals(SplitOrderDeliveryEnvelope(100, batch), codec.decode(codec.encode(100, batch)))
        val duplicate = commands.toMutableList()
        duplicate[31] = duplicate[31].copy(correlationId = duplicate[30].correlationId)
        assertFailsWith<IllegalArgumentException> { codec.encode(100, SplitOrderDeliveryCommand.ControlBatch(duplicate)) }
        duplicate[31] = duplicate[31].copy(correlationId = duplicate[30].correlationId - 1)
        assertFailsWith<IllegalArgumentException> { codec.encode(100, SplitOrderDeliveryCommand.ControlBatch(duplicate)) }
        assertFailsWith<IllegalArgumentException> { codec.encode(99, batch) }
        val largest = assertNotNull(codec.encodeSharedAdmissionBatch(Long.MAX_VALUE - 31, admissions(), 1_344))
        val largestBatch = assertIs<SplitOrderDeliveryCommand.ControlBatch>(codec.decode(largest).command)
        assertEquals(Long.MAX_VALUE, largestBatch.commands.last().correlationId)
        assertNull(codec.encodeSharedAdmissionBatch(Long.MAX_VALUE - 30, admissions(), 1_344))
        assertNull(codec.encodeSharedAdmissionBatch(0, admissions(), 1_344))
    }

    @Test
    fun `같은 시장가 매수나 매도 묶음은 기존 단건 주문 원본과 개별 token을 보존한다`() {
        val reader = SplitOrderDeliveryCodec(2)
        val replyModes = listOf(Triple(0x5902, false, false), Triple(0x5a02, true, false), Triple(0x5b02, true, true))
        for (market in listOf(marketBuyIntent(), marketSellIntent())) {
            val commands = admissions(market)
            val expected = commands.mapIndexed { index, command -> BoundedCommandEnvelope(100L + index, command.command) }
            for ((version, batchReplies, progress) in replyModes) {
                val bytes =
                    assertNotNull(
                        codec.encodeSharedAdmissionBatch(
                            100,
                            commands,
                            1_344,
                            batchAcceptedReplies = batchReplies,
                            includeSettlementProgress = progress,
                        ),
                    )
                assertTrue(bytes.size <= 1_344)
                assertEquals(version, buffer(bytes).getShort(6).toInt() and 65_535)
                val batch = SplitOrderDeliveryCommand.ControlBatch(expected, batchReplies, progress)
                assertEquals(SplitOrderDeliveryEnvelope(100, batch), reader.decode(bytes))
                assertContentEquals(bytes, codec.encode(100, batch))
                assertFailsWith<AdmissionMessageException> { SplitOrderDeliveryCodec(1).decode(bytes) }
            }
        }
    }

    @Test
    fun `지정가 IOC 묶음은 모든 접수의 opt-in과 개별 token 및 correlation을 재생한다`() {
        val replayCodec = SplitOrderDeliveryCodec(2)
        for (side in listOf(Side.BUY, Side.SELL)) {
            val immediate = intent.copy(side = side, timeInForce = TimeInForce.IOC)
            val oldRequests = admissions(immediate)
            val requests =
                oldRequests.map { control ->
                    val admission = assertIs<BoundedTradingCommand.Admit>(control.command)
                    control.copy(command = admission.copy(allowLimitIoc = true))
                }
            val bytes =
                assertNotNull(codec.encodeSharedAdmissionBatch(100, requests, 1_344, batchAcceptedReplies = true))
            val expected = requests.mapIndexed { index, control -> BoundedCommandEnvelope(100L + index, control.command) }
            val batch = SplitOrderDeliveryCommand.ControlBatch(expected, batchAcceptedReplies = true)
            assertEquals(SplitOrderDeliveryEnvelope(100, batch), replayCodec.decode(bytes))
            assertContentEquals(bytes, codec.encode(100, batch))
            assertNull(codec.encodeSharedAdmissionBatch(100, oldRequests, 1_344))
            assertNull(codec.encodeSharedAdmissionBatch(100, requests.dropLast(1) + oldRequests.last(), 1_344))
            assertNull(codec.encodeSharedAdmissionBatch(100, requests.dropLast(1) + admissions().last(), 1_344))
            val oldSeed = codec.encode(100, oldRequests.first())
            assertFailsWith<AdmissionMessageException> { replayCodec.decode(replaceSeed(bytes, oldSeed)) }
            assertEquals(SplitOrderDeliveryEnvelope(100, oldRequests.first()), replayCodec.decode(oldSeed))
        }
    }

    @Test
    fun `지정가 FOK 묶음은 매수 매도 각각의 원본과 토큰을 보존하고 섞인 요청을 거절한다`() {
        val replayCodec = SplitOrderDeliveryCodec(2)
        for (side in Side.entries) {
            val fok = intent.copy(side = side, timeInForce = TimeInForce.FOK)
            val requests = admissions(fok, allowLimitFok = true)
            val bytes = assertNotNull(codec.encodeSharedAdmissionBatch(100, requests, 1_344, batchAcceptedReplies = true))
            val expected = requests.mapIndexed { index, control -> BoundedCommandEnvelope(100L + index, control.command) }
            val batch = SplitOrderDeliveryCommand.ControlBatch(expected, batchAcceptedReplies = true)

            assertEquals(SplitOrderDeliveryEnvelope(100, batch), replayCodec.decode(bytes))
            assertContentEquals(bytes, codec.encode(100, batch))
            assertFailsWith<AdmissionMessageException> { SplitOrderDeliveryCodec(1).decode(bytes) }
            assertNull(codec.encodeSharedAdmissionBatch(100, admissions(fok), 1_344))
            assertNull(codec.encodeSharedAdmissionBatch(100, requests.dropLast(1) + admissions(fok).last(), 1_344))
            assertNull(codec.encodeSharedAdmissionBatch(100, requests.dropLast(1) + admissions().last(), 1_344))
            val differentPrice = withIntent(requests.last(), fok.copy(price = Price(101)))
            assertNull(codec.encodeSharedAdmissionBatch(100, requests.dropLast(1) + differentPrice, 1_344))
        }
        assertNull(codec.encodeSharedAdmissionBatch(100, admissions(marketSellIntent().copy(timeInForce = TimeInForce.FOK)), 1_344))
    }

    @Test
    fun `원본이 다른 주문과 32건 외의 입력은 기존 단건 형식으로 돌아간다`() {
        val commands = admissions()
        val market = withIntent(commands[31], marketSellIntent())
        val marketBuy = withIntent(commands[31], marketBuyIntent())
        val immediate = withIntent(commands[31], intent.copy(timeInForce = TimeInForce.IOC))
        val changed = withIntent(commands[31], intent.copy(price = Price(101)))
        val budget = withIntent(commands[31], intent.copy(quoteBudget = Amount(100)))
        for (last in listOf(market, marketBuy, immediate, changed, budget)) {
            assertNull(codec.encodeSharedAdmissionBatch(100, commands.dropLast(1) + last, 1_344))
        }
        assertNull(codec.encodeSharedAdmissionBatch(100, commands.take(31), 1_344))
        assertNull(codec.encodeSharedAdmissionBatch(100, commands + commands.last(), 1_344))
        for (command in listOf(commands.first(), market, marketBuy)) {
            val legacy = SplitOrderDeliveryCodec(2).encode(100, command)
            assertContentEquals(legacy, codec.encode(100, command))
            assertEquals(SplitOrderDeliveryEnvelope(100, command), codec.decode(legacy))
        }
    }

    @Test
    fun `시장가 공통 원본은 IOC와 방향에 맞는 수량 또는 예산만 허용한다`() {
        val buy = marketBuyIntent()
        val sell = marketSellIntent()
        val unsupported =
            listOf(
                buy.copy(timeInForce = TimeInForce.GTC),
                buy.copy(price = Price(100)),
                buy.copy(quantity = Quantity(1)),
                buy.copy(quoteBudget = null),
                sell.copy(quantity = null),
                sell.copy(quoteBudget = Amount(100)),
            )
        for (malformed in unsupported) {
            assertNull(codec.encodeSharedAdmissionBatch(100, admissions(malformed), 1_344))
        }
        val buys = admissions(buy)
        assertNull(codec.encodeSharedAdmissionBatch(100, buys.dropLast(1) + withIntent(buys.last(), sell), 1_344))
        val differentBudget = withIntent(buys.last(), buy.copy(quoteBudget = Amount(101)))
        assertNull(codec.encodeSharedAdmissionBatch(100, buys.dropLast(1) + differentBudget, 1_344))
    }

    @Test
    fun `마지막 token과 correlation까지 검증하고 잘린 행 초과 개수 뒤쪽 bytes를 거절한다`() {
        val bytes = assertNotNull(codec.encodeSharedAdmissionBatch(100, admissions(), 1_344))
        val invalid = mutableListOf<ByteArray>()
        invalid += bytes.copyOf().also { buffer(it).putLong(it.size - 8, 0) }
        invalid += bytes.copyOf().also { buffer(it).putLong(it.size - 16, 0) }
        invalid += bytes.copyOf().also { buffer(it).putInt(it.size - 20, -1) }
        invalid += bytes.copyOf().also { it[it.size - 23] = 0xc0.toByte() }
        invalid += bytes.copyOf().also { it[it.size - 22] = ':'.code.toByte() }
        invalid += bytes.copyOf().also { buffer(it).putLong(it.size - 32, 130) }
        invalid += bytes.copyOf().also { buffer(it).putLong(it.size - 32, Long.MIN_VALUE) }
        invalid += bytes.copyOf().also { it[8] = 33 }
        invalid += bytes.copyOf().also { it[8] = 31 }
        invalid += bytes.copyOf(bytes.size - 1).also { buffer(it).putShort(0, (it.size - 8).toShort()) }
        invalid += bytes.copyOf(bytes.size + 1).also { buffer(it).putShort(0, (it.size - 8).toShort()) }
        invalid += bytes.copyOf(1_345).also { buffer(it).putShort(0, (it.size - 8).toShort()) }
        for (malformed in invalid) {
            assertFailsWith<AdmissionMessageException> { codec.decode(malformed) }
            assertFailsWith<AdmissionMessageException> { SplitOrderDeliveryCodec(2).decode(malformed) }
        }
    }

    @Test
    fun `원본의 주문 유형과 묶음 헤더가 다르거나 필드가 잘못되면 전체 묶음을 거절한다`() {
        val bytes = assertNotNull(codec.encodeSharedAdmissionBatch(100, admissions(), 1_344))
        val market = admissions(marketSellIntent()).first()
        assertFailsWith<AdmissionMessageException> { codec.decode(replaceSeed(bytes, codec.encode(100, market))) }
        val marketBytes = assertNotNull(codec.encodeSharedAdmissionBatch(100, admissions(marketSellIntent()), 1_344))
        assertFailsWith<AdmissionMessageException> { codec.decode(replaceSeed(marketBytes, codec.encode(100, admissions().first()))) }
        val corruptedMarketToken = marketBytes.copyOf().also { buffer(it).putLong(it.size - 16, 0) }
        assertFailsWith<AdmissionMessageException> { SplitOrderDeliveryCodec(2).decode(corruptedMarketToken) }
        for (frame in listOf(bytes, marketBytes)) {
            val seedLength = buffer(frame).getShort(9).toInt() and 65_535
            val seed = frame.copyOfRange(11, 11 + seedLength)
            for (extra in listOf(byteArrayOf(0x08, 100), byteArrayOf(0xf8.toByte(), 0x07, 1))) {
                val malformed = seed + extra
                buffer(malformed).putShort(0, (malformed.size - 8).toShort())
                assertFailsWith<AdmissionMessageException> { codec.decode(replaceSeed(frame, malformed)) }
            }
        }
    }

    @Test
    fun `응답 묶음을 요청해도 접수 원본과 개별 최초 영수증이 모두 같다`() {
        val legacy = assertNotNull(codec.encodeSharedAdmissionBatch(100, admissions(), 1_344))
        val requested = assertNotNull(codec.encodeSharedAdmissionBatch(100, admissions(), 1_344, batchAcceptedReplies = true))
        val original = assertIs<SplitOrderDeliveryCommand.ControlBatch>(codec.decode(legacy).command)
        val batched = assertIs<SplitOrderDeliveryCommand.ControlBatch>(SplitOrderDeliveryCodec(2).decode(requested).command)
        assertEquals(original.copy(batchAcceptedReplies = true), batched)
        val withProgress =
            assertNotNull(
                codec.encodeSharedAdmissionBatch(
                    100,
                    admissions(),
                    1_344,
                    batchAcceptedReplies = true,
                    includeSettlementProgress = true,
                ),
            )
        val progressRequest = assertIs<SplitOrderDeliveryCommand.ControlBatch>(SplitOrderDeliveryCodec(2).decode(withProgress).command)
        assertEquals(batched.copy(includeSettlementProgress = true), progressRequest)
        assertFailsWith<AdmissionMessageException> { SplitOrderDeliveryCodec(1).decode(withProgress) }
        val firstUserLength = 11 + (buffer(requested).getShort(9).toInt() and 65_535) + Long.SIZE_BYTES
        val wrappedLength =
            byteArrayOf(
                (requested[firstUserLength].toInt() or 128).toByte(),
                128.toByte(),
                128.toByte(),
                128.toByte(),
                16,
            )
        val malformedRequest =
            requested.copyOfRange(0, firstUserLength) + wrappedLength +
                requested.copyOfRange(firstUserLength + 1, requested.size)
        buffer(malformedRequest).putShort(0, (malformedRequest.size - 8).toShort())
        assertFailsWith<AdmissionMessageException> { codec.decode(malformedRequest) }

        val replies = acceptedReplies()
        val encoded = assertNotNull(codec.encodeAcceptedReplies(replies))
        assertEquals(replies, SplitOrderDeliveryCodec(2).decodeReplies(encoded))
        val progress = AdmissionSettlementProgress(intent.marketId, Long.MAX_VALUE)
        val encodedProgress = assertNotNull(codec.encodeAcceptedReplies(replies, progress))
        val expectedProgressReplies = listOf(replies.first().copy(settlementProgress = progress)) + replies.drop(1)
        assertEquals(expectedProgressReplies, SplitOrderDeliveryCodec(2).decodeReplies(encodedProgress))
        assertFailsWith<AdmissionMessageException> { SplitOrderDeliveryCodec(1).decodeReplies(encodedProgress) }
        val marketStart = 10 + (buffer(encodedProgress).getShort(8).toInt() and 65_535)
        val negativeProgress = encodedProgress.copyOf()
        buffer(negativeProgress).putLong(marketStart + 1 + intent.marketId.value.length, -1)
        assertFailsWith<AdmissionMessageException> { codec.decodeReplies(negativeProgress) }
        val malformedProgressMarket = encodedProgress.copyOf().also { it[marketStart] = 0 }
        assertFailsWith<AdmissionMessageException> { codec.decodeReplies(malformedProgressMarket) }
        val malformedProgressTail = encodedProgress.copyOf(encodedProgress.size - 1)
        buffer(malformedProgressTail).putShort(0, (malformedProgressTail.size - 8).toShort())
        assertFailsWith<AdmissionMessageException> { codec.decodeReplies(malformedProgressTail) }

        val retries =
            replies.map {
                it.copy(code = "RETRYABLE_CAPACITY", control = it.control?.copy(code = "RETRYABLE_CAPACITY", admission = null))
            }
        val mixed = listOf(retries.first()) + replies.subList(1, replies.lastIndex) + retries.last()
        assertNull(codec.encodeAcceptedReplies(mixed))
        for (admissionReplies in listOf(mixed, retries)) {
            val bytes = assertNotNull(codec.encodeAcceptedReplies(admissionReplies, progress))
            val expected = listOf(admissionReplies.first().copy(settlementProgress = progress)) + admissionReplies.drop(1)
            assertEquals(expected, SplitOrderDeliveryCodec(2).decodeReplies(bytes))
            val wrongBitmap = bytes.copyOf()
            val bitmapOffset = marketStart + 1 + intent.marketId.value.length + Long.SIZE_BYTES
            buffer(wrongBitmap).putInt(bitmapOffset, 0)
            assertFailsWith<AdmissionMessageException> { codec.decodeReplies(wrongBitmap) }
        }
        val unsupported =
            replies.first().copy(
                code = "NOT_READY",
                control = replies.first().control?.copy(code = "NOT_READY", admission = null),
            )
        assertNull(codec.encodeAcceptedReplies(listOf(unsupported) + replies.drop(1), progress))
        val retryWithReceipt =
            replies.first().copy(
                code = "RETRYABLE_CAPACITY",
                control = replies.first().control?.copy(code = "RETRYABLE_CAPACITY"),
            )
        assertNull(codec.encodeAcceptedReplies(listOf(retryWithReceipt) + replies.drop(1), progress))
        val firstCorrelation = 10 + (buffer(encoded).getShort(8).toInt() and 65_535)
        val malformedReply =
            encoded.copyOfRange(0, firstCorrelation) +
                byteArrayOf((100 or 128).toByte(), 0) + encoded.copyOfRange(firstCorrelation + 1, encoded.size)
        buffer(malformedReply).putShort(0, (malformedReply.size - 8).toShort())
        assertFailsWith<AdmissionMessageException> { codec.decodeReplies(malformedReply) }
        assertTrue(encoded.size < replies.sumOf { codec.encodeReply(it).size })
        assertNull(codec.encodeAcceptedReplies(replies.dropLast(1) + replies.last().copy(code = "RETRYABLE_CAPACITY")))
        assertNull(codec.encodeAcceptedReplies(replies.dropLast(1) + replies.last().copy(appliedLogPosition = 288)))
        assertFailsWith<AdmissionMessageException> { SplitOrderDeliveryCodec(1).decodeReplies(encoded) }
        for (size in listOf(encoded.size - 1, encoded.size + 1)) {
            val malformed = encoded.copyOf(size)
            buffer(malformed).putShort(0, (size - 8).toShort())
            assertFailsWith<AdmissionMessageException> { codec.decodeReplies(malformed) }
        }
    }

    @Test
    fun `첫 접수 응답에 마켓 준비 지문이 있으면 단건과 공통 헤더 모두 거절한다`() {
        val replies = acceptedReplies()
        val first = replies.first().copy(preparedActivationSha256 = "f".repeat(64))
        val batch = listOf(first) + replies.drop(1)
        val progress = AdmissionSettlementProgress(intent.marketId, 7)
        assertFailsWith<IllegalArgumentException> { codec.encodeReply(first) }
        assertFailsWith<IllegalArgumentException> { codec.encodeAcceptedReplies(batch) }
        assertFailsWith<IllegalArgumentException> { codec.encodeAcceptedReplies(batch, progress) }
    }

    @Test
    fun `접수 응답 중간이나 끝에 마켓 준비 지문이 섞이면 생략해서 전송하지 않는다`() {
        val replies = acceptedReplies()
        val progress = AdmissionSettlementProgress(intent.marketId, 7)
        for (index in listOf(1, replies.lastIndex)) {
            val invalid = replies[index].copy(preparedActivationSha256 = "f".repeat(64))
            assertFailsWith<IllegalArgumentException> { codec.encodeReply(invalid) }
            val batch = replies.toMutableList()
            batch[index] = invalid
            assertNull(codec.encodeAcceptedReplies(batch))
            assertNull(codec.encodeAcceptedReplies(batch, progress))
        }
    }

    @Test
    fun `마지막 접수 응답의 출처나 승인 결과가 다르면 공통 헤더를 사용하지 않는다`() {
        val replies = acceptedReplies()
        val last = replies.last()
        val control = assertNotNull(last.control)
        val invalidRows =
            listOf(
                last.copy(topologySha256 = "b".repeat(64)),
                last.copy(lineage = ClusterLineage(8, 9)),
                last.copy(lifecycle = null),
                last.copy(control = control.copy(epoch = 1)),
                last.copy(control = control.copy(correlationId = last.correlationId + 1)),
                last.copy(control = control.copy(appliedLogPosition = last.appliedLogPosition + 32)),
                last.copy(control = control.copy(lineage = ClusterLineage(8, 9))),
            )
        for (row in invalidRows) {
            assertNull(codec.encodeAcceptedReplies(replies.dropLast(1) + row))
        }
    }

    private fun acceptedReplies(): List<SplitOrderDeliveryReply> {
        val lineage = ClusterLineage(3, 4)
        return List(32) { index ->
            val correlation = 100L + index
            val receipt = AdmissionReceipt(AdmissionCode.ACCEPTED, OrderId("order-$index"), index + 1L, index + 100L)
            SplitOrderDeliveryReply(
                correlation,
                "ACCEPTED",
                TradingServiceRole.FUNDS,
                lineage,
                "a".repeat(64),
                256,
                control = BoundedTradingReply(correlation, "ACCEPTED", 256, receipt, lineage = lineage),
                lifecycle = "RUNNING",
            )
        }
    }

    private fun marketSellIntent(): OrderIntent =
        intent.copy(side = Side.SELL, orderType = OrderType.MARKET, timeInForce = TimeInForce.IOC, price = null)

    private fun marketBuyIntent(): OrderIntent =
        intent.copy(orderType = OrderType.MARKET, timeInForce = TimeInForce.IOC, price = null, quantity = null, quoteBudget = Amount(100))

    private fun withIntent(
        command: SplitOrderDeliveryCommand.Control,
        intent: OrderIntent,
    ): SplitOrderDeliveryCommand.Control {
        val admission = command.command as BoundedTradingCommand.Admit
        return command.copy(command = admission.copy(intent = intent))
    }

    private fun admissions(
        orderIntent: OrderIntent = intent,
        allowLimitFok: Boolean = false,
        count: Int = 32,
    ): List<SplitOrderDeliveryCommand.Control> =
        List(count) { index ->
            val token = RequestToken(UserId("u${index.toString().padStart(2, '0')}"), index, 1, index + 1L)
            SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Admit(token, orderIntent, allowLimitFok = allowLimitFok))
        }

    private fun buffer(bytes: ByteArray): ByteBuffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

    private fun replaceSeed(
        bytes: ByteArray,
        seed: ByteArray,
    ): ByteArray {
        val seedLength = buffer(bytes).getShort(9).toInt() and 65_535
        val result = bytes.copyOfRange(0, 11) + seed + bytes.copyOfRange(11 + seedLength, bytes.size)
        buffer(result).putShort(0, (result.size - 8).toShort()).putShort(9, seed.size.toShort())
        return result
    }
}
