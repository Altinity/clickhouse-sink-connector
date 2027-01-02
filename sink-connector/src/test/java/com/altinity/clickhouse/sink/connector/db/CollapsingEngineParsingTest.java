package com.altinity.clickhouse.sink.connector.db;

import com.altinity.clickhouse.sink.connector.ZoneFixtures;
import com.altinity.clickhouse.sink.connector.ClickHouseSinkConnectorConfig;
import org.apache.commons.lang3.tuple.MutablePair;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Spec 05.04 section 6, FM-05.04-3: how {@code DBMetadata.getEngineFromResponse}
 * reads the engine name and the sign column out of {@code system.tables.engine_full}
 * or a {@code SHOW CREATE TABLE} response.
 *
 * <p>The engine is matched as an exact identifier and the sign column is taken
 * by argument position: {@code CollapsingMergeTree(sign)} names it as its only
 * argument, {@code ReplicatedCollapsingMergeTree(path, replica, sign)} as its
 * third (or as its only argument in the one-argument shorthand). A
 * {@code VersionedCollapsingMergeTree} is not a recognised collapsing engine on
 * this path and is not treated as one. An engine clause whose arity does not
 * name a sign column resolves to no sign column (null) instead of a name no
 * column has.</p>
 */
public class CollapsingEngineParsingTest {

    private static DBMetadata metadata() {
        return new DBMetadata(new ClickHouseSinkConnectorConfig(ZoneFixtures.withZones(new HashMap<>())));
    }

    @Test
    @DisplayName("A plain CollapsingMergeTree(sgn) resolves the sign column sgn")
    public void plainCollapsingMergeTreeResolvesItsSignColumn() {
        MutablePair<DBMetadata.TABLE_ENGINE, String> engine =
                metadata().getEngineFromResponse("CollapsingMergeTree(sgn) ORDER BY id SETTINGS index_granularity = 8192");
        assertEquals(DBMetadata.TABLE_ENGINE.COLLAPSING_MERGE_TREE, engine.left);
        assertEquals("sgn", engine.right);
    }

    @Test
    @DisplayName("A ReplicatedCollapsingMergeTree resolves its sign column, not its ZooKeeper arguments")
    public void replicatedCollapsingMergeTreeResolvesItsSignColumn() {
        MutablePair<DBMetadata.TABLE_ENGINE, String> engine = metadata().getEngineFromResponse(
                "ReplicatedCollapsingMergeTree('/clickhouse/tables/{shard}/db/t', '{replica}', sign) ORDER BY id");
        assertEquals(DBMetadata.TABLE_ENGINE.COLLAPSING_MERGE_TREE, engine.left);
        assertEquals("sign", engine.right);
    }

    @Test
    @DisplayName("A VersionedCollapsingMergeTree is not treated as a CollapsingMergeTree")
    public void versionedCollapsingMergeTreeIsNotTreatedAsCollapsing() {
        MutablePair<DBMetadata.TABLE_ENGINE, String> engine = metadata().getEngineFromResponse(
                "VersionedCollapsingMergeTree(sign, ver) ORDER BY id");
        assertEquals(DBMetadata.TABLE_ENGINE.MERGE_TREE, engine.left,
                "spec 05.04: only CollapsingMergeTree triggers the sign binding; got sign column '" + engine.right + "'");
        assertNull(engine.right,
                "a VersionedCollapsingMergeTree has no sign column binding on this path");
    }

    @Test
    @DisplayName("A ReplicatedCollapsingMergeTree in one-argument shorthand resolves its sign column")
    public void replicatedCollapsingMergeTreeOneArgumentShorthandResolvesItsSignColumn() {
        MutablePair<DBMetadata.TABLE_ENGINE, String> engine =
                metadata().getEngineFromResponse("ReplicatedCollapsingMergeTree(sgn) ORDER BY id");
        assertEquals(DBMetadata.TABLE_ENGINE.COLLAPSING_MERGE_TREE, engine.left);
        assertEquals("sgn", engine.right);
    }

    @Test
    @DisplayName("A comma inside a quoted ZooKeeper path does not split the engine arguments")
    public void quotedCommaInReplicatedPathDoesNotSplitArguments() {
        MutablePair<DBMetadata.TABLE_ENGINE, String> engine = metadata().getEngineFromResponse(
                "ReplicatedCollapsingMergeTree('/path,with,comma/{shard}/db/t', '{replica}', sgn) ORDER BY id");
        assertEquals(DBMetadata.TABLE_ENGINE.COLLAPSING_MERGE_TREE, engine.left);
        assertEquals("sgn", engine.right);
    }

