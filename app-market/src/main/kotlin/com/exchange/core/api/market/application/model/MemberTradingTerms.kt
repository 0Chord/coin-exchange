package com.exchange.core.api.market.application.model

data class MemberTradingTerms(
    val userId: String,
    val marketId: String,
    val configurationVersion: String,
    val policyVersion: String,
    val marketRevision: String,
    val memberRevision: String,
    val tierId: String,
    val scheduleVersion: String,
    val makerFeePpm: String,
    val takerFeePpm: String,
    val logPosition: String,
)
