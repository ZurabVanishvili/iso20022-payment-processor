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
import org.junit.jupiter.api.Tag;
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
 * <p>The ratio assertion is measured <strong>against a baseline taken in this same run</strong>, not
 * against a wall-clock constant. A constant like "200 rows in under a second" is a statement about the
 * machine that happened to run it: it flakes on a busy host and asserts nothing on a fast one. Timing
 * the sequential mechanism here, now, with the same producer and the same payload, and comparing the
 * concurrent path against it, is a statement about the code.
 *
 * <p><strong>That was not enough, and two of these tests are excluded from the default gate.</strong>
 * A ratio still divides two wall-clock numbers, and on a two-core host running the whole suite the
 * numerator and denominator stop being comparable: the pipelined path can be descheduled while the
 * sequential baseline is not, or the reverse. Both timing assertions here have been observed failing
 * on such a host - {@code aBatchPublishesAtLeastThreeTimesFasterThanAwaitingEachSendInTurn} with a
 * 1.8x ratio (26.6 ev/s sequential against 47.6 ev/s pipelined), and
 * {@code aBatchStillRespectsTheBudgetDerivedFromTheTransactionTimeout} abandoning 80 of 200 records
 * that normally take under a second - while nothing about the relay had changed. A test that fails
 * because the machine was busy trains people to re-run it, and a test people re-run is not a gate.
 *
 * <p>So they carry {@code @Tag("timing")} and Surefire excludes that tag. Run them deliberately, on a
 * quiet machine, with {@code ./mvnw -B test -Ptiming}. <strong>Neither threshold was lowered</strong>
 * - lowering one would make it unable to detect a regression to serialised sends, which is the whole
 * reason it exists. T022.
 *
 * <p>The regression guard itself stays in the default gate, and it is the better assertion:
 * {@link #theProducerActuallyBatchesBecauseSendsAreIssuedBeforeBeingAwaited} reads the producer's own
 * {@code records-per-request-avg}, which is exactly 1.0 if sends are awaited one at a time no matter
 * how fast or slow the host is. Verified, not assumed: reverting {@code OutboxPublisher} to await
 * each send in turn makes that test report {@code records-per-request-avg was 1.00} and fail, on this
 * same host, while everything else stays green.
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

    /**
     * Fewer rows for the mechanism assertion, and that is the point rather than a convenience.
     *
     * <p>{@code records-per-request-avg} says whether sends were issued before being awaited, and 50
     * records demonstrate that exactly as well as 200 do. What 200 additionally requires is that the
     * whole batch fits inside {@code batchBudget()} - 10.5 s - which on a saturated two-core host it
     * does not: observed publishing 102 of 200 before the budget ran out, in a run where the tagged
     * timing test measured 421 ev/s twenty minutes earlier. That would make a mechanism assertion
     * fail for a wall-clock reason, which is the exact mistake T022 is about. The threshold itself is
     * untouched.
     */
    private static final int BATCHING_ROWS = 50;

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

    /**
     * Clears the tables and <strong>warms the producer</strong>, in that order.
     *
     * <p>The warm-up used to live inside
     * {@link #aBatchPublishesAtLeastThreeTimesFasterThanAwaitingEachSendInTurn}, which made every
     * other test in this class silently depend on that one running first. Tagging it {@code timing}
     * and excluding it from the gate is what exposed that: with the warm-up gone,
     * {@link #theProducerActuallyBatchesBecauseSendsAreIssuedBeforeBeingAwaited} inherited the
     * first-send cost - creating the producer and resolving the cluster id, both of which happen
     * <em>inside</em> {@code publishBatch()}'s transaction (ADR 0008, T025) - and spent its batch
     * budget before publishing all 200 rows.
     *
     * <p>Two records to two topics, because metadata is resolved per topic.
     */
    @BeforeEach
    void clearAndWarmTheProducer() throws Exception {
        TestDatabase.clear(jdbc);

        kafkaTemplate
                .send(new ProducerRecord<>(BASELINE_TOPIC, "warmup", PAYLOAD))
                .get(30, TimeUnit.SECONDS);
        kafkaTemplate.send(new ProducerRecord<>(TOPIC, "warmup", PAYLOAD)).get(30, TimeUnit.SECONDS);
    }

    @Test
    @Tag("timing")
    void aBatchPublishesAtLeastThreeTimesFasterThanAwaitingEachSendInTurn() throws Exception {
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
        seed(BATCHING_ROWS);

        var outcome = publisher.publishBatch();
        assertThat(outcome.published()).isEqualTo(BATCHING_ROWS);

        double recordsPerRequest = producerMetric("records-per-request-avg");
        log.info(
                "records-per-request-avg after a {}-row batch: {}", BATCHING_ROWS, "%.2f".formatted(recordsPerRequest));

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
    @Tag("timing")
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
