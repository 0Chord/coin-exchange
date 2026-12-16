package com.exchange.core.api.trading.infrastructure.aeron.archive

class SplitArchiveLeaderUnavailableException : IllegalStateException("확정된 Archive 리더가 한 명이어야 합니다")
