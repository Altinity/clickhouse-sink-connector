# Troubleshooting.

### Some tables are not being replicated.
This can be caused by the following:
1. The table is not being captured by the Debezium connector.
2. The database is not being captured by the Debezium connector.

Check the following configuration in the yaml file.
```
table.include.list: "sbtest.table1,sbtest.table2,sbtest.table3"
database.include.list: "sbtest"
```
You will see the list of tables/databases that are being captured by the Debezium connector in the logs.
```
[2021-09-29 14:00:00,000] INFO  [io.debezium.connector.mysql.MySqlConnector] (task-0) Snapshot step 1 - Preparing to snapshot the following 3 tables: sbtest.table1, sbtest.table2, sbtest.table3

```

### Caused by: io.debezium.DebeziumException: java.sql.SQLSyntaxErrorException: Access denied; you need (at least one of) 
### the SUPER, REPLICATION CLIENT privilege(s) for this operation
```bash
mysql> GRANT SELECT, RELOAD, SHOW DATABASES, REPLICATION SLAVE, REPLICATION CLIENT ON *.* TO 'user' IDENTIFIED BY 'password';

```
#### Debezium error: Handle Unable to register metrics as an old set with the same name exists
For every connector the `database.server.name` should be unique.


### High CPU usage.
This can be caused by the high number of GC threads created by the JVM.
This can be limited by passing this configuration parameter to the JVM:
```bash
#N can be 50.
-XX:ParallelGCThreads=<N>.
```
### Caused by: java.sql.BatchUpdateException: Connect to timed out
Set `socket_timeout` and `connection_timeout` (milliseconds) in `config.yml`, for example
`clickhouse.jdbc.params: "socket_timeout=30000,connection_timeout=30000"`.
Choose values longer than the longest expected INSERT. Do not set `keepalive.timeout` or
`max_buffer_size`: the ClickHouse V2 driver does not recognise them, and the connector removes
them with a WARN. See `doc/jdbc-property-mapping.md`.

### Slow startup when replicating Database with high number of tables.
Use the following configuration to limit the number of tables that Debezium would capture in the no_data mode.
See: https://github.com/Altinity/clickhouse-sink-connector/issues/507
```
table.include.list: "sbtest.table1,sbtest.table2,sbtest.table3"
schema.history.internal.store.only.captured.tables.ddl: "true"
schema.history.internal.store.only.captured.databases.ddl: "true"
```

### Error with binlog no longer available on the server: com.altinity.clickhouse.debezium.embedded.cdc.DebeziumChangeEventCapture  - Error starting connectorio.debezium.DebeziumException: The connector is trying to read binlog starting at SourceInfo [currentGtid=null, currentBinlogFilename=mysql-bin-changelog, currentBinlogPosition=, currentRowNumber=0, serverId=0, sourceTime=null, threadId=-1, currentQuery=null, tableIds=[], databaseName=null], but this is no longer available on the server
This happens when the binlog is purged and its no longer available on the server.
There are two solutions to get past this error.
1) Change `snapshot.mode` to `recovery` (or `history_preserving_recovery` on embedded mode when you want to retain schema history already restored for the committed offset; see `doc/configuration.md`).
2) Stop the connector, reset offsets (and schema history if needed) using `sink-connector-client delete_offsets` / `sink-connector-client delete_schema_history` (or delete the contents of the table configured by `offset.storage.jdbc.table.name`, default `altinity_sink_connector.replica_source_info`), and restart the sink connector. See `doc/sink_connector_cli.md`.

### Reconciling data inconsistencies
When comparing source and ClickHouse tables after a recovery, outage, or missed binlog window, use the verification tools in `sink-connector/python/` (`ch-sink-tools`):
- MySQL to ClickHouse checksum: `ch-mysql-checksum` (requires `[mysql]` extra).
- PostgreSQL to ClickHouse checksum: `ch-checksum` (and `ch-pg-count` / `ch-ch-count` for row counts).
- Re-syncing tables after changes that bypassed the binlog: `ch-mysql-resync` (dry run unless `--apply`).

See `sink-connector/python/README.md` for installation and CLI usage. If a full reset is required for the lightweight connector, stop replication with `sink-connector-client stop_replica`, clear state with `sink-connector-client delete_offsets` and `sink-connector-client delete_schema_history`, and restart the connector with the desired `snapshot.mode` or `change_replication_source` position.

###  A slave with the same server_uuid/server_id as this slave has connected to the master;
https://stackoverflow.com/questions/63523998/multiple-debezium-connector-for-one-mysql-db , As mentioned here the `database.server.id` configuration variable has to be unique if there are multiple connectors connecting to the same database.


###  PostgreSQL - ERROR - Error starting connectorio.debezium.DebeziumException: Creation of replication slot failed; when setting up multiple connectors for the same database host, please make sure to use a distinct replication slot name for each.  
Make sure to add `slot.name` to the configuration(config.yml) and change it to a unique name.

### PostgreSQL (WAL size growing)
[Handling PostgreSQL WAL Growth with Debezium Connectors](doc/postgres_wal_growth.md)
