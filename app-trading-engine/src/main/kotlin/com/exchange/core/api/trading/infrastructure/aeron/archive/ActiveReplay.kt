package com.exchange.core.api.trading.infrastructure.aeron.archive

import io.aeron.Counter
import io.aeron.Image
import io.aeron.Subscription
import io.aeron.archive.client.AeronArchive

internal class ActiveReplay(
    val client: AeronArchive,
    val identity: ReplayIdentity,
    val subscription: Subscription,
    val limit: Counter,
    val id: Long,
    val image: Image,
    var consumeThrough: Long,
    var transferThrough: Long,
)
