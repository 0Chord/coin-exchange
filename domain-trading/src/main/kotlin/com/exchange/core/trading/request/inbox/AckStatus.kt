package com.exchange.core.trading.request.inbox

enum class AckStatus { ACKNOWLEDGED, FUTURE_ACK, FENCED_EPOCH, UNISSUED_EPOCH, UNKNOWN_CHANNEL, INVALID_SEQUENCE }
