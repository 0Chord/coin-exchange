package com.exchange.core.trading.funding.dispatch

import com.exchange.core.trading.protocol.dispatch.FundsDispatchRead
import com.exchange.core.trading.protocol.dispatch.FundsDispatchReadStatus
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch

internal fun readDispatchPage(
    progress: DispatchProgress,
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
