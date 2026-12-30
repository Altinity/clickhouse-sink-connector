package com.altinity.clickhouse.sink.connector;

import com.altinity.clickhouse.sink.connector.common.Utils;
import org.junit.Assert;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

public class UtilsTest {

    @Test
    public void testParseTopicToTableMap() throws Exception {
        String topicsToTable = "cluster1.topic1:table1, cluster2.topic2:table2";

        Map<String, String> result = Utils.parseTopicToTableMap(topicsToTable);

        Map<String, String> expectedHashMap = new HashMap<String, String>();
        expectedHashMap.put("cluster1.topic1", "table1");
        expectedHashMap.put("cluster2.topic2", "table2");

        Assert.assertEquals(result, expectedHashMap);

    }

    @Test
    public void testParseTopicToTableMapWithDotsAndSpecialChars() throws Exception {
        // Kafka allows [a-zA-Z0-9._-]; verify multi-dot, hyphenated, underscored, and non-delimiter chars
        // are preserved verbatim as topic keys.
        String topicsToTable =
                "prod.us-east.db_1.orders_v2:orders_v2, "
                        + "srv-1.app.item$1:item_1, "
                        + "a.b.c.d:table_d";

        Map<String, String> result = Utils.parseTopicToTableMap(topicsToTable);

        Map<String, String> expectedHashMap = new HashMap<String, String>();
        expectedHashMap.put("prod.us-east.db_1.orders_v2", "orders_v2");
        expectedHashMap.put("srv-1.app.item$1", "item_1");
        expectedHashMap.put("a.b.c.d", "table_d");

        Assert.assertEquals(expectedHashMap, result);
    }

    @Test
    public void testParseTopicToTableMapRejectsMalformedAndDuplicates() throws Exception {
        Assert.assertNull(Utils.parseTopicToTableMap("cluster1.topic1"));
        Assert.assertNull(Utils.parseTopicToTableMap("cluster1.topic1:"));
        Assert.assertNull(Utils.parseTopicToTableMap(":table1"));
        Assert.assertNull(Utils.parseTopicToTableMap("cluster1:topic1:table1"));
        Assert.assertNull(Utils.parseTopicToTableMap("   "));

        Assertions.assertThrows(Exception.class, () ->
                Utils.parseTopicToTableMap("cluster1.topic1:table1, cluster1.topic1:table2"));
        Assertions.assertThrows(Exception.class, () ->
                Utils.parseTopicToTableMap("cluster1.topic1:table1, cluster2.topic2:table1"));
    }

    @Test
    public void testStringOrNull() {
        Assert.assertNull(Utils.stringOrNull(null));
        Assert.assertEquals("4", Utils.stringOrNull(4L));
        Assert.assertEquals("mysql-bin.000001", Utils.stringOrNull("mysql-bin.000001"));
    }

    @Test
    public void testGetTableNameFromTopic() {

        String topicName = "SERVER5432.test.employees";
        String tableName = Utils.getTableNameFromTopic(topicName);

        Assert.assertEquals(tableName, "employees");
    }

    @Test
    public void testIsValidDatabase() {
        String database =  "a".repeat(64);
        boolean result = Utils.isValidDatabaseName(database);
        Assert.assertFalse(result);

        String validDatabase = "test";
        boolean validResult = Utils.isValidDatabaseName(validDatabase);
        Assert.assertTrue(validResult);

        // Database name with numbers.
        String databaseWithNumbers = "test123";
        boolean resultWithNumbers = Utils.isValidDatabaseName(databaseWithNumbers);
        Assert.assertTrue(resultWithNumbers);

        // Database name with special characters.
        String databaseWithSpecialCharacters = "test_123";
        boolean resultWithSpecialCharacters = Utils.isValidDatabaseName(databaseWithSpecialCharacters);
        Assert.assertTrue(resultWithSpecialCharacters);

    }

    @Test
    public void testParseSourceToDestinationDatabaseMap() throws Exception {
        String sourceToDestination = "src_db1:dst_db1, src_db2:dst_db2,src-db2:src_db2";
        Map<String, String> result = Utils.parseSourceToDestinationDatabaseMap(sourceToDestination);

        Map<String, String> expectedHashMap = new HashMap<String, String>();
        expectedHashMap.put("src_db1", "dst_db1");
        expectedHashMap.put("src_db2", "dst_db2");
        expectedHashMap.put("src-db2", "src_db2");

        Assert.assertEquals(result, expectedHashMap);
    }
}

