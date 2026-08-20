package dev.payments.iso20022.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import dev.payments.iso20022.support.KafkaIntegrationTest;
import dev.payments.iso20022.support.TestDatabase;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

/**
 * Publish lag: how long an event sat in the outbox before it reached the broker.
 *
 * <p>This is the number that says whether the relay is keeping up, and it is the one the load-test
 * results table reports. The pending-age gauge answers "is something stuck"; only a per-event timer
 * answers "how long is a normal event waiting", which is what a latency budget is written against.
 *
 * <p>The relay is driven explicitly so the measured lag is the one this test caused.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(
        properties = {
            "iso20022.relay.enabled=false",
            // A small request-size ceiling so the oversized row in aFailedPublishRecordsNoLag is
            // genuinely undeliverable against a healthy broker. At the 1 MB default a 32 KB payload
            // sails through and that test asserts nothing.
            "spring.kafka.producer.properties.max.request.size=8192"
        })
class PublishLagTest extends KafkaIntegrationTest {

    @LocalServerPort
    private int port;

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private OutboxPublisher publisher;

    @BeforeEach
    void clear() {
        TestDatabase.clear(jdbc);
    }

    @Test
    void markingARowSentReportsHowLongItWaited() {
        seed("LAG-MEASURED", Duration.ofSeconds(3));

        var claimed = jdbc.queryForObject("SELECT id FROM payment_outbox WHERE msg_id = 'LAG-MEASURED'", Long.class);

        Duration reported = markSentDirectly(claimed);

        assertThat(reported)
                .as("the lag must be measured from created_at to sent_at, both database time")
                .isBetween(Duration.ofSeconds(3), Duration.ofSeconds(30));
    }

    @Test
    void theLagIsDatabaseTimeNotApplicationTime() {
        // A row created three seconds ago in DATABASE time. If the lag were computed as
        // Instant.now() minus a carried created_at, a host whose clock differs from the database
        // would report a different number for the same row - and two relay instances would disagree
        // about the same event. ARCHITECTURE.md 6 keeps every measured timestamp on one clock.
        seed("LAG-DB-TIME", Duration.ofSeconds(3));
        var id = jdbc.queryForObject("SELECT id FROM payment_outbox WHERE msg_id = 'LAG-DB-TIME'", Long.class);

        Duration reported = markSentDirectly(id);

        var fromTheDatabase = jdbc.queryForObject(
                "SELECT extract(epoch FROM (sent_at - created_at)) FROM payment_outbox WHERE id = ?", Double.class, id);

        assertThat(reported.toMillis() / 1000.0)
                .as("the reported lag must equal what the database itself computes")
                .isCloseTo(fromTheDatabase, org.assertj.core.data.Offset.offset(0.01));
    }

    @Test
    void publishingThroughTheRelayRecordsTheTimer() {
        seed("LAG-VIA-RELAY", Duration.ofSeconds(1));

        var outcome = publisher.publishBatch();
        assertThat(outcome.published()).isEqualTo(1);

        String metrics = scrape();

        assertThat(metrics)
                .as("the timer must be exposed with histogram buckets, not just a count and a sum")
                .contains("payments_outbox_publish_lag_seconds_bucket");
        assertThat(metrics).contains("payments_outbox_publish_lag_seconds_count");
        assertThat(metrics).contains("payments_outbox_publish_lag_seconds_sum");

        double count = valueOf(metrics, "payments_outbox_publish_lag_seconds_count");
        assertThat(count).as("one published event, one recorded sample").isEqualTo(1.0);

        double sum = valueOf(metrics, "payments_outbox_publish_lag_seconds_sum");
        assertThat(sum)
                .as("the sample must carry the real waiting time, not zero")
                .isGreaterThanOrEqualTo(1.0);
    }

    @Test
    void theTimerExistsBeforeAnythingHasBeenPublished() {
        // Registered eagerly like the counters. A meter that only appears after the first event
        // means a dashboard shows "no data" during exactly the outage it was built for.
        assertThat(scrape())
                .as("the timer must be registered at startup, not on first use")
                .contains("payments_outbox_publish_lag_seconds");
    }

    @Test
    void aFailedPublishRecordsNoLag() {
        // Lag means "time until it reached the broker". A row that never got there has no lag, and
        // recording zero would drag the percentile down and hide a real delay.
        seed("LAG-NOT-SENT", Duration.ofSeconds(1));
        jdbc.update(
                "UPDATE payment_outbox SET payload = decode(repeat('61', 32768), 'hex') WHERE msg_id = 'LAG-NOT-SENT'");

        double before = valueOf(scrape(), "payments_outbox_publish_lag_seconds_count");
        var outcome = publisher.publishBatch();
        double after = valueOf(scrape(), "payments_outbox_publish_lag_seconds_count");

        assertThat(outcome.failed()).isEqualTo(1);
        assertThat(after)
                .as("a failed publish must not contribute a lag sample")
                .isEqualTo(before);
    }

    private Duration markSentDirectly(long id) {
        return new OutboxRepository(jdbc).markSent(id);
    }

    private String scrape() {
        return restTemplate
                .getForEntity("http://localhost:" + port + "/actuator/prometheus", String.class)
                .getBody();
    }

    private static double valueOf(String metrics, String name) {
        return metrics.lines()
                .filter(line -> line.startsWith(name + " ") || line.startsWith(name + "{"))
                .mapToDouble(line -> Double.parseDouble(line.substring(line.lastIndexOf(' ') + 1)))
                .sum();
    }

    /** Seeds one pending outbox row whose {@code created_at} is {@code age} in the past. */
    private void seed(String msgId, Duration age) {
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
                        (msg_id, pmt_inf_id, event_type, partition_key, payload, status, correlation_id, created_at)
                    VALUES (?, ?, 'pacs.008.001.09', ?, decode('3c446f63756d656e742f3e', 'hex'),
                            'PENDING', gen_random_uuid(), now() - make_interval(secs => ?))
                    """, msgId, pmtInfId, msgId, (double) age.toSeconds());
        }
    }
}
