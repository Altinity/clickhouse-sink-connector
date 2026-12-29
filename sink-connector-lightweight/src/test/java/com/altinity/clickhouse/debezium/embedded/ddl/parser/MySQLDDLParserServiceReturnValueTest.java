package com.altinity.clickhouse.debezium.embedded.ddl.parser;

import com.altinity.clickhouse.debezium.embedded.ZoneFixtures;
import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfig;
import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfigVariables;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class MySQLDDLParserServiceReturnValueTest {

    private MySQLDDLParserService parserService() {
        HashMap<String, String> config = new HashMap<>();
        config.put(ClickHouseSinkConnectorConfigVariables.CLICKHOUSE_DATETIME_TIMEZONE.toString(), "America/Chicago");
        return new MySQLDDLParserService(new ClickHouseSinkConnectorConfig(ZoneFixtures.withZones(config)), "employees");
    }

    @Test
    @DisplayName("three-argument parseSql returns the translated ClickHouse query")
    void threeArgParseSqlReturnsParsedQuery() {
        String sql = "CREATE TABLE `orders` (`id` INT PRIMARY KEY, `amount` INT NOT NULL) ENGINE=InnoDB;";
        StringBuffer out = new StringBuffer();

        String returned = parserService().parseSql(sql, "orders", out);

        assertNotNull(returned, "parseSql must return the translated query instead of null");
        assertEquals(out.toString(), returned);
        assertTrue(returned.toLowerCase().startsWith("create table if not exists "), returned);
    }

    @Test
    @DisplayName("four-argument parseSql returns the translated ClickHouse query and sets isDropOrTruncate")
    void fourArgParseSqlReturnsParsedQueryAndFlag() {
        String sql = "CREATE TABLE `items` (`id` INT PRIMARY KEY) ENGINE=InnoDB;";
        StringBuffer out = new StringBuffer();
        AtomicBoolean isDropOrTruncate = new AtomicBoolean(true);

        String returned = parserService().parseSql(sql, "items", out, isDropOrTruncate);

        assertNotNull(returned, "parseSql must return the translated query instead of null");
        assertEquals(out.toString(), returned);
        assertTrue(returned.toLowerCase().startsWith("create table if not exists "), returned);
        assertFalse(isDropOrTruncate.get());
    }
}
