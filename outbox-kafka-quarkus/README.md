# Transactional Outbox for Quarkus

This module provides a Quarkus extension for the [Transactional Outbox Pattern](https://microservices.io/patterns/data/transactional-outbox.html) implementation for Kafka.

## Features

- **Zero-configuration setup**: The extension automatically configures the outbox processor and required beans
- **Quarkus-native**: Built as a proper Quarkus extension with compile-time optimization
- **JPA/Hibernate ORM integration**: Works seamlessly with Quarkus Hibernate ORM
- **Configuration via application.properties**: All settings configurable through standard Quarkus configuration
- **OpenTelemetry tracing support**: Automatic tracing integration when `quarkus-opentelemetry` is present
- **Micrometer metrics support**: Publish metrics when `quarkus-micrometer` is present, optional backlog metrics
- **Health checks**: Health checks ensure that the outbox is processed properly
- **Test support**: The extension supports in-memory testing using the SmallRye testing connector

## Installation

Add the following dependency to your Quarkus project:

```xml
<dependency>
    <groupId>one.tomorrow.transactional-outbox</groupId>
    <artifactId>outbox-kafka-quarkus</artifactId>
    <version>${transactional-outbox.version}</version>
</dependency>
```

Or with Gradle:

```kotlin
implementation("one.tomorrow.transactional-outbox:outbox-kafka-quarkus:${transactionalOutboxVersion}")
```

## Required Dependencies

The extension requires the following Quarkus capabilities to be present:

- `quarkus-hibernate-orm` - For JPA/database operations
- `quarkus-kafka-client` - For Kafka producer functionality

Optional dependencies:
- `quarkus-opentelemetry` - For distributed tracing support
- `quarkus-micrometer` (with a registry such as `quarkus-micrometer-registry-prometheus`) - For metrics support

## Database Setup

Create the required tables using Flyway, Liquibase, or your preferred migration tool. Use the DDL from:
[postgresql.sql](src/main/resources/one/tomorrow/transactionaloutbox/schema/postgresql.sql)

Example with Flyway:

```sql
-- V1__add_outbox_tables.sql
CREATE TABLE outbox_kafka
(
  id         BIGSERIAL PRIMARY KEY,
  topic      VARCHAR(249) NOT NULL,
  key        VARCHAR(249),
  value      BYTEA,
  headers    JSONB,
  created    TIMESTAMP    NOT NULL DEFAULT NOW(),
  processed  TIMESTAMP
);

CREATE TABLE outbox_kafka_lock
(
  id              CHARACTER VARYING(32) PRIMARY KEY,
  owner_id        CHARACTER VARYING(128) NOT NULL,
  valid_until     TIMESTAMP WITHOUT TIME ZONE NOT NULL
);

CREATE INDEX idx_outbox_kafka_not_processed ON outbox_kafka (id) WHERE processed IS NULL;
CREATE INDEX idx_outbox_kafka_processed ON outbox_kafka (processed);
```

## Configuration

Configure the outbox processor in your `application.properties`:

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

# Optional: Backlog metrics (requires quarkus-micrometer)
one.tomorrow.transactional-outbox.metrics.backlog.interval=PT10S
```

### Configuration Properties

| Property | Default | Description |
|----------|---------|-------------|
| `one.tomorrow.transactional-outbox.enabled` | `true` | Whether the outbox processor is enabled |
| `one.tomorrow.transactional-outbox.processing-interval` | `PT0.2S` | Interval between outbox processing cycles (should be significantly smaller than lock-timeout) |
| `one.tomorrow.transactional-outbox.lock-timeout` | `PT5S` | Time after which a lock is considered stale and can be acquired by another instance |
| `one.tomorrow.transactional-outbox.lock-owner-id` | *required* | Unique identifier for this instance (e.g., hostname, pod name) |
| `one.tomorrow.transactional-outbox.event-source` | *required* | Source identifier used in the `x-source` header of published messages |
| `one.tomorrow.transactional-outbox.cleanup.interval` | *(disabled)* | Interval for automatic cleanup of processed records |
| `one.tomorrow.transactional-outbox.cleanup.retention` | *(disabled)* | How long to keep processed records before deletion |
| `one.tomorrow.transactional-outbox.metrics.backlog.interval` | *(disabled)* | Interval for sampling the backlog (pending count and age of the oldest pending record); only the lock holder queries the database |
| `one.tomorrow.transactional-outbox.metrics.backlog.count-limit` | `10000` | Upper bound for the pending count query, to bound its cost; a value at the limit means at least this many pending records (see [Backlog sampling](../README.md#backlog-sampling)) |

**Important Notes:**
- `lock-owner-id` must be unique per instance for proper distributed locking
- `processing-interval` should be significantly smaller than `lock-timeout`
- `lock-timeout` should be higher than typical GC pauses but smaller than acceptable message delay

## Usage

### Basic Usage

Inject the `OutboxService` and use it within JPA transactions:

```java
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.transaction.Transactional;
import one.tomorrow.transactionaloutbox.service.OutboxService;

@ApplicationScoped
public class OrderService {

    @Inject
    OutboxService outboxService;
    
    @Inject
    EntityManager entityManager;

    @Transactional
    public void processOrder(String orderId, String customerEmail) {
        // Save your business entity
        Order order = new Order(orderId, customerEmail);
        entityManager.persist(order);

        // Prepare event for publishing
        OrderProcessedEvent event = OrderProcessedEvent.newBuilder()
            .setOrderId(orderId)
            .setCustomerEmail(customerEmail)
            .build();

        // Store message in outbox (will be published after transaction commits)
        outboxService.saveForPublishing(
            "order-events", 
            orderId, 
            event.toByteArray()
        );
    }
}
```

### With Custom Headers

```java
@Transactional
public void processOrderWithHeaders(String orderId, String customerEmail) {
    // ... business logic ...

    Map<String, String> headers = Map.of(
        "event-type", "OrderProcessed",
        "event-version", "v1",
        "correlation-id", UUID.randomUUID().toString()
    );

    outboxService.saveForPublishing(
        "order-events", 
        orderId, 
        event.toByteArray(),
        headers
    );
}
```

## Message Headers

Published messages include the following headers:

- `x-sequence`: Database sequence/ID of the outbox record (for deduplication/ordering)
- `x-source`: The configured `event-source` value, can be useful for clients and for migration scenarios
- OpenTelemetry tracing headers (when tracing is enabled)
- Any custom headers you provide

## Tracing Integration

When `quarkus-opentelemetry` is present, the extension automatically:

- Creates spans for outbox processing
- Propagates trace context to Kafka messages
- Links outbox storage and message publishing in traces

No additional configuration is required - tracing works out of the box with your existing OpenTelemetry setup.

## Metrics Integration

When `quarkus-micrometer` is present, the extension automatically records publish timers/failures and
whether the processor holds the lock (`outbox.processor.active`). This doesn't query the database.
Backlog metrics (`outbox.pending`, `outbox.oldest.pending.age`) query the database and are only enabled
if `one.tomorrow.transactional-outbox.metrics.backlog.interval` is configured.

See the [main README](../README.md#metrics-optional) for the meters, recommended Prometheus queries
and how to use a custom `OutboxMetrics` implementation.

## Health Checks

If `quarkus-smallrye-health` is present, the extension provides comprehensive health checks for:

- **Outbox processor status**: Whether the processor is enabled, active, and functioning correctly
- **Lock acquisition monitoring**: Tracks when the processor last attempted to acquire the distributed lock
- **Message processing monitoring**: Checks the age of the oldest unprocessed message to detect processing stalls
- **Database connectivity**: Verifies the processor can communicate with the database
- **Stale detection**: Alerts if the processor hasn't attempted lock acquisition recently (indicating potential issues)

The health check is available at the standard Quarkus health endpoints:
- `/q/health/ready` - Includes the outbox processor readyness check
- `/q/health` - Complete health information

### Health Check Response

The health check provides detailed information about the processor state:

```json
{
  "status": "UP",
  "checks": [
    {
      "name": "transactional-outbox-processor",
      "status": "UP",
      "data": {
        "enabled": true,
        "lockOwnerId": "my-service-instance-1",
        "active": true,
        "closed": false,
        "status": "active",
        "lastLockAttempt": "2025-01-15T10:30:45.123Z",
        "timeSinceLastLockAttempt": "PT2.5S",
        "oldestUnprocessedMessageAge": "PT30S",
        "oldestUnprocessedMessageCreated": "2025-01-15T10:29:15.123Z"
      }
    }
  ]
}
```

**Health Check Data Fields:**
- `enabled`: Whether the outbox processor is enabled in configuration
- `lockOwnerId`: The unique ID of this processor instance
- `active`: Whether this instance currently holds the processing lock
- `closed`: Whether the processor has been shut down
- `status`: Overall status (active/inactive/disabled/closed/stale/processing-stalled/error)
- `lastLockAttempt`: Timestamp of the last lock acquisition attempt
- `timeSinceLastLockAttempt`: Duration since last lock attempt
- `oldestUnprocessedMessageAge`: Age of the oldest unprocessed message (or "none" if no messages)
- `oldestUnprocessedMessageCreated`: Creation timestamp of the oldest unprocessed message
- `reason`: Explanation for unhealthy status

### Health Status Logic

- **UP**: Processor is functioning normally
  - Processor disabled (not an error)
  - Processor inactive (normal in multi-instance setup - only one should be active)
  - Processor active with fresh messages (age < 2×processing-interval)

- **DOWN**: Processor has issues that need attention
  - **processing-stalled**: Active processor has unprocessed messages older than 2×processing-interval
  - **stale**: Processor hasn't attempted lock acquisition in 2×lock-timeout
  - **closed**: Processor has been shut down
  - **error**: Unexpected error during health check

### Processing Stall Detection

The health check implements intelligent stall detection:
- Only triggers when processor is **active** (holds the lock)
- Compares oldest message age against **2×processing-interval** threshold
- Example: If `processing-interval=PT0.2S`, messages older than `PT0.4S` trigger an alert
- This catches scenarios where the processor is active but not actually processing messages

## Testing

### In-Memory Testing (Without Kafka)

The extension supports in-memory testing using the SmallRye testing connector (`smallrye-testing`, from `io.smallrye.reactive:smallrye-reactive-messaging-testing`), allowing you to test your application without requiring a real Kafka instance. This is particularly useful for integration tests that also work with incoming / outgoing Kafka messages.

#### Setup for In-Memory Testing

1. **Add the testing connector as test dependency:** `io.smallrye.reactive:smallrye-reactive-messaging-testing` (version managed by the Quarkus BOM; it replaces `smallrye-reactive-messaging-in-memory` since Quarkus 4).

2. **Configure channels to use the testing connector:**

```properties
# Test configuration (application-test.properties or test profile)
quarkus.kafka.devservices.enabled=false

# Configure outgoing channels to use the testing connector
mp.messaging.outgoing.my-channel.connector=smallrye-testing
mp.messaging.outgoing.my-channel.topic=my-topic
```

3. **Create an EmitterResolver implementation:**

```java
@ApplicationScoped
public class TestEmitterResolver implements EmitterMessagePublisher.EmitterResolver {

    @Channel("my-channel")
    MutinyEmitter<byte[]> myChannelEmitter;

    @Override
    public MutinyEmitter<byte[]> resolveBy(String topic) {
        if ("my-topic".equals(topic)) {
            return myChannelEmitter;
        }
        return null;
    }
}
```

4. **Write your test:**

```java
@QuarkusTest
public class OutboxInMemoryTest {

    @Inject
    OutboxService outboxService;

    @Inject
    @Connector("smallrye-testing")
    TestingConnector testingConnector;

    private TestOutgoing<byte[]> sink;

    @BeforeEach
    void setUp() {
        sink = testingConnector.outgoing("my-channel");
    }

    @Test
    @Transactional
    void testOutboxWithInMemoryKafka() {
        // Store message in outbox
        outboxService.saveForPublishing("my-topic", "key1", "test-message".getBytes());

        // Wait for message to be processed and published
        await().atMost(5, SECONDS)
            .until(() -> sink.sent(), hasSize(1));

        // Verify the published message
        Message<byte[]> message = sink.sent().get(0);
        assertEquals("test-message", new String(message.getPayload()));
        
        // Get Kafka metadata for key verification
        Optional<OutgoingKafkaRecordMetadata> metadata = 
            message.getMetadata(OutgoingKafkaRecordMetadata.class);
        assertEquals("key1", metadata.orElseThrow().getKey());

        sink.clear();
    }
}
```

This testing approach is demonstrated in the `OutboxProcessorInMemoryIntegrationTest`.

## Deployment Considerations

### Multiple Instances

The extension uses database-based locking to ensure only one instance processes the outbox at a time:

- Each instance tries to acquire a lock using its `lock-owner-id`
- If an instance crashes, others can take over after `lock-timeout`
- Configure unique `lock-owner-id` per instance (e.g., using hostname or pod name)

### Native Compilation

The extension is optimized for GraalVM native compilation and works with Quarkus native builds out of the box.

## Migration from Spring

If migrating from the Spring version:

1. Replace Spring dependency with Quarkus dependency
2. Remove manual `@Configuration` classes - the extension handles bean creation
3. Move configuration from Java code to `application.properties`
4. Replace `@Autowired` with `@Inject`
5. Use `@Transactional` (Jakarta) instead of Spring's `@Transactional`

## Troubleshooting

### Common Issues

**Outbox processor not starting:**
- Check that required dependencies are present
- Verify database tables exist
- Check configuration properties

**Lock acquisition failures:**
- Ensure `lock-owner-id` is unique per instance
- Check `lock-timeout` configuration
- Verify database connectivity

**Messages not being published:**
- Check Kafka configuration
- Verify outbox processor health checks
- Check application logs for errors

### Logging

Enable debug logging for troubleshooting:

```properties
quarkus.log.category."one.tomorrow.transactionaloutbox".level=DEBUG
```

### MySQL database configuration

Use MySQL 8.4+ with InnoDB and add `io.quarkus:quarkus-jdbc-mysql` to the application.
Apply [mysql.sql](src/main/resources/one/tomorrow/transactionaloutbox/schema/mysql.sql) through your migration tool, then configure:

```properties
quarkus.datasource.db-kind=mysql
quarkus.datasource.jdbc.url=jdbc:mysql://localhost:3306/app?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true
quarkus.hibernate-orm.jdbc.timezone=UTC
```

Supply credentials using your application's datasource configuration. Retain the schema's
case-sensitive lock owner collation. PostgreSQL applications can continue using their existing schema.
