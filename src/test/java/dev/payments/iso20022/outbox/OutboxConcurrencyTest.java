package dev.payments.iso20022.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.payments.iso20022.support.Concurrently;
import dev.payments.iso20022.support.KafkaIntegrationTest;
import dev.payments.iso20022.support.TestDatabase;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.TestPropertySource;

/**
 * The SKIP LOCKED claim, driven deterministically.
 *
 * <p>The scheduled relay is switched off here. Racing a background poller while asserting exact
 * counts is how a concurrency test becomes flaky and then gets deleted: the first version of this
 * test read 185 of 200 pending rows because the scheduler had already published fifteen of them.
 * Two publishers are driven explicitly instead, so what is being asserted is the property under
 * test and nothing else.
 */
@SpringBootTest
@TestPropertySource(properties = "iso20022.relay.enabled=false")
class OutboxConcurrencyTest extends KafkaIntegrationTest {

    private static final String TOPIC = "payments.pacs008.v1";
    private static final int INSTRUCTIONS = 100;
    private static final int ROWS_PER_INSTRUCTION = 2;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private OutboxPublisher publisher;

    @Autowired
    private ApplicationContext context;

    @BeforeEach
    void clear() {
        TestDatabase.clear(jdbc);
    }

    @Test
    void twoRelayInstancesPublishEveryRowExactlyOnceAndNeitherBlocks() {
        seed();
        int total = INSTRUCTIONS * ROWS_PER_INSTRUCTION;
        assertThat(pendingCount()).isEqualTo(total);

        long startedAt = System.nanoTime();
        List<Integer> publishedPerInstance = Concurrently.run(2, i -> drainWithPublisher());
        Duration elapsed = Duration.ofNanos(System.nanoTime() - startedAt);

        assertThat(publishedPerInstance.stream().mapToInt(Integer::intValue).sum())
                .as("between them the two relays must publish every row, and no row twice")
                .isEqualTo(total);
        assertThat(publishedPerInstance)
                .as("SKIP LOCKED means both do work; one instance taking everything would mean it serialised")
                .allSatisfy(count -> assertThat(count).isPositive());
        assertThat(pendingCount()).isZero();

        Set<String> seen = new HashSet<>();
        for (ConsumerRecord<String, byte[]> record : drain(TOPIC, Duration.ofSeconds(8))) {
            if (record.key() != null && record.key().startsWith("CONC-")) {
                String key = record.key() + "/" + header(record, "pmt_inf_id");
                assertThat(seen.add(key))
                        .as("no (msg_id, pmt_inf_id) pair may reach the broker twice: %s", key)
                        .isTrue();
            }
        }
        assertThat(seen).hasSize(total);

        assertThat(elapsed)
                .as("two relays contending on the same rows would serialise; SKIP LOCKED stops that")
                .isLessThan(Duration.ofSeconds(60));
    }

    @Test
    void aSecondPassFindsNothingBecauseSentRowsAreNeverReclaimed() {
        seed();
        drainWithPublisher();

        assertThat(publisher.publishBatch().claimed()).isZero();
    }

    @Test
    void theKafkaWarmUpIsNotRegisteredWhenTheRelayIsOff() {
        // The warm-up resolves a cluster id, which contacts the broker. Most contexts in this suite
        // have no Kafka container at all, so a warm-up that ran in them would add its operation
        // timeout to every one - which is why it is gated on the same property as the relay it
        // serves rather than running unconditionally.
        assertThat(context.getBeanNamesForType(KafkaClientWarmUp.class))
                .as("nothing should reach for a broker in a context that has deliberately switched the relay off")
                .isEmpty();
    }

    @Test
    void theClaimQueryUsesSkipLocked() {
        // Dropping SKIP LOCKED during a refactor would serialise the relay and every functional
        // test would still pass, so the statement itself is asserted. The behaviour is proven above.
        assertThat(OutboxRepository.CLAIM_PENDING_SQL)
                .contains("FOR UPDATE SKIP LOCKED")
                .contains("ORDER BY id")
                .contains("next_attempt_at <= now()");
    }

