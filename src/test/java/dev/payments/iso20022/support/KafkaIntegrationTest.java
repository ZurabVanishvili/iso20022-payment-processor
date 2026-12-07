package dev.payments.iso20022.support;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.kafka.KafkaContainer;

/**
 * Adds a real Kafka to {@link PostgresIntegrationTest}.
 *
 * <p>{@code org.testcontainers.kafka.KafkaContainer} - not the deprecated
 * {@code org.testcontainers.containers.KafkaContainer}, whose bootstrap string carried a protocol
 * prefix that the new one omits. Same singleton-and-leak pattern as Postgres: a {@code @Container}
 * field is stopped when its declaring class finishes, so every test class would pay the start cost
 * again. The native image starts in about a second, which is why this is affordable at all.
 */
public abstract class KafkaIntegrationTest extends PostgresIntegrationTest {

    private static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka-native:4.0.0");

    static {
        KAFKA.start();
    }

    @DynamicPropertySource
    static void kafkaProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
    }

    protected static String kafkaBootstrapServers() {
        return KAFKA.getBootstrapServers();
    }

    /**
     * Freezes the broker process. Its port stays mapped, so to a producer it is a broker that accepts
     * connections and never answers - an outage, not a reconfiguration. Stopping the container instead
     * would give it a new host port on restart and break every client's bootstrap address.
     */
    protected static void pauseBroker() {
        if (!brokerPaused()) {
            KAFKA.getDockerClient().pauseContainerCmd(KAFKA.getContainerId()).exec();
        }
    }

    /** Safe to call whether or not the broker is paused, so it can sit in an {@code @AfterEach}. */
    protected static void resumeBroker() {
        if (brokerPaused()) {
            KAFKA.getDockerClient().unpauseContainerCmd(KAFKA.getContainerId()).exec();
        }
    }

    private static boolean brokerPaused() {
        return Boolean.TRUE.equals(KAFKA.getDockerClient()
                .inspectContainerCmd(KAFKA.getContainerId())
                .exec()
                .getState()
                .getPaused());
    }

    /** A record header as text, or {@code null} if the record does not carry it. */
    protected static String header(ConsumerRecord<String, byte[]> record, String name) {
        var header = record.headers().lastHeader(name);
        return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }

    /** Drains a topic from the beginning. Returns whatever has arrived within the timeout. */
    protected static List<ConsumerRecord<String, byte[]>> drain(String topic, Duration timeout) {
        Map<String, Object> config = Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG,
                KAFKA.getBootstrapServers(),
                ConsumerConfig.GROUP_ID_CONFIG,
                "test-" + UUID.randomUUID(),
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG,
                "earliest",
                ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG,
                false);

        var records = new java.util.ArrayList<ConsumerRecord<String, byte[]>>();
        try (var consumer = new KafkaConsumer<>(config, new StringDeserializer(), new ByteArrayDeserializer())) {
            consumer.subscribe(List.of(topic));
            long deadline = System.nanoTime() + timeout.toNanos();
            while (System.nanoTime() < deadline) {
                consumer.poll(Duration.ofMillis(200)).forEach(records::add);
            }
        }
        return List.copyOf(records);
    }
}
