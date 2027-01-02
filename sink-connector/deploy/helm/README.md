### Install Strimzi CRD 

Install strimzi version
0.31.0
```
helm repo add strimzi https://strimzi.io/charts/
helm install strimzi/strimzi-kafka-operator --version 0.31.0

```
Note: strimzi operator and the KafkaConnect pods need to be on the same namespace.

#### Update dependencies

```
helm dependency update
```

### Dry run charts
```
helm install sink altinity-sink-connector --dry-run
```
### Install Kafka

helm repo add bitnami https://charts.bitnami.com/bitnami \
helm install my-release bitnami/kafka


### Kafka instructions

```

Kafka can be accessed by consumers via port 9092 on the following DNS name from within your cluster:

    my-release-kafka.default.svc.cluster.local

Each Kafka broker can be accessed by producers via port 9092 on the following DNS name(s) from within your cluster:

    my-release-kafka-0.my-release-kafka-headless.default.svc.cluster.local:9092

```


## MySQL
```
https://charts.bitnami.com/bitnami

```

### ClickHouse password in a Kubernetes Secret

By default the ClickHouse password is written inline into the `KafkaConnector`
resource (`clickhouseSinkConnector.clickhouse.server.password`, falling back to
the legacy `clickhouseSinkConnector.clickhouse.server.pass`). To keep the
password out of the Strimzi custom resources, store it in a Kubernetes Secret
instead.

Create the Secret in every namespace that hosts a `KafkaConnect` cluster (it
must be readable by the Strimzi operator in that namespace). Use
`--from-literal` rather than `--from-file`: `DirectoryConfigProvider` reads the
file contents verbatim, so a file written with an editor (or `echo`) would
include a trailing newline in the password.

```
kubectl -n default create secret generic clickhouse-sink-secret \
  --from-literal=password='<clickhouse-password>'
```

Install or upgrade the chart with the Secret name and key:

```
helm install sink altinity-sink-connector \
  --set clickhouseSinkConnector.clickhouse.server.existingSecret=clickhouse-sink-secret \
  --set clickhouseSinkConnector.clickhouse.server.passwordKey=password
```

When `existingSecret` is set:

* The `KafkaConnect` resource enables
  `org.apache.kafka.common.config.provider.DirectoryConfigProvider`
  (`config.providers: directory`). This provider ships with Kafka since 2.5, so
  it works with the chart's Kafka Connect `3.1.0` (unlike
  `EnvVarConfigProvider`, which requires Kafka 3.5.0).
* The Secret is mounted into the Kafka Connect pods through
  `spec.externalConfiguration.volumes` (volume name `clickhouse-credentials`,
  mounted under `/opt/kafka/external-configuration/clickhouse-credentials`).
* `clickhouse.server.password` in the `KafkaConnector` is set to
  `${directory:/opt/kafka/external-configuration/clickhouse-credentials:<passwordKey>}`
  instead of a plaintext value. `passwordKey` must match
  `^[-._a-zA-Z0-9]+$`.

Leaving `existingSecret` empty preserves the inline behaviour: the template uses
`password` when it is defined, falling back to the legacy `pass` value.
