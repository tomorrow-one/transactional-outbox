[![ci](https://github.com/tomorrow-one/transactional-outbox/actions/workflows/gradle-build.yml/badge.svg)](https://github.com/tomorrow-one/transactional-outbox/actions/workflows/gradle-build.yml)
[![maven: outbox-kafka-spring](https://img.shields.io/maven-central/v/one.tomorrow.transactional-outbox/outbox-kafka-spring.svg?label=maven:%20outbox-kafka-spring)](https://central.sonatype.com/search?q=one.tomorrow.transactional-outbox:outbox-kafka-spring)
[![maven: outbox-kafka-spring-reactive](https://img.shields.io/maven-central/v/one.tomorrow.transactional-outbox/outbox-kafka-spring-reactive.svg?label=maven:%20outbox-kafka-spring-reactive)](https://central.sonatype.com/search?q=one.tomorrow.transactional-outbox:outbox-kafka-spring-reactive)
[![maven: outbox-kafka-quarkus](https://img.shields.io/maven-central/v/one.tomorrow.transactional-outbox/outbox-kafka-quarkus.svg?label=maven:%20outbox-kafka-quarkus)](https://central.sonatype.com/search?q=one.tomorrow.transactional-outbox:outbox-kafka-quarkus)

# Transactional Outbox

This library is an implementation of the [Transactional Outbox Pattern](https://microservices.io/patterns/data/transactional-outbox.html)
for Kafka.

In short: when a service handles a command and has to change state in the database _and_ publish a message/event to Kafka,
either both or none shall be done. I.e. if the database transaction fails, the message to Kafka must not be published.
As solution to this problem, the message(s) that shall be published to Kafka is stored in the database in the same transaction,
and eventually published to Kafka (after the transaction was successfully committed).

### Functionality

The application stores the serialized message that shall be published (to a certain topic) in the same transaction as the business object is changed.

The library continuously processes the outbox and publishes the serialized message together with some headers
to the specified topic. Messages are published with the following guarantees:
* *strict ordering*: i.e. messages are published in the order
they're stored in the outbox. *Note*: for this the kafka producer should have set `enable.idempotence = true` to enforce valid related settings according to [enable.idempotence docs](https://kafka.apache.org/documentation/#producerconfigs_enable.idempotence) (which is set automatically in the default setup as shown below). If you need different/custom settings you probably know what you're doing, and consciously choose appropriate settings of e.g. `max.in.flight.requests.per.connection`, `retries` and `acks`.
* *at-least-once delivery*: every message from the outbox is published at least once, i.e. in case of errors (e.g. database unavailability or network errors or process crashes/restarts) there may be duplicates. Consumers are responsible for deduplication.

Messages are published with the headers `x-sequence`, `x-source` and maybe `x-value-type`:
* `x-sequence` is set to the database sequence/id of the message in the outbox table. It can be used by consumers to deduplicate or check ordering.
* `x-source` shall help consumers to distinguish between different producers of a message, which is useful in
migration scenarios. You'll specify which value for `x-source` shall be used.
* `x-value-type` is set to the fully-qualified name of the protobuf message (within the proto language's namespace) if the `ProtobufOutboxService` is used.
  Consumers can use this header to select the appropriate deserializer / protobuf message type to parse the received data/payload.

If tracing is used, tracing information is propagated via message headers (see also [Tracing](#tracing) for more information).  

To allow operation in a service running with multiple instances, a lock is managed using the database, so that only one of the instances
processes the outbox and publishes messages. All instances monitor that lock, and one of the instances will take over the lock when
the lock-holding instance crashed (or is stuck somehow and does no longer refresh the lock).

### Alternatives

This library was created because alternative solutions like Debezium or Kafka Connect would require additional operational
efforts (such a solution would have to be operated in a highly available fashion and would have to be monitored).
Additionally, these solutions limit flexibility, e.g. for the usage of custom headers for a kafka message (depending on
the message / payload), a solution would have to be found or developed. At the time of evaluation there was also no existing
experience in the team with Debezium or Kafka Connect.

### Current Limitations
* It comes with modules for usage in Spring/Spring Boot projects (classic sync/blocking and reactive operations), and Quarkus applications
* Database support: PostgreSQL and MySQL 8.4+ (InnoDB, MariaDB is currently not supported). Verified support for other databases could be contributed.

## Installation & Configuration

### Add Library

Depending on your application add one of the following libraries as dependency to your project:

* classic (sync/blocking): `one.tomorrow.transactional-outbox:outbox-kafka-spring:$version`
* reactive: `one.tomorrow.transactional-outbox:outbox-kafka-spring-reactive:$version`
* quarkus: `one.tomorrow.transactional-outbox:outbox-kafka-quarkus:$version`

#### Spring Compatibility Matrix

| Spring Version | Spring Boot Version | outbox-kafka-spring Version | outbox-kafka-spring-reactive Version |
|----------------|---------------------|-----------------------------|--------------------------------------|
| 7.1.x          | 4.2.x               | 4.2.x                       | 4.2.x                                |
| 7.0.x          | 4.0.x - 4.1.x       | 4.0.x - 4.2.x               | 4.0.x - 4.2.x                        |
| 6.2.x          | 3.4.x               | 3.5.x                       | 3.4.x                                |
| 6.1.x          | 3.2.x - 3.3.x       | 3.3.x - 3.4.x               | 3.2.x - 3.3.x                        |
| 6.0.x          | 3.1.x               | 2.0.x - 3.2.x               | 2.0.x - 3.1.x                        |
| 5.x.x          | 2.x.x               | 1.2.x                       | 1.1.x                                |

#### Quarkus Compatibility Matrix

| Quarkus Version | outbox-kafka-quarkus Version |
|-----------------|------------------------------|
| 4.0.x           | 2.0.x                        |
| 3.40.x          | 1.1.x                        |
| 3.33.x          | 1.0.x                        |

Like Quarkus 4, `outbox-kafka-quarkus` 2.x requires Java 21 or newer.

### Prepare Database

Create the tables using your preferred database migration tool. Each module packages its DDL under
`one/tomorrow/transactionaloutbox/schema/`:

| Module | PostgreSQL | MySQL 8.4+ |
|--------|------------|------------|
| Spring JDBC | [postgresql.sql](outbox-kafka-spring/src/main/resources/one/tomorrow/transactionaloutbox/schema/postgresql.sql) | [mysql.sql](outbox-kafka-spring/src/main/resources/one/tomorrow/transactionaloutbox/schema/mysql.sql) |
| Spring Reactive | [postgresql.sql](outbox-kafka-spring-reactive/src/main/resources/one/tomorrow/transactionaloutbox/schema/postgresql.sql) | [mysql.sql](outbox-kafka-spring-reactive/src/main/resources/one/tomorrow/transactionaloutbox/schema/mysql.sql) |
| Quarkus | [postgresql.sql](outbox-kafka-quarkus/src/main/resources/one/tomorrow/transactionaloutbox/schema/postgresql.sql) | [mysql.sql](outbox-kafka-quarkus/src/main/resources/one/tomorrow/transactionaloutbox/schema/mysql.sql) |

These scripts are starting points for your migrations; the library does not execute them automatically.
MySQL support did not change the PostgreSQL schema, so you don't need to migrate an existing PostgreSQL setup for it.
MySQL uses `AUTO_INCREMENT`, `JSON`, `LONGBLOB`, and UTC `DATETIME(6)` columns.
Keep the supplied case-sensitive collation for lock owner IDs and use InnoDB for transactional row locks.

The `value` column is nullable so that you can publish tombstones (if you created the `outbox_kafka` table with an earlier schema in which the column is `NOT NULL`, and you want to publish tombstones, just drop the constraint).

#### MySQL connection setup

For Spring JDBC, add `com.mysql:mysql-connector-j` to your application's runtime dependencies.
Configure the JVM and database session for UTC (for example, JVM option `-Duser.timezone=UTC`
and JDBC URL `jdbc:mysql://localhost:3306/app?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true`).

For Spring Reactive, add `io.asyncer:r2dbc-mysql` and configure a MySQL connection factory
(for example, `r2dbc:mysql://localhost:3306/app`). Register the provided converters for JSON headers
and UTC timestamps:

```java
@Bean
R2dbcCustomConversions r2dbcCustomConversions(ConnectionFactory connectionFactory) {
    return OutboxR2dbcConversions.create(connectionFactory);
}
```

Import `one.tomorrow.transactionaloutbox.reactive.config.OutboxR2dbcConversions`,
`org.springframework.data.r2dbc.convert.R2dbcCustomConversions`, and `io.r2dbc.spi.ConnectionFactory`.
If your application already configures custom conversions, merge
`OutboxR2dbcConversions.mysqlConverters()` into that configuration instead.
The existing PostgreSQL `Json` model type is retained for API compatibility; keep the
transitive `r2dbc-postgresql` dependency even when connecting to MySQL.

For Quarkus, add `io.quarkus:quarkus-jdbc-mysql`, set `quarkus.datasource.db-kind=mysql`,
and set `quarkus.hibernate-orm.jdbc.timezone=UTC`. Use the MySQL schema above with your migration tool.

You should review if the column restrictions for `topic`, `key` and `owner_id` match your use case / context.
The `owner_id` column (of the `outbox_kafka_lock` table) stores the unique id that you provide for identifying the
instance obtaining the lock for processing the outbox (you could e.g. use the hostname for this, assuming a unique
hostname
per instance).

### Setup the `OutboxProcessor`

The `OutboxProcessor` is the component which processes the outbox and publishes messages/events to Kafka, once it could
obtain the lock. If it could not obtain the lock on startup, it will continuously monitor the lock and try to obtain
it (in case the lock-holding instance crashed or could no longer refresh the lock).

*Note*: so that messages are published in-order as expected, the producer must be configured with
`enable.idempotence = true` (to enforce valid related settings according to [enable.idempotence docs](https://kafka.apache.org/documentation/#producerconfigs_enable.idempotence)) or - if you have reasons to not use `enable.idempotence = true` - appropriate settings of at least `max.in.flight.requests.per.connection`, `retries` and `acks`.
If you're using the `DefaultKafkaProducerFactory` as shown below, it will set `enable.idempotence = true` if the provided `producerProps` do not have set `enable.idempotence` already.

#### Setup the `OutboxProcessor` from `outbox-kafka-spring` (classic projects)

```java
@Configuration
@ComponentScan(basePackages = "one.tomorrow.transactionaloutbox")
public class TransactionalOutboxConfig {

    private Duration processingInterval = Duration.ofMillis(200);
    private Duration outboxLockTimeout = Duration.ofSeconds(5);
    private String lockOwnerId = lockOwnerId();
    private String eventSource = "my-service";
    private CleanupSettings cleanupSettings = CleanupSettings.builder()
                .interval(Duration.ofDays(1))
                .retention(Duration.ofDays(30))
                .build();

    @Bean
    public OutboxProcessor outboxProcessor(
                OutboxRepository repository,
                Map<String, Object> producerProps,
                TracingService tracingService,
                AutowireCapableBeanFactory beanFactory
    ) {
        return new OutboxProcessor(
                repository,
                new DefaultKafkaProducerFactory(producerProps),
                processingInterval,
                outboxLockTimeout,
                lockOwnerId,
                eventSource,
                cleanupSettings,
                tracingService,
                beanFactory
        );
    }

    private static String lockOwnerId() {
        try { return InetAddress.getLocalHost().getHostName(); }
        catch (UnknownHostException e) { throw new RuntimeException(e); }
    }

}
```

* `OutboxRepository`: can be instantiated by Spring, only asking for a `JdbcTemplate`
* `Duration processingInterval`: the interval to wait after the outbox was processed completely before it's processed
  again. This value should be significantly smaller than `outboxLockTimeout` (described next). If it's higher, this is still not an issue,
  then another instance might take over the lock in the meantime (after `outboxLockTimeout` has been exceeded) and process
  the outbox.
    * Proposed value: 200ms
* `Duration outboxLockTimeout`: the time after that a lock should be considered to be timed out
    * a lock can be taken over by another instance only after that time had passed without a lock refresh by the lock owner
    * the chosen value should be higher than the 99%ile of gc pauses; but even if you'd use a smaller value (and lock would
      often get lost due to gc pauses) the library would still work correctly
    * the chosen value should be smaller than the max message publishing delay that you'd like to see (e.g. in deployment scenarios)
    * Proposed value: 5s
* `String lockOwnerId`: used to identify the instance trying to obtain the lock, **must be unique** per instance (!) (you could e.g. use the hostname)
* `String eventSource`: used as value for the `x-source` header set for a message published to Kafka
* `CleanupSettings cleanupSettings`: specifies the interval for cleaning up the outbox and the retention time for processed records, i.e. how long to keep processed records before deleting them. Set `cleanupSettings` to `null` if you prefer manual or no cleanup at all. See also [How to house keep your outbox table](#how-to-house-keep-your-outbox-table) below.
* `Map<String, Object> producerProps`: the properties used to create the `KafkaProducer` (contains e.g. `bootstrap.servers` etc)
* `TracingService tracingService`: if [micrometer-tracing](https://docs.micrometer.io/tracing/reference/index.html) is on the classpath, our `MicrometerTracingService` bean will be used, otherwise it will fall back to `NoopTracingService`. You can also provide your own implementation of our `TracingService` interface. For more details on tracing [see below](#tracing).
* `AutowireCapableBeanFactory beanFactory`: used to create the lock service (`OutboxLockService`)


#### Setup the `OutboxProcessor` from `outbox-kafka-spring-reactive`

Only slightly different looks the setup of the `OutboxProcessor` for reactive applications:

```java
@Configuration
@ComponentScan(basePackages = "one.tomorrow.transactionaloutbox.reactive")
public class TransactionalOutboxConfig {

    private Duration processingInterval = Duration.ofMillis(200);
    private Duration outboxLockTimeout = Duration.ofSeconds(5);
    private String lockOwnerId = lockOwnerId();
    private String eventSource = "my-service";
    private CleanupSettings cleanupSettings = CleanupSettings.builder()
            .interval(Duration.ofDays(1))
            .retention(Duration.ofDays(30))
            .build();

    @Bean
    public OutboxProcessor outboxProcessor(
            OutboxRepository repository,
            OutboxLockService lockService,
            Map<String, Object> producerProps,
            TracingService tracingService
    ) {
        return new OutboxProcessor(
                repository,
                lockService,
                new DefaultKafkaProducerFactory(producerProps),
                processingInterval,
                outboxLockTimeout,
                lockOwnerId,
                eventSource,
                cleanupSettings,
                tracingService
        );
    }

    private static String lockOwnerId() {
        try { return InetAddress.getLocalHost().getHostName(); }
        catch (UnknownHostException e) { throw new RuntimeException(e); }
    }

}
```

#### Setup the `OutboxProcessor` from `outbox-kafka-quarkus`

For Quarkus applications, the extension automatically configures the `OutboxProcessor` - no manual setup is required! Simply add the dependency and configure via `application.properties`:

```properties
# Kafka configuration (standard Quarkus Kafka config)
kafka.bootstrap.servers=localhost:9092

# Transactional Outbox configuration
one.tomorrow.transactional-outbox.enabled=true
one.tomorrow.transactional-outbox.processing-interval=PT0.2S
one.tomorrow.transactional-outbox.lock-timeout=PT5S
one.tomorrow.transactional-outbox.lock-owner-id=my-service-instance-1
one.tomorrow.transactional-outbox.event-source=my-service

# Optional: Automatic cleanup configuration
one.tomorrow.transactional-outbox.cleanup.interval=PT1H
one.tomorrow.transactional-outbox.cleanup.retention=P30D
```

For detailed Quarkus-specific configuration and usage, see the [Quarkus module README](outbox-kafka-quarkus/README.md).

## Usage

In a service that changes the database (inside a transaction), create and serialize the message/event that should
be published to Kafka transactionally (i.e. only if the current transaction could be committed).

In a **classic application** this could look like this:

```java
@Autowired
private OutboxService outboxService;

@Transactional
public void doSomething(String id, String name) {

    // Here s.th. else would be done within the transaction, e.g. some entity created.

    SomeEvent event = SomeEvent.newBuilder()
            .setId(id)
            .setName(name)
            .build();
    Map<String, String> headers = Map.of(KafkaHeaders.HEADERS_VALUE_TYPE_NAME, event.getDescriptorForType().getFullName());
    outboxService.saveForPublishing("some-topic", id, event.toByteArray(), headers);
}
```

If you're in fact using protobuf for message serialization, you can use the `ProtobufOutboxService` as a shortcut.

In a **reactive application** it would look like this (you could also use `@Transactional` if you'd prefer this rather than using the `TransactionalOperator`):

```java
@Autowired
private OutboxService outboxService;
@Autowired
private TransactionalOperator rxtx;

public Mono<OutboxRecord> doSomething(String name) {

    // Here s.th. else would be done within the transaction, e.g. some entity created.
    return createSomeThing(name)
        .flatMap(someThing -> {
            SomeEvent event = SomeEvent.newBuilder()
                .setId(someThing.getId())
                .setName(someThing.getName())
                .build();
            Map<String, String> headers = Map.of(KafkaHeaders.HEADERS_VALUE_TYPE_NAME, event.getDescriptorForType().getFullName());
            return outboxService.saveForPublishing("some-topic", someThing.getId(), event.toByteArray(), headers);
        })
        .as(rxtx::transactional);

}
```

In a **quarkus application** it would look like this:

```java
@Inject
OutboxService outboxService;

@Transactional
public void doSomething(String id, String name) {

    // Here s.th. else would be done within the transaction, e.g. some entity created.

    SomeEvent event = SomeEvent.newBuilder()
            .setId(id)
            .setName(name)
            .build();
    Map<String, String> headers = Map.of(KafkaHeaders.HEADERS_VALUE_TYPE_NAME, event.getDescriptorForType().getFullName());
    outboxService.saveForPublishing("some-topic", id, event.toByteArray(), headers);
}
```

### Tracing

If you have tracing in place you're probably interested in getting the trace context propagated with Kafka messages as well.
We provide tracing context propagation out of the box for [micrometer-tracing](https://docs.micrometer.io/tracing/reference/index.html). If you're using something else you can provide your own implementation of the `TracingService` interface (for inspiration see `MicrometerTracingService`). If micrometer-tracing is not on the classpath, by default the `NoopTracingService` bean will be used as implementation.

The tracing context is propagated if there's an active tracing context when `OutboxService.saveForPublishing` is invoked.
If this is the case, the following will be provided:
* A span for the message in the transactional-outbox is created (with start timestamp set to the time 
  when the outbox record was created, and end timestamp set to the time when it's processed and sent to Kafka)
* Another span is created for sending the message to Kafka (start timestamp is the time when the `ProducerRecord` 
  is created, end timestamp is set when message sending got confirmed)
* Tracing headers are added to the Kafka message (using [Propagator.inject](https://javadoc.io/static/io.micrometer/micrometer-tracing/1.5.0-M3/io/micrometer/tracing/propagation/Propagator.html#inject(io.micrometer.tracing.TraceContext,java.lang.Object,io.micrometer.tracing.propagation.Propagator.Setter))), which can be extracted via
[Propagator.extract](https://javadoc.io/static/io.micrometer/micrometer-tracing/1.5.0-M3/io/micrometer/tracing/propagation/Propagator.html#extract(java.lang.Object,io.micrometer.tracing.propagation.Propagator.Getter)) on consumer side to continue or link the trace.

With the implementation for micrometer-tracing we rely on the related config btw, e.g. regarding sampling probability or tracing protocol W3C/B3.

You might also want to check the [Spring Boot docs for tracing](https://javadoc.io/static/io.micrometer/micrometer-tracing/1.5.0-M3/io/micrometer/tracing/propagation/Propagator.html#extract(java.lang.Object,io.micrometer.tracing.propagation.Propagator.Getter)).

### Metrics (optional)

Metrics work with PostgreSQL and MySQL without a schema migration. The `OutboxMetrics`
SPI lives in `commons`. Each framework module includes an optional Micrometer adapter,
following its tracing integration. No separate metrics artifact is needed. Micrometer is
an optional compile-time dependency; the application supplies its registry and exporter.

| Meter | Meaning |
|-------|---------|
| `outbox.pending` | Unprocessed records, counted up to the backlog count limit (default 10,000, see [Backlog sampling](#backlog-sampling)); a value at the limit means at least that many records |
| `outbox.oldest.pending.age` | Age in seconds of the first unprocessed record in ID order; zero for an empty outbox |
| `outbox.processor.active` | 1 if this processor believes it holds the processing lock, otherwise 0 |
| `outbox.publish.duration` | Timer with `outcome=success` or `outcome=failure`; its count is the number of publishing attempts |
| `outbox.publish.failures` | Number of failed publishing attempts |

Publishing success means that Kafka acknowledged the send. It does not mean the subsequent
`processed` database update succeeded, nor that a consumer handled the event. A retry is a new
attempt and is counted again. Quarkus measures until the processor observes the publisher's
future completion, which can include time awaiting earlier records in the batch.

The processor derives the `source` tag from `eventSource`. Use a distinct event source for each
independent processor sharing a registry. Tags do not include event IDs or message keys.

For Spring JDBC and Spring Reactive, inject `OutboxMetrics` into your processor bean factory,
just as you inject `TracingService`. Component scanning selects the Micrometer adapter when
Micrometer is on the classpath. Without a `MeterRegistry`, the adapter uses no-op instrumentation.
Existing constructors without `OutboxMetrics` retain their no-op behavior. Passing the injected
metrics bean enables publish timers and the active gauge without database polling.

#### Backlog sampling

The backlog gauges (`outbox.pending`, `outbox.oldest.pending.age`) are sampled by querying the
database, therefore backlog sampling is opt-in. For Spring JDBC and Spring Reactive, pass
`BacklogSettings` to enable it: `new BacklogSettings(interval)` uses the default count limit of
10,000, `new BacklogSettings(interval, countLimit)` accepts a custom positive limit.

```java
import one.tomorrow.transactionaloutbox.metrics.BacklogSettings;
import one.tomorrow.transactionaloutbox.metrics.OutboxMetrics;

// Spring JDBC processor bean factory
return new OutboxProcessor(repository, producerFactory, processingInterval,
        outboxLockTimeout, lockOwnerId, eventSource, cleanupSettings,
        tracingService, beanFactory, outboxMetrics,
        new BacklogSettings(Duration.ofSeconds(10)));
```

```java
// Spring Reactive processor bean factory
return new OutboxProcessor(repository, lockService, producerFactory, processingInterval,
        outboxLockTimeout, lockOwnerId, eventSource, 100, cleanupSettings,
        tracingService, outboxMetrics, new BacklogSettings(Duration.ofSeconds(10)));
```

For Quarkus, the extension registers the Micrometer producer when the Micrometer capability
is present. Otherwise it supplies a default no-op bean. No application CDI producer is required.
Publish timers and the active gauge are enabled automatically with Micrometer. To enable backlog
sampling, configure:

```properties
one.tomorrow.transactional-outbox.metrics.backlog.interval=PT10S
one.tomorrow.transactional-outbox.metrics.backlog.count-limit=10000
```

The count limit bounds the cost of the pending count query. Counting unprocessed records takes
time proportional to their number, so an unbounded count gets expensive exactly when a backlog
builds up. The query therefore counts at most `countLimit` records. If `outbox.pending` equals the
limit, at least that many records are pending, possibly many more. Choose a limit above the
thresholds you alert on. The oldest pending age is not affected by the limit.

Only the active lock holder samples the backlog. It registers backlog gauges on lock acquisition
and removes them when it observes lock loss. Inactive replicas expose no backlog series, so they
do not introduce `NaN` into aggregations. The active processor reports `NaN` until its first sample
or after a failed query. An empty outbox reports zero. Each sample uses a bounded count and an
indexed lookup of the first pending ID. The age follows processing order, which may differ from
the minimum creation timestamp if timestamps and IDs are out of order.

Backlog sampling runs on a separate daemon thread with at most one query in flight per processor,
including across lock handovers. Reactive queries remain asynchronous. Configure database/driver
query timeouts; a stuck query is not replaced with overlapping queries. Scraping gauges does not
query the database. Shutdown stops sampling and removes the processor's gauges. Counters and
timers remain as cumulative history. Metric callback exceptions are isolated from publishing.

For Prometheus, aggregate replicas of the **same outbox** with `max` for backlog and age:

```promql
max by (job, source) (outbox_pending)
max by (job, source) (outbox_oldest_pending_age_seconds)
sum by (job, source) (outbox_processor_active)
```

During handover, the old holder may continue reporting until its next lock refresh. `max` avoids
double-counting during that overlap. Summing ages is not meaningful. There can also be short gaps
with no backlog series. Use an alert's `for:` duration to tolerate handover gaps; use
`absent(outbox_pending{job="my-service", source="my-source"})` to detect a missing series where
backlog sampling is enabled. Group by any additional labels needed to separate independent outboxes.

The active sum should be 1 for an enabled outbox. A sustained value of 0 means no replica believes
it holds the lock; a value above 1 means multiple replicas do. Use `for:` on these alerts as well.
Exposing the registry through a Prometheus endpoint or another exporter remains the application's
responsibility.

#### Using a custom `OutboxMetrics` implementation

Instead of the Micrometer adapter you can provide your own `OutboxMetrics` implementation.

- **Spring JDBC / Spring Reactive:** pass your implementation to the `OutboxProcessor` constructor
  instead of the injected bean. Don't declare it as an additional `@Primary` bean, since the
  Micrometer adapter is already registered as `@Primary` when Micrometer is on the classpath.
- **Quarkus:** with Micrometer present, the extension's `OutboxMetrics` producer is not a default
  bean, so an additional producer of your own leads to an ambiguous dependency. Exclude the
  extension's producer and provide your own:

  ```properties
  quarkus.arc.exclude-types=one.tomorrow.transactionaloutbox.metrics.quarkus.MicrometerOutboxMetricsProducer
  ```

  ```java
  public class OutboxMetricsProducer {
      @Produces @Singleton
      OutboxMetrics outboxMetrics() { return new MyOutboxMetrics(); }
  }
  ```

  Without Micrometer, your producer simply replaces the extension's no-op default bean.

### How-To re-publish a message

In some cases, you need to re-publish a message. One example is when the consumer had an error on their side and fixed it now, then they still need the missed messages and had also had no DLT in place. For this, you can follow these steps:
1. Go into your database client and connect to the database of the sender
2. Find the right message entry in the table `outbox_kafka`
3. Update the `processed` to `NULL`. For example, with the following query:
    ```
    UPDATE outbox_kafka SET processed = NULL WHERE id = {id_from_message_to_be_republished}
    ```
4. After a very short moment, the message should be processed and published again.

If you have any questions, feel free to ask in the GitHub Discussions.


### How to house keep your outbox table

As the outbox table might contain data that you want to delete in regular intervals you can run cleanups according to the `CleanupSettings` documented above. If you prefer to take care of cleanup on your own, you can use the cleanup method in the outbox repositories to delete messages processed before a certain point in time. Make sure you have created an index on your outbox tables before using these cleanup methods:
```sql
CREATE INDEX idx_outbox_kafka_processed ON outbox_kafka (processed);
```

You could run regular scheduled jobs in your application that can trigger the cleanup methods in an interval suitable for your use case:

```java
public class Cleaner {
    @Autowired
    private OutboxRepository outboxRepository;

    private void cleanupOlderThanThirtyDays() {
        outboxRepository.deleteOutboxRecordByProcessedNotNullAndProcessedIsBefore(Instant.now().minus(Duration.ofDays(30)));
    }
}
```

or for reactive context:

```java
public class Cleaner {
  @Autowired
  private OutboxRepository outboxRepository;

  private void cleanupOlderThanThirtyDaysReactive() {
    outboxRepository.deleteOutboxRecordByProcessedNotNullAndProcessedIsBefore(Instant.now().minus(Duration.ofDays(30))).block();
  }
}
```

**Note:** if you don't use a clustered job scheduling so that all instances would run this (maybe concurrently) you can also check `OutboxProcessor.isActive()` as a guard for performing the cleanup.

## How-To Release

To release a new version follow this step
1. In your PR with the functional change, bump the version of `commons`, `outbox-kafka-spring`, `outbox-kafka-spring-reactive` or `outbox-kafka-quarkus` in the root `build.gradle.kts` to a non-`SNAPSHOT` version.
   * Try to follow semantic versioning, i.e. bump the major version for binary incompatible changes, the minor version for compatible changes with improvements/new features, and the patch version for bugfixes or non-functional changes like refactorings.
2. Merge your PR - the related pipeline will publish the new version(s) to Sonatype's staging repo (SNAPSHOTs are published to Maven Central Snapshots repository (and are kept for 90 days)).
3. To publish a release, follow https://central.sonatype.com/publishing/deployments
4. Push the released version(s) to the next SNAPSHOT version (choose the next higher patch version for this) - totally fine to push this to master directly
