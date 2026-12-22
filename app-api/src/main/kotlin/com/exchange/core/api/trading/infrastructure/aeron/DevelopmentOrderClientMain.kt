@file:JvmName("DevelopmentOrderClientKt")

package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.trading.infrastructure.aeron.cli.DevelopmentOrderCommand

/** 기본 HTTP와 독립된 LIMIT+GTC 접수 도구. 가격·수량은 기존 최소 단위로 입력한다. */
fun main(args: Array<String>) {
    DevelopmentOrderCommand.run(args)
}