    @Test
    void startupFailsIfPublishTimeoutCouldOutliveItsTransaction() {
        assertThatThrownBy(() -> new RelayProperties(
                        TOPIC,
                        100,
                        Duration.ofMillis(200),
                        Duration.ofSeconds(5),
                        Duration.ofSeconds(9),
                        5,
                        Duration.ofSeconds(1),
                        Duration.ofSeconds(60)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("strictly less than transaction-timeout")
                .hasMessageContaining("pool starves");
    }

    @Test
    void startupFailsIfTheProducerCouldBlockPastWhatTheBatchBudgetLeaves() {
        // The sibling of the rule above, and the last gap in it. The budget is checked BETWEEN
        // sends, so a send issued one nanosecond inside it still runs to completion - a batch can
        // last batchBudget plus one blocking call. 5s of blocking against the 4.5s a 15s
        // transaction leaves is an overrun, and an overrun rolls the whole batch back, discarding
        // the attempt counts and backoff it had recorded.
        assertThatThrownBy(
                        () -> new ProducerBlockingHeadroomCheck(templateWithMaxBlockMs("5000"), productionTimeouts()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("max.block.ms")
                .hasMessageContaining("roll the whole batch back");
    }

    @Test
    void startupFailsWhenMaxBlockIsNotConfiguredAtAll() {
        // Kafka's default is 60s - four times the entire transaction - so "unset" is the worst case
        // rather than a neutral one, and must fail exactly like a bad value.
        assertThatThrownBy(() -> new ProducerBlockingHeadroomCheck(
                        new KafkaTemplate<>(new DefaultKafkaProducerFactory<>(Map.of())), productionTimeouts()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("max.block.ms");
    }

    @Test
    void theConfiguredProducerSatisfiesThatBoundInThisVeryContext() {
        // Not a restatement of the two above: this asserts the value actually shipped in
        // application.yml clears the bound, which is what makes the running context proof rather
        // than the constructor being exercised with hand-made numbers.
        assertThat(context.getBean(ProducerBlockingHeadroomCheck.class))
                .as("the context started, so the check passed against the real configuration")
                .isNotNull();
    }

    private static RelayProperties productionTimeouts() {
        return new RelayProperties(
                TOPIC,
                100,
                Duration.ofMillis(200),
                Duration.ofSeconds(15),
                Duration.ofSeconds(8),
                5,
                Duration.ofSeconds(1),
                Duration.ofSeconds(60));
    }

    private static KafkaTemplate<String, byte[]> templateWithMaxBlockMs(String value) {
        // Never used to create a producer - the check only reads the configuration map - so no
        // broker is contacted and no serializers are needed.
        return new KafkaTemplate<>(
                new DefaultKafkaProducerFactory<>(Map.of(ProducerConfig.MAX_BLOCK_MS_CONFIG, value)));
    }

    private int drainWithPublisher() {
        int published = 0;
        int batch;
        do {
            batch = publisher.publishBatch().published();
            published += batch;
        } while (batch > 0);
        return published;
    }

    private void seed() {
        for (int i = 0; i < INSTRUCTIONS; i++) {
            String msgId = "CONC-%04d".formatted(i);
            jdbc.update("""
                    INSERT INTO payment_instruction
                        (msg_id, payload_sha256, raw_payload, status, nb_of_txs, nb_of_pmt_inf,
                         signer_subject_dn, signer_serial, correlation_id)
                    VALUES (?, decode(repeat('00', 32), 'hex'), decode('00', 'hex'), 'ACCEPTED', 2, 2,
                            'CN=TEST-ONLY', '01', gen_random_uuid())
                    """, msgId);
            for (String pmtInfId : List.of("A", "B")) {
                jdbc.update("""
                        INSERT INTO payment_outbox
                            (msg_id, pmt_inf_id, event_type, partition_key, payload, status, correlation_id)
                        VALUES (?, ?, 'pacs.008.001.09', ?, decode('3c446f63756d656e742f3e', 'hex'),
                                'PENDING', gen_random_uuid())
                        """, msgId, pmtInfId, msgId);
            }
        }
    }

    private int pendingCount() {
        return jdbc.queryForObject("SELECT count(*) FROM payment_outbox WHERE status = 'PENDING'", Integer.class);
    }

    private static String header(ConsumerRecord<String, byte[]> record, String name) {
        var header = record.headers().lastHeader(name);
        return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }
}
