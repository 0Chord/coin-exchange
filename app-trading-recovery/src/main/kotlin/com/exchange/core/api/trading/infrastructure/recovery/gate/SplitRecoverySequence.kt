package com.exchange.core.api.trading.infrastructure.recovery.gate

/** 양쪽이 확인한 순번은 지우고, 한쪽에만 있는 지문만 보관한다. */
class SplitRecoverySequence {
    private val outstanding = ArrayDeque<String>()
    var issued = 0L
        private set
    var consumed = 0L
        private set

    fun issue(
        sequence: Long,
        digest: String,
    ) {
        require(sequence == Math.addExact(issued, 1)) { "외부 보존 발행 순번이 이어지지 않습니다" }
        if (issued < consumed) verifyNext(digest) else append(digest)
        issued = sequence
    }

    fun consume(
        sequence: Long,
        digest: String,
    ) {
        require(sequence == Math.addExact(consumed, 1)) { "외부 보존 적용 순번이 이어지지 않습니다" }
        if (consumed < issued) verifyNext(digest) else append(digest)
        consumed = sequence
    }

    private fun verifyNext(digest: String) {
        require(outstanding.first() == digest) { "동일 순번의 외부 보존 내용이 다릅니다" }
        outstanding.removeFirst()
    }

    private fun append(digest: String) {
        check(outstanding.size < MAX_UNPAIRED_ENTRIES) { "역할 간 외부 보존 위치 차이가 한도를 넘었습니다" }
        outstanding.addLast(digest)
    }

    private companion object {
        const val MAX_UNPAIRED_ENTRIES = 262_144
    }
}