    @Test
    @DisplayName("A ReplicatedCollapsingMergeTree missing its sign column resolves to no sign column")
    public void replicatedCollapsingMergeTreeWithTwoArgumentsHasNoSignColumn() {
        MutablePair<DBMetadata.TABLE_ENGINE, String> engine = metadata().getEngineFromResponse(
                "ReplicatedCollapsingMergeTree('/clickhouse/tables/{shard}/db/t', '{replica}') ORDER BY id");
        assertEquals(DBMetadata.TABLE_ENGINE.COLLAPSING_MERGE_TREE, engine.left);
        assertNull(engine.right);
    }

    @Test
    @DisplayName("ENGINE = ReplacingMergeTree in SHOW CREATE TABLE resolves the replacing engine")
    public void showCreateTableReplacingMergeTreeResolvesItsVersionColumn() {
        MutablePair<DBMetadata.TABLE_ENGINE, String> engine = metadata().getEngineFromResponse(
                "CREATE TABLE db.t\n(\n    `id` Int32,\n    `_version` UInt64\n)\n"
                        + "ENGINE = ReplacingMergeTree(_version)\nORDER BY id");
        assertEquals(DBMetadata.TABLE_ENGINE.REPLACING_MERGE_TREE, engine.left);
        assertEquals("_version", engine.right);
    }

    @Test
    @DisplayName("ENGINE = ReplicatedCollapsingMergeTree in SHOW CREATE TABLE resolves its sign column")
    public void showCreateTableReplicatedCollapsingMergeTreeResolvesItsSignColumn() {
        MutablePair<DBMetadata.TABLE_ENGINE, String> engine = metadata().getEngineFromResponse(
                "CREATE TABLE db.t\n(\n    `id` Int32,\n    `sgn` Int8\n)\n"
                        + "ENGINE = ReplicatedCollapsingMergeTree('/zk', '{replica}', sgn)\nORDER BY id");
        assertEquals(DBMetadata.TABLE_ENGINE.COLLAPSING_MERGE_TREE, engine.left);
        assertEquals("sgn", engine.right);
    }

    @Test
    @DisplayName("A SHOW CREATE TABLE column name containing CollapsingMergeTree does not choose the engine")
    public void createTableColumnNamedLikeTheEngineDoesNotChooseTheEngine() {
        MutablePair<DBMetadata.TABLE_ENGINE, String> engine = metadata().getEngineFromResponse(
                "CREATE TABLE db.t\n(\n    `CollapsingMergeTree_flag` Int8\n)\n"
                        + "ENGINE = ReplacingMergeTree(_version)\nORDER BY id");
        assertEquals(DBMetadata.TABLE_ENGINE.REPLACING_MERGE_TREE, engine.left);
        assertEquals("_version", engine.right);
    }

    @Test
    @DisplayName("Whitespace around the CollapsingMergeTree sign argument is trimmed")
    public void collapsingMergeTreeSignArgumentIsTrimmed() {
        MutablePair<DBMetadata.TABLE_ENGINE, String> engine =
                metadata().getEngineFromResponse("CollapsingMergeTree( sgn ) ORDER BY id");
        assertEquals(DBMetadata.TABLE_ENGINE.COLLAPSING_MERGE_TREE, engine.left);
        assertEquals("sgn", engine.right);
    }

    @Test
    @DisplayName("A CollapsingMergeTree with no sign argument resolves to no sign column")
    public void collapsingMergeTreeWithoutArgumentsHasNoSignColumn() {
        MutablePair<DBMetadata.TABLE_ENGINE, String> empty =
                metadata().getEngineFromResponse("CollapsingMergeTree() ORDER BY id");
        assertEquals(DBMetadata.TABLE_ENGINE.COLLAPSING_MERGE_TREE, empty.left);
        assertNull(empty.right);

        MutablePair<DBMetadata.TABLE_ENGINE, String> whitespace =
                metadata().getEngineFromResponse("CollapsingMergeTree(   ) ORDER BY id");
        assertEquals(DBMetadata.TABLE_ENGINE.COLLAPSING_MERGE_TREE, whitespace.left);
        assertNull(whitespace.right);

        MutablePair<DBMetadata.TABLE_ENGINE, String> absent =
                metadata().getEngineFromResponse("CollapsingMergeTree ORDER BY id");
        assertEquals(DBMetadata.TABLE_ENGINE.COLLAPSING_MERGE_TREE, absent.left);
        assertNull(absent.right);
    }

    @Test
    @DisplayName("A null or empty response resolves to the default engine without throwing")
    public void nullOrEmptyResponseResolvesToDefault() {
        MutablePair<DBMetadata.TABLE_ENGINE, String> fromNull = metadata().getEngineFromResponse(null);
        assertEquals(DBMetadata.TABLE_ENGINE.DEFAULT, fromNull.left);
        assertNull(fromNull.right);

        MutablePair<DBMetadata.TABLE_ENGINE, String> fromEmpty = metadata().getEngineFromResponse("");
        assertEquals(DBMetadata.TABLE_ENGINE.DEFAULT, fromEmpty.left);
        assertNull(fromEmpty.right);
    }
}
