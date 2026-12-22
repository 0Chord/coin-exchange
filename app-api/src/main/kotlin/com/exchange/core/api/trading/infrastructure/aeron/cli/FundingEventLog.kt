package com.exchange.core.api.trading.infrastructure.aeron.cli

import tools.jackson.databind.json.JsonMapper

internal object FundingEventLog {
    private val fundingJson = JsonMapper.builder().build()

    fun write(fields: Map<String, Any?>) {
        println("FUNDING_EVENT ${fundingJson.writeValueAsString(fields)}")
    }
}
