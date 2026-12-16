package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.trading.infrastructure.aeron.recording.archiveReplayTransferThrough
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class ArchiveReplayTransferTest {
    @Test
    fun `선행 전송은 바이트 상한으로 프레임 끝을 만들지 않는다`() {
        val consumedThrough = 64L
        val withinWindow = consumedThrough + 256 * 1024
        val beyondWindow = withinWindow + 32

        assertEquals(withinWindow, archiveReplayTransferThrough(consumedThrough, withinWindow, beyondWindow))
        assertEquals(consumedThrough, archiveReplayTransferThrough(consumedThrough, beyondWindow, beyondWindow))
        assertEquals(consumedThrough, archiveReplayTransferThrough(consumedThrough, withinWindow, withinWindow - 32))
    }
}
