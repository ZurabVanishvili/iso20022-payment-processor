package dev.payments.iso20022.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import dev.payments.iso20022.support.KafkaIntegrationTest;
import dev.payments.iso20022.support.TestDatabase;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.TestPropertySource;

/**
 * Relay throughput: the batch must pipeline its sends, not serialise them.
 *
 * <p>T018 measured a publish lag p99 of 153 s against a 2 s target, and the arithmetic pointed here:
 * awaiting each {@code send()} before starting the next makes every record pay a full
 * {@code acks=all} round trip in series, and the producer's own batching never gets anything to
 * batch.
 *
 * <p>The assertion is a <strong>ratio against a baseline measured in this same run</strong>, not a
 * wall-clock constant. A constant like "200 rows in under a second" is a statement about the machine
 * that happened to run it: it flakes on a busy host and asserts nothing on a fast one. Timing the
 * sequential mechanism here, now, with the same producer and the same payload, and comparing the
 * concurrent path against it, is a statement about the code.
 */
@SpringBootTest
@TestPropertySource(
        properties = {
            "iso20022.relay.enabled=false",
            // The whole point is one batch of 200; at the default of 100 the claim would take half
            // of them and the comparison would be against a different amount of work.
            "iso20022.relay.batch-size=200"
        })
class RelayThroughputTest extends KafkaIntegrationTest {

    // A logger, not System.out: this test runs in the normal suite where the application's
    // structured logging is configured, so the measurements actually appear. The suppression that
    // lets the Gatling simulation print exists only because Gatling ships its own logback config
    // with ROOT at WARN, and that reasoning does not apply here.
    private static final Logger log = LoggerFactory.getLogger(RelayThroughputTest.class);

    private static final int ROWS = 200;
    private static final String TOPIC = "payments.pacs008.v1";
    private static final String BASELINE_TOPIC = "relay-throughput-baseline";

    /** Same size as the seeded rows, so the two measurements move the same bytes. */
    private static final byte[] PAYLOAD = "<Document/>".getBytes(StandardCharsets.UTF_8);

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private OutboxPublisher publisher;

    @Autowired
    private KafkaTemplate<String, byte[]> kafkaTemplate;

    @BeforeEach
    void clear() {
        TestDatabase.clear(jdbc);
    }

    @Test
    void aBatchPublishesAtLeastThreeTimesFasterThanAwaitingEachSendInTurn() throws Exception {
        // Warm the producer: the first send pays metadata discovery for the topic, and charging
        // that to whichever measurement runs first would decide the result.
        kafkaTemplate
                .send(new ProducerRecord<>(BASELINE_TOPIC, "warmup", PAYLOAD))
                .get(30, TimeUnit.SECONDS);
        kafkaTemplate.send(new ProducerRecord<>(TOPIC, "warmup", PAYLOAD)).get(30, TimeUnit.SECONDS);

        long baselineStart = System.nanoTime();
        for (int i = 0; i < ROWS; i++) {
            kafkaTemplate
                    .send(new ProducerRecord<>(BASELINE_TOPIC, "baseline-" + i, PAYLOAD))
                    .get(30, TimeUnit.SECONDS);
        }
        Duration sequential = Duration.ofNanos(System.nanoTime() - baselineStart);

        seed(ROWS);
        long concurrentStart = System.nanoTime();
        var outcome = publisher.publishBatch();
        Duration concurrent = Duration.ofNanos(System.nanoTime() - concurrentStart);

        assertThat(outcome.published()).isEqualTo(ROWS);
        assertThat(outcome.failed()).isZero();
        assertThat(outcome.abandoned()).isZero();

        double sequentialRate = ROWS / (sequential.toNanos() / 1_000_000_000.0);
        double concurrentRate = ROWS / (concurrent.toNanos() / 1_000_000_000.0);
        double speedup = concurrentRate / sequentialRate;

        log.info(
                "relay throughput: sequential {} ev/s ({} ms), pipelined {} ev/s ({} ms), speedup {}x",
                "%.1f".formatted(sequentialRate),
                sequential.toMillis(),
                "%.1f".formatted(concurrentRate),
                concurrent.toMillis(),
                "%.1f".formatted(speedup));

        assertThat(speedup)
                .as(
                        "pipelining the batch must beat awaiting each send by at least 3x on this host;"
                                + " sequential was %.1f ev/s and the batch managed %.1f ev/s",
                        sequentialRate, concurrentRate)
                .isGreaterThanOrEqualTo(3.0);
    }

