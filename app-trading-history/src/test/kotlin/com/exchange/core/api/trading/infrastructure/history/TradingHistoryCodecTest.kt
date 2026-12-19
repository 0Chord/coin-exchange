package com.exchange.core.api.trading.infrastructure.history

import com.exchange.core.api.trading.infrastructure.history.record.TradingHistoryCodec
import com.exchange.core.common.Price
import com.exchange.core.common.UserId
import com.exchange.core.ledger.transaction.LedgerTransaction
import com.exchange.core.market.OrderRules
import com.exchange.core.market.PriceTickBand
import com.exchange.core.matching.command.SubmitOrderCommand
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.trading.admission.OrderAdmissionResult
import com.exchange.core.trading.history.AdmissionDecision
import com.exchange.core.trading.history.TradingHistoryValues
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.util.zip.CRC32C
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class TradingHistoryCodecTest {
    private val codec = TradingHistoryCodec(1_024 * 1_024)

    @Test
    fun `기존 v1과 v2의 거절 이력을 그대로 읽고 만료 없는 요청은 이전 v2와 같은 바이트로 저장한다`() {
        val fixture = TradingHistoryFixture()
        val legacy = originalRejectionFrame(version = 1)
        val previous = originalRejectionFrame(version = 2)
        for (bytes in listOf(legacy, previous)) {
            val request = codec.decodeStoredRequest(bytes) { error("거절 기록은 승인 이력을 읽지 않는다") }
            assertEquals("request-1", request.requestId)
            assertEquals(fixture.order("1", "buyer", Side.BUY), request.order)
            assertEquals(fixture.market, request.market)
            assertEquals(fixture.policy, request.feePolicySnapshot)
            assertEquals("reserve-1", request.ledgerTransactionId)
            assertEquals(fixture.time, request.occurredAt)
            assertEquals(AdmissionDecision.Rejected(OrderAdmissionResult.Reason.DUPLICATE_ORDER), request.result)
            assertContentEquals(previous, codec.encodeRequest(request))
        }
    }

    @Test
    fun `고정 호가의 일반 주문과 GTD 거절 이력을 복원하고 지원하지 않는 버전은 거절한다`() {
        for (version in 2..3) {
            val frame = originalRejectionFrame(version)
            val restored = codec.decodeRequest(frame)
            assertTrue(restored.market.rules.isFixed)
            assertEquals(if (version == 3) Long.MAX_VALUE else null, restored.order.expiresAtEpochMillis)
            assertContentEquals(frame, codec.encodeRequest(restored))
            for (invalidVersion in listOf(4, 5, 6, 9)) {
                val invalid = ByteBuffer.wrap(frame.copyOf()).putInt(4, invalidVersion).array()
                assertFailsWith<IllegalStateException> { codec.decodeRequest(invalid) }
            }
        }
    }

    @Test
    fun `직접 등록한 호가표도 승인 원문과 참조 이력에서 동일하게 복원한다`() {
        val quote = TradingHistoryFixture().market.quoteAssetId
        val bands = listOf(PriceTickBand(100_000_000, 100_000_000))
        assertPolicyFrames(OrderRules.initial(quote, 8, bands, 500_000_000_000, 900_000_000_000), 7)
    }

    private fun assertPolicyFrames(
        rules: OrderRules,
        expectedVersion: Int,
    ) {
        val fixture = TradingHistoryFixture().apply { funding("seller", "BTC", 5_000) }
        val market = fixture.market.copy(baseAssetScale = 8, priceTick = 100_000_000, rules = rules)
        val order = fixture.order("btc", "seller", Side.SELL, 5_000).copy(price = Price(10_000_000_000_000_000))
        val decision = fixture.state.admit("request", order, market, fixture.policy, "reserve", fixture.time)
        val admission = assertIs<AdmissionDecision.Accepted>(decision).record
        val request =
            fixture.state
                .snapshot()
                .requests
                .single()
        val completion = fixture.execute(admission)
        val admissionBytes = codec.encodeAdmission(admission)
        val requestBytes = codec.encodeRequest(request)
        val completionBytes = codec.encodeCompletion(completion)
        val requestRef = codec.encodeReferencedRequest(request)
        val completionRef = codec.encodeReferencedCompletion(completion)
        for (bytes in listOf(admissionBytes, requestBytes, completionBytes, requestRef, completionRef)) {
            assertEquals(expectedVersion, ByteBuffer.wrap(bytes).getInt(4))
        }
        val restored = codec.decodeAdmission(admissionBytes)
        assertEquals(market, restored.candidate.market)
        assertEquals(market, codec.decodeRequest(requestBytes).market)
        val full = codec.decodeCompletion(completionBytes)
        val referenced = codec.decodeStoredCompletion(completionRef) { restored }
        for (record in listOf(completion, full, referenced)) {
            assertEquals(market, record.settlement.market)
            assertEquals(market, assertIs<SubmitOrderCommand>(record.matchingResult.command).marketDefinition)
        }
        assertContentEquals(requestBytes, codec.encodeRequest(codec.decodeStoredRequest(requestRef) { restored }))
        assertContentEquals(completionBytes, codec.encodeCompletion(referenced))

        val fixed = TradingHistoryFixture().apply { funding("seller", "BTC", 5_000) }
        val other =
            fixed.state.admit(
                "request",
                order,
                market.copy(rules = OrderRules.fixed(market.priceTick)),
                fixed.policy,
                "reserve",
                fixed.time,
            )
        val sameSequence = assertIs<AdmissionDecision.Accepted>(other).record
        assertEquals(admission.sequence, sameSequence.sequence)
        val old = codec.decodeCompletion(codec.encodeCompletion(fixed.execute(sameSequence)))
        assertEquals(null, assertIs<SubmitOrderCommand>(old.matchingResult.command).marketDefinition)
        assertFailsWith<IllegalStateException> { codec.decodeStoredRequest(requestRef) { sameSequence } }
        assertFailsWith<IllegalStateException> { codec.decodeStoredCompletion(completionRef) { sameSequence } }
        for (version in listOf(3, 5, 8)) {
            ByteBuffer.wrap(admissionBytes).putInt(4, version)
            assertFailsWith<IllegalStateException> { codec.decodeAdmission(admissionBytes) }
        }
    }

    @Test
    fun `만료 시각은 GTD 거절에만 쓰고 기존 요청과 다른 종류의 프레임 버전은 유지한다`() {
        val fixture = TradingHistoryFixture().apply { completedTrade() }
        val request = fixture.batches.mapNotNull { it.request }.last()
        val ordinary = codec.encodeRequest(request)
        assertEquals(2, ByteBuffer.wrap(ordinary).getInt(4))
        val expiry = request.order.copy(timeInForce = TimeInForce.GTD, expiresAtEpochMillis = Long.MAX_VALUE)
        val timed =
            TradingHistoryValues.requestRecord(
                request.requestId,
                expiry,
                fixture.market,
                fixture.policy,
                request.ledgerTransactionId,
                fixture.time,
                AdmissionDecision.Rejected(OrderAdmissionResult.Reason.UNSUPPORTED_ORDER_CONDITION),
            )
        val frame = codec.encodeRequest(timed)
        assertEquals(3, ByteBuffer.wrap(frame).getInt(4))
        assertEquals(expiry, codec.decodeRequest(frame).order)

        val tick = fixture.market.priceTick
        val rules = OrderRules.initial(fixture.market.quoteAssetId, 0, listOf(PriceTickBand(tick, tick)), 1, 1_000_000)
        val configured =
            TradingHistoryValues.requestRecord(
                request.requestId,
                expiry,
                fixture.market.copy(rules = rules),
                fixture.policy,
                request.ledgerTransactionId,
                fixture.time,
                AdmissionDecision.Rejected(OrderAdmissionResult.Reason.UNSUPPORTED_ORDER_CONDITION),
            )
        val timedRules = codec.encodeRequest(configured)
        assertEquals(8, ByteBuffer.wrap(timedRules).getInt(4))
        val restored = codec.decodeRequest(timedRules)
        assertEquals(expiry, restored.order)
        assertEquals(rules, restored.market.rules)
        assertContentEquals(timedRules, codec.encodeRequest(restored))
        ByteBuffer.wrap(timedRules).putInt(4, 7)
        assertFailsWith<IllegalStateException> { codec.decodeRequest(timedRules) }

        ByteBuffer.wrap(frame).putInt(4, 2)
        assertFailsWith<IllegalStateException> { codec.decodeRequest(frame) }
        ByteBuffer.wrap(ordinary).putInt(4, 3)
        assertFailsWith<IllegalStateException> { codec.decodeRequest(ordinary) }
        val admission = codec.encodeAdmission(fixture.batches.firstNotNullOf { it.admission })
        ByteBuffer.wrap(admission).putInt(4, 3)
        assertFailsWith<IllegalStateException> { codec.decodeAdmission(admission) }
    }

    @Test
    fun `empty UTF16 fields keep their length prefixes and repeated encodes own independent frames`() {
        val fixture = TradingHistoryFixture().apply { funding("seller", "BTC", 100) }
        val original =
            fixture.batches
                .single()
                .ledgerTransactions
                .single()
        val empty = LedgerTransaction("", "", original.transactionType, original.occurredAt, original.postings)
        val expected = originalTransactionFrame(empty)
        val first = codec.encodeTransaction(empty)
        assertContentEquals(expected, first)
        val restored = codec.decodeTransaction(first)
        assertEquals("", restored.ledgerTransactionId)
        assertEquals("", restored.sourceEventId)

        // 뒤 프레임이 초기 버퍼보다 훨씬 커져도 앞선 결과를 바꾸어서는 안 된다.
        val large =
            LedgerTransaction(
                "가".repeat(800) + "\uD800\u0000\uDFFF",
                "",
                original.transactionType,
                original.occurredAt,
                original.postings,
            )
        val largeExpected = originalTransactionFrame(large)
        val exact = TradingHistoryCodec(largeExpected.size)
        assertContentEquals(largeExpected, exact.encodeTransaction(large))
        assertFailsWith<IllegalStateException> { TradingHistoryCodec(largeExpected.size - 1).encodeTransaction(large) }
        assertContentEquals(expected, first)
        first[0] = 0
        val next = codec.encodeTransaction(empty)
        assertTrue(first !== next)
        assertContentEquals(expected, next)
    }

    @Test
    fun `eager full frames reject nonpositive admission sequences before encoding`() {
        val fixture = TradingHistoryFixture().apply { completedTrade() }
        val invalid =
            fixture.batches
                .mapNotNull { it.admission }
                .first()
                .withInvalidSequence()
        assertFailsWith<IllegalStateException> { codec.encodeAdmission(invalid) }
        val original = fixture.batches.mapNotNull { it.request }.first()
        val request =
            TradingHistoryValues.requestRecord(
                original.requestId,
                original.order,
                original.market,
                original.feePolicySnapshot,
                original.ledgerTransactionId,
                original.occurredAt,
                AdmissionDecision.Accepted(invalid),
            )
        assertFailsWith<IllegalStateException> { codec.encodeRequest(request) }
    }

    @Test
    fun `referenced frames restore the exact original request and completion while legacy frames stay readable`() {
        val fixture = TradingHistoryFixture().apply { completedTrade() }
        val admissions = fixture.batches.mapNotNull { it.admission }.associateBy { it.sequence }
        for (batch in fixture.batches) {
            batch.request?.let { request ->
                val full = codec.encodeRequest(request)
                assertContentEquals(full, codec.encodeRequest(codec.decodeStoredRequest(full) { error("unexpected reference") }))
                if (request.result is AdmissionDecision.Accepted) {
                    val referenced = codec.encodeReferencedRequest(request)
                    assertEquals(7, ByteBuffer.wrap(referenced).getInt(8))
                    assertTrue(referenced.size < full.size)
                    assertContentEquals(full, codec.encodeRequest(codec.decodeStoredRequest(referenced, admissions::get)))
                }
            }
            batch.completion?.let { completion ->
                val full = codec.encodeCompletion(completion)
                assertContentEquals(full, codec.encodeCompletion(codec.decodeStoredCompletion(full) { error("unexpected reference") }))
                val referenced = codec.encodeReferencedCompletion(completion)
                assertEquals(8, ByteBuffer.wrap(referenced).getInt(8))
                assertTrue(referenced.size < full.size)
                assertContentEquals(full, codec.encodeCompletion(codec.decodeStoredCompletion(referenced, admissions::get)))
            }
        }
    }

    @Test
    fun `referenced frames reject missing or mismatched admissions and validate checksum before lookup`() {
        val fixture = TradingHistoryFixture().apply { completedTrade() }
        val admissions = fixture.batches.mapNotNull { it.admission }
        val request = fixture.batches.mapNotNull { it.request }.first()
        val requestBytes = codec.encodeReferencedRequest(request)
        val completionBytes = codec.encodeReferencedCompletion(fixture.batches.mapNotNull { it.completion }.first())
        assertFailsWith<IllegalStateException> { codec.decodeStoredRequest(requestBytes) { null } }
        assertFailsWith<IllegalStateException> { codec.decodeStoredCompletion(completionBytes) { null } }
        assertFailsWith<IllegalStateException> { codec.decodeStoredRequest(requestBytes) { admissions.last() } }
        assertFailsWith<IllegalStateException> { codec.decodeStoredCompletion(completionBytes) { admissions.last() } }
        var lookups = 0
        val corrupt = completionBytes.copyOf().apply { this[16] = (this[16].toInt() xor 1).toByte() }
        assertFailsWith<IllegalStateException> {
            codec.decodeStoredCompletion(corrupt) {
                lookups++
                admissions.first()
            }
        }
        assertEquals(0, lookups)
        val invalidSequence = completionBytes.copyOf()
        ByteBuffer.wrap(invalidSequence).putLong(16, 0)
        val checksum = CRC32C().apply { update(invalidSequence, 16, invalidSequence.size - 20) }.value.toInt()
        ByteBuffer.wrap(invalidSequence).putInt(invalidSequence.size - 4, checksum)
        assertFailsWith<IllegalStateException> { codec.decodeStoredCompletion(invalidSequence) { admissions.first() } }
    }

    @Test
    fun `referenced completion retains its exact value limit`() {
        val fixture = TradingHistoryFixture().apply { completedTrade() }
        val completion = fixture.batches.mapNotNull { it.completion }.last()
        val bytes = codec.encodeReferencedCompletion(completion)
        assertTrue(bytes.size > 1_024)
        val exact = TradingHistoryCodec(bytes.size)
        assertContentEquals(bytes, exact.encodeReferencedCompletion(completion))
        assertContentEquals(
            codec.encodeCompletion(completion),
            codec.encodeCompletion(exact.decodeStoredCompletion(bytes) { completion.admission }),
        )
        assertFailsWith<IllegalStateException> { TradingHistoryCodec(bytes.size - 1).encodeReferencedCompletion(completion) }
        assertFailsWith<IllegalStateException> {
            TradingHistoryCodec(bytes.size - 1).decodeStoredCompletion(bytes) { completion.admission }
        }
    }

    @Test
    fun `all original values survive explicit binary round trip including nanos and settlement`() {
        val fixture = TradingHistoryFixture().apply { completedTrade() }
        for (batch in fixture.batches) {
            batch.request?.let {
                assertContentEquals(
                    codec.encodeRequest(it),
                    codec.encodeRequest(codec.decodeRequest(codec.encodeRequest(it))),
                )
            }
            batch.admission?.let {
                assertContentEquals(codec.encodeAdmission(it), codec.encodeAdmission(codec.decodeAdmission(codec.encodeAdmission(it))))
            }
            batch.completion?.let {
                assertContentEquals(codec.encodeCompletion(it), codec.encodeCompletion(codec.decodeCompletion(codec.encodeCompletion(it))))
            }
            batch.preparation?.let {
                assertContentEquals(
                    codec.encodePreparation(it),
                    codec.encodePreparation(codec.decodePreparation(codec.encodePreparation(it))),
                )
            }
            batch.reservations.forEach {
                assertContentEquals(
                    codec.encodeReservation(it),
                    codec.encodeReservation(codec.decodeReservation(codec.encodeReservation(it))),
                )
            }
            batch.ledgerTransactions.forEach {
                assertContentEquals(
                    codec.encodeTransaction(it),
                    codec.encodeTransaction(codec.decodeTransaction(codec.encodeTransaction(it))),
                )
            }
        }
        val completed = fixture.batches.mapNotNull { it.completion }.last()
        val restored = codec.decodeCompletion(codec.encodeCompletion(completed))
        assertEquals(123457578, restored.occurredAt.nano)
        assertEquals(completed.matchingResult, restored.matchingResult)
        assertEquals(completed.settlement.balanceChanges, restored.settlement.balanceChanges)
        assertEquals(completed.settlement.reservationChanges, restored.settlement.reservationChanges)
        assertEquals(
            completed.settlement.settlements
                .single()
                .transaction.postings,
            restored.settlement.settlements
                .single()
                .transaction.postings,
        )
    }

    @Test
    fun `UTF16 code units survive without replacement or normalization`() {
        val fixture = TradingHistoryFixture()
        val request =
            TradingHistoryValues.requestRecord(
                "request\uD800",
                fixture.order("order\uDC00", "user\uD800", Side.BUY),
                fixture.market,
                fixture.policy,
                "ledger\uDC00",
                fixture.time,
                AdmissionDecision.Rejected(OrderAdmissionResult.Reason.DUPLICATE_ORDER),
            )
        val restored = codec.decodeRequest(codec.encodeRequest(request))
        assertEquals(request.requestId, restored.requestId)
        assertEquals(UserId("user\uD800"), restored.order.userId)
        assertEquals(request.order, restored.order)
        assertEquals(request.ledgerTransactionId, restored.ledgerTransactionId)
    }

    @Test
    fun `bulk UTF16 writes preserve the original frame and exact value size limit across chunks`() {
        val fixture = TradingHistoryFixture().apply { funding("seller", "BTC", 100) }
        val original =
            fixture.batches
                .single()
                .ledgerTransactions
                .single()
        // 서로게이트 쌍이 512 코드 단위의 버퍼 경계를 가로지르며, 단독 코드 단위도 정확히 보존한다.
        val identifier = "a".repeat(511) + "\uD800\uDC00\u0000é한\uDFFF" + "b".repeat(1_030) + "\uD800"
        val transaction =
            LedgerTransaction(identifier, "", original.transactionType, original.occurredAt, original.postings)
        val expected = originalTransactionFrame(transaction)
        val exactCodec = TradingHistoryCodec(expected.size)

        assertContentEquals(expected, exactCodec.encodeTransaction(transaction))
        val restored = exactCodec.decodeTransaction(expected)
        assertEquals(identifier, restored.ledgerTransactionId)
        assertEquals("", restored.sourceEventId)
        assertFailsWith<IllegalStateException> { TradingHistoryCodec(expected.size - 1).encodeTransaction(transaction) }
    }

    @Test
    fun `corrupt truncated mismatched and trailing frames fail instead of decoding a different value`() {
        val fixture = TradingHistoryFixture().apply { completedTrade() }
        val bytes = codec.encodeCompletion(fixture.batches.mapNotNull { it.completion }.last())
        val corrupt = bytes.copyOf().apply { this[40] = (this[40].toInt() xor 1).toByte() }
        assertFailsWith<IllegalStateException> { codec.decodeCompletion(corrupt) }
        assertFailsWith<IllegalStateException> { codec.decodeCompletion(bytes.copyOf(bytes.size - 1)) }
        assertFailsWith<IllegalStateException> { codec.decodeCompletion(bytes + 0) }
        assertFailsWith<IllegalStateException> { codec.decodeRequest(bytes) }
        // 형식 2는 시장가 기록을 지원한다. 지원 범위 밖의 3으로 실제 헤더를 변조한다.
        val version = bytes.copyOf().apply { this[7] = 3 }
        assertFailsWith<IllegalStateException> { codec.decodeCompletion(version) }
        assertFailsWith<IllegalStateException> {
            TradingHistoryCodec(
                1_024,
            ).encodeCompletion(fixture.batches.mapNotNull { it.completion }.last())
        }
    }

    private fun originalRejectionFrame(version: Int): ByteArray {
        val payload = ByteArrayOutputStream()
        DataOutputStream(payload).use { out ->
            fun text(value: String) {
                out.writeInt(value.length)
                out.writeChars(value)
            }
            text("request-1")
            text("BTC-KRW")
            text("1")
            text("buyer")
            text("BUY")
            text("LIMIT")
            val expires = version == 3
            text(if (expires) "GTD" else "GTC")
            if (version >= 2) out.writeBoolean(true)
            out.writeLong(1_000)
            if (version >= 2) out.writeBoolean(true)
            out.writeLong(2)
            if (version >= 2) out.writeBoolean(false)
            if (expires) out.writeLong(Long.MAX_VALUE)
            text("BTC-KRW")
            text("BTC")
            text("KRW")
            out.writeInt(0)
            out.writeLong(1)
            out.writeLong(1)
            if (version >= 2) out.writeInt(-1)
            text("SPOT")
            text("NORMAL")
            out.writeLong(1)
            out.writeLong(1_000)
            out.writeLong(2_000)
            text("reserve-1")
            val time = TradingHistoryFixture().time
            out.writeLong(time.epochSecond)
            out.writeInt(time.nano)
            out.writeByte(2)
            text("DUPLICATE_ORDER")
            out.writeBoolean(false)
        }
        return originalFrame(version, 1, payload.toByteArray())
    }

    /** 기존 DataOutputStream 문자 인코딩을 사용하는 독립적인 버전 1 기준 구현이다. */
    private fun originalTransactionFrame(value: LedgerTransaction): ByteArray {
        val payload = ByteArrayOutputStream()
        DataOutputStream(payload).use { output ->
            fun text(value: String) {
                output.writeInt(value.length)
                output.writeChars(value)
            }
            text(value.ledgerTransactionId)
            text(value.sourceEventId)
            text(value.transactionType.name)
            output.writeLong(value.occurredAt.epochSecond)
            output.writeInt(value.occurredAt.nano)
            output.writeInt(value.postings.size)
            for (posting in value.postings) {
                text(posting.accountId)
                text(posting.assetId.value)
                text(posting.side.name)
                output.writeLong(posting.amount.value)
            }
        }
        return originalFrame(1, 6, payload.toByteArray())
    }

    private fun originalFrame(
        version: Int,
        kind: Int,
        body: ByteArray,
    ): ByteArray {
        val frame = ByteArrayOutputStream()
        DataOutputStream(frame).use { output ->
            output.writeInt(0x54484831)
            output.writeInt(version)
            output.writeInt(kind)
            output.writeInt(body.size)
            output.write(body)
            output.writeInt(CRC32C().apply { update(body) }.value.toInt())
        }
        return frame.toByteArray()
    }
}
