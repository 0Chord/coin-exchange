package com.exchange.core.trading.request.inbox

import java.util.Collections

/** 두 요청 종류와 채널 경계를 원본 목록에서 독립된 불변 복구 값으로 보존한다. */
internal fun immutableRequestInbox(inbox: TradingInboxSnapshot): TradingInboxSnapshot =
    TradingInboxSnapshot(
        Collections.unmodifiableList(
            inbox.channels.map {
                it.copy(
                    entries = java.util.List.copyOf(it.entries),
                    cancelEntries = java.util.List.copyOf(it.cancelEntries),
                )
            },
        ),
    )

data class TradingInboxSnapshot(
    val channels: List<TradingInboxChannelSnapshot>,
)
