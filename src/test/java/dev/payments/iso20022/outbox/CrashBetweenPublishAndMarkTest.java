package dev.payments.iso20022.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import dev.payments.iso20022.support.KafkaIntegrationTest;
import dev.payments.iso20022.support.TestDatabase;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The window that makes delivery at-least-once rather than exactly-once, executed.
 *
 * <p>{@link OutboxPublisher} publishes and then marks, in that order, inside one transaction. If the
 * process dies between the broker acknowledgement and the marking commit, the mark is lost, the row
 * lock is released, and the next poll claims the row and publishes it again. Every document says so
 * — ADR 0001, {@code ARCHITECTURE.md} §4.3, the README's reliability section — and until this class
 * existed nothing proved it. The claim is load-bearing: it is the reason consumers are told they
 * <em>must</em> deduplicate on {@code (msg_id, pmt_inf_id)}.
 *
 * <p><strong>The crash is a rollback, and that is the whole mechanism rather than an approximation
 * of it.</strong> What a SIGKILL costs the publisher is precisely its uncommitted work: the
 * {@code UPDATE ... SET status = 'SENT'} that had not reached disk. Driving {@code publishBatch()}
 * inside an outer transaction that is then rolled back reproduces exactly that, deterministically,
 * with no mock and no second process — and it reproduces it <em>after</em> a real record has reached
 * a real broker, which is the half that matters. {@code DockerKillDurabilityIT} covers the other
 * side of the same coin, the ingest transaction, by actually killing the container.
 *
 * <p>The relay is off. These tests drive the publisher explicitly, so the two published records they
 * assert on are the two they caused.
 */
@SpringBootTest
@TestPropertySource(properties = "iso20022.relay.enabled=false")
class CrashBetweenPublishAndMarkTest extends KafkaIntegrationTest {

    private static final String TOPIC = "payments.pacs008.v1";

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private OutboxPublisher publisher;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @BeforeEach
    void clear() {
        TestDatabase.clear(jdbc);
    }

    @Test
    void aCrashAfterTheBrokerAcknowledgesLeavesTheRowPendingRatherThanSent() {
        String msgId = "CRASH-PENDING-01";
        seedInstruction(msgId);

        var outcome = publishThenCrash();

        assertThat(outcome.published())
                .as("the publish itself must have succeeded, or this test is measuring a failed send"
                        + " and not the crash window at all")
                .isEqualTo(1);

        var row = jdbc.queryForMap("SELECT status, sent_at, attempts FROM payment_outbox WHERE msg_id = ?", msgId);

        assertThat(row.get("status"))
                .as("the mark is uncommitted work and dies with the process; a row that stayed SENT"
                        + " would mean the event could be lost instead of duplicated")
                .isEqualTo("PENDING");
        assertThat(row.get("sent_at")).isNull();
        assertThat(row.get("attempts"))
                .as("a crash is not a delivery failure: recording an attempt here would spend the"
                        + " retry budget and eventually dead-letter a message that was delivered")
                .isEqualTo(0);
    }

    @Test
    void theRepublishedEventIsADuplicateCarryingTheKeysAConsumerDeduplicatesOn() {
        String msgId = "CRASH-REPUBLISH-01";
        seedInstruction(msgId);

        publishThenCrash();
        var recovered = publisher.publishBatch();

        assertThat(recovered.published())
                .as("the next poll must claim the row the crash released, or the event is lost")
                .isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM payment_outbox WHERE msg_id = ?", String.class, msgId))
                .isEqualTo("SENT");

        List<ConsumerRecord<String, byte[]>> published = drain(TOPIC, Duration.ofSeconds(10)).stream()
                .filter(record -> msgId.equals(record.key()))
                .toList();

        assertThat(published)
                .as("exactly the duplicate the at-least-once contract promises: one from the run that"
                        + " crashed, one from the run that recovered")
                .hasSize(2);
        assertThat(published)
                .extracting(record -> header(record, "msg_id") + "/" + header(record, "pmt_inf_id"))
                .as("both copies must carry the same deduplication key, or a consumer cannot tell"
                        + " they are the same event and the contract is unusable")
                .containsExactly(msgId + "/A", msgId + "/A");
        assertThat(published.getLast().value())
                .as("byte-identical, because both were published from the same stored payload")
                .isEqualTo(published.getFirst().value());
    }

    /**
     * Publishes a batch and then loses everything that publish wrote to the database.
     *
     * <p>{@code publishBatch()} propagates into this transaction rather than starting its own, so
     * {@code setRollbackOnly()} discards its {@code markSent} exactly as an unflushed commit is
     * discarded by a killed process. The record is already at the broker by then and no rollback can
     * recall it — which is the asymmetry the whole at-least-once argument rests on.
     */
    private OutboxPublisher.BatchOutcome publishThenCrash() {
        var template = new TransactionTemplate(transactionManager);
        return template.execute(status -> {
            OutboxPublisher.BatchOutcome outcome = publisher.publishBatch();
            status.setRollbackOnly();
            return outcome;
        });
    }

    private static String header(ConsumerRecord<String, byte[]> record, String name) {
        var header = record.headers().lastHeader(name);
        return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }

    /** One instruction, one outbox row, so "published twice" cannot be confused with "two rows". */
    private void seedInstruction(String msgId) {
        jdbc.update("""
                INSERT INTO payment_instruction
                    (msg_id, payload_sha256, raw_payload, status, nb_of_txs, nb_of_pmt_inf,
                     signer_subject_dn, signer_serial, correlation_id)
                VALUES (?, decode(repeat('00', 32), 'hex'), decode('00', 'hex'), 'ACCEPTED', 1, 1,
                        'CN=TEST-ONLY', '01', gen_random_uuid())
                """, msgId);

        jdbc.update("""
                INSERT INTO payment_outbox
                    (msg_id, pmt_inf_id, event_type, partition_key, payload, status, correlation_id)
                VALUES (?, 'A', 'pacs.008.001.09', ?, decode('3c446f63756d656e742f3e', 'hex'),
                        'PENDING', gen_random_uuid())
                """, msgId, msgId);
    }
}
