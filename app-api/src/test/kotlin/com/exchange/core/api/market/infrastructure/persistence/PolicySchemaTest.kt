package com.exchange.core.api.market.infrastructure.persistence

import com.exchange.core.api.trading.infrastructure.aeron.MarketConfigurationDatabase
import java.sql.SQLException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class PolicySchemaTest {
    @Test
    fun `원장 단위를 거래소 안에서 고정하고 다른 거래소의 자산을 참조할 수 없다`() {
        MarketConfigurationDatabase().use { database ->
            database.connection().use { connection ->
                connection.createStatement().use { statement ->
                    statement.execute("set search_path = trading_policy")
                    statement.execute("insert into asset values ('one','BTC',8), ('two','BTC',0), ('two','KRW',8)")
                    val invalid =
                        listOf(
                            "insert into asset values ('one','BTC',9)",
                            "insert into asset values ('one','KRW',19)",
                            "insert into market values ('one','BTC-KRW','BTC','KRW',1)",
                            "update asset set scale = 0",
                            "delete from asset",
                            "truncate asset cascade",
                        )
                    invalid.forEach { sql -> assertFailsWith<SQLException>(sql) { statement.execute(sql) } }
                    statement.executeQuery("select scale from asset where venue_id='one'").use {
                        it.next()
                        assertEquals(8, it.getInt(1))
                    }
                }
            }
        }
    }
}