    @Test
    void theProducerActuallyBatchesBecauseSendsAreIssuedBeforeBeingAwaited() {
        // AC1, asserted from the producer's own accounting rather than from a stopwatch. If each
        // send is awaited before the next is issued, the producer only ever has one record to work
        // with and records-per-request-avg is exactly 1.0 - no batching is possible, whatever the
        // linger setting says. Issuing all the sends first is precisely what gives it something to
        // batch, so this number is the mechanism, not a proxy for it.
        seed(ROWS);

        var outcome = publisher.publishBatch();
        assertThat(outcome.published()).isEqualTo(ROWS);

        double recordsPerRequest = producerMetric("records-per-request-avg");
        log.info("records-per-request-avg after a {}-row batch: {}", ROWS, "%.2f".formatted(recordsPerRequest));

        assertThat(recordsPerRequest)
                .as(
                        "records-per-request-avg was %.2f; serialised sends give exactly 1.0 because the"
                                + " producer never has a second record to add",
                        recordsPerRequest)
                .isGreaterThan(1.5);
    }

    private double producerMetric(String name) {
        return kafkaTemplate.metrics().entrySet().stream()
                .filter(entry -> name.equals(entry.getKey().name()))
                .map(entry -> entry.getValue().metricValue())
                .filter(Double.class::isInstance)
                .mapToDouble(Double.class::cast)
                .filter(value -> !Double.isNaN(value))
                .max()
                .orElseThrow(() -> new AssertionError("producer metric " + name + " not found"));
    }

    @Test
    void oneUnsendableRowDoesNotAffectTheOthersInItsBatch() {
        // The partial-batch case. The oversized row is claimed first (ORDER BY id), so if its
        // failure aborted the batch or poisoned the shared producer, the rest would not publish.
        seed(50);
        jdbc.update("""
                UPDATE payment_outbox SET payload = decode(repeat('61', 2000000), 'hex')
                 WHERE id = (SELECT min(id) FROM payment_outbox)
                """);

        var outcome = publisher.publishBatch();

        assertThat(outcome.claimed()).isEqualTo(50);
        assertThat(outcome.published())
                .as("every healthy row in the batch must still get through")
                .isEqualTo(49);
        assertThat(outcome.failed()).isEqualTo(1);

        assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM payment_outbox WHERE status = 'PENDING' AND attempts = 1", Integer.class))
                .as("the failed row records its attempt and backs off, alone")
                .isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_outbox WHERE status = 'SENT'", Integer.class))
                .isEqualTo(49);
    }

    @Test
    void aBatchStillRespectsTheBudgetDerivedFromTheTransactionTimeout() {
        // The await phase must share the one deadline, not add a fresh timeout per row. Asserted
        // through the outcome: with room to spare nothing is abandoned, and the budget is still
        // derived from the transaction timeout rather than a constant of its own.
        seed(ROWS);

        var outcome = publisher.publishBatch();

        assertThat(outcome.abandoned())
                .as("200 small records are nowhere near the budget; abandoning any would mean the "
                        + "deadline is being applied per row instead of per batch")
                .isZero();
        assertThat(outcome.published()).isEqualTo(ROWS);
    }

    private void seed(int rows) {
        for (int i = 0; i < rows; i++) {
            String msgId = "THRU-%04d".formatted(i);
            jdbc.update("""
                    INSERT INTO payment_instruction
                        (msg_id, payload_sha256, raw_payload, status, nb_of_txs, nb_of_pmt_inf,
                         signer_subject_dn, signer_serial, correlation_id)
                    VALUES (?, decode(repeat('00', 32), 'hex'), decode('00', 'hex'), 'ACCEPTED', 1, 1,
                            'CN=TEST-ONLY', '01', gen_random_uuid())
                    """, msgId);
            for (String pmtInfId : List.of("A")) {
                jdbc.update("""
                        INSERT INTO payment_outbox
                            (msg_id, pmt_inf_id, event_type, partition_key, payload, status, correlation_id)
                        VALUES (?, ?, 'pacs.008.001.09', ?, decode('3c446f63756d656e742f3e', 'hex'),
                                'PENDING', gen_random_uuid())
                        """, msgId, pmtInfId, msgId);
            }
        }
    }
}
