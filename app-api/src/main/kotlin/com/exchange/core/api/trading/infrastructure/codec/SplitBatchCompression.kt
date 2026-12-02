package com.exchange.core.api.trading.infrastructure.codec

import net.jpountz.lz4.LZ4Exception
import net.jpountz.lz4.LZ4Factory

/** 헤더는 각 코덱이 정하고, 압축을 푼 본문은 기존 Protobuf 검사를 거친다. */
internal object SplitBatchCompression {
    const val WIRE_CAPABILITY = "lz4-batch-v1"
    const val MIN_ENTRIES = 8
    private const val MAX_RETAINED_BYTES = 128 * 1024

    private class Buffers {
        var raw = ByteArray(0)
        var encoded = ByteArray(0)
    }

    private val buffers = ThreadLocal.withInitial(::Buffers)
    private val factory by lazy { LZ4Factory.fastestJavaInstance() }
    private val compressor by lazy { factory.fastCompressor() }
    private val decompressor by lazy { factory.safeDecompressor() }

    /** 호출 중에만 읽고 쓰는 임시 배열이다. 프레임으로 내보낼 때는 사용한 범위를 복사한다. */
    fun rawBuffer(size: Int): ByteArray {
        if (size > MAX_RETAINED_BYTES) return ByteArray(size)
        val local = buffers.get()
        if (local.raw.size < size) local.raw = ByteArray(roundUp(size))
        return local.raw
    }

    fun compress(
        frame: ByteArray,
        headerBytes: Int,
        bodyLength: Int,
        lengthBytes: Int,
    ): ByteArray? {
        val prefixLength = headerBytes + lengthBytes
        val maximum = prefixLength + compressor.maxCompressedLength(bodyLength)
        val target =
            if (maximum > MAX_RETAINED_BYTES) {
                ByteArray(maximum)
            } else {
                val local = buffers.get()
                if (local.encoded.size < maximum) local.encoded = ByteArray(roundUp(maximum))
                local.encoded
            }
        val encoded = compressor.compress(frame, headerBytes, bodyLength, target, prefixLength)
        if (encoded + lengthBytes >= bodyLength) return null
        frame.copyInto(target, endIndex = headerBytes)
        return target.copyOf(prefixLength + encoded)
    }

    fun decompress(
        source: ByteArray,
        offset: Int,
        length: Int,
        target: ByteArray,
        targetOffset: Int,
        expectedBytes: Int,
    ) {
        val written =
            try {
                decompressor.decompress(source, offset, length, target, targetOffset, expectedBytes)
            } catch (failure: LZ4Exception) {
                throw IllegalArgumentException("압축된 거래 배치가 잘못됐습니다", failure)
            }
        require(written == expectedBytes) { "해제한 거래 배치 길이가 다릅니다" }
    }

    private fun roundUp(size: Int): Int = (size + 4_095) and -4_096
}
