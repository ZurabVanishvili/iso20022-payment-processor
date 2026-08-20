package dev.payments.iso20022;

import static org.assertj.core.api.Assertions.assertThat;

import dev.payments.iso20022.support.PostgresIntegrationTest;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The migration is only real if it ran against PostgreSQL and left the schema the application
 * validates against. Asserting the SQL file exists proves nothing.
 */
class SchemaBaselineTest extends PostgresIntegrationTest {

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void flywayAppliedTheBaselineSuccessfully() {
        List<Map<String, Object>> applied = jdbc.queryForList(
                "SELECT version, description, success FROM flyway_schema_history ORDER BY installed_rank");

        assertThat(applied).isNotEmpty();
        assertThat(applied.getFirst()).containsEntry("version", "1").containsEntry("success", true);
        assertThat(applied).allSatisfy(row -> assertThat(row).containsEntry("success", true));
    }

    @Test
    void instructionTableCarriesTheIdempotencyKeyAsItsPrimaryKey() {
        List<String> primaryKeyColumns = jdbc.queryForList("""
                SELECT a.attname
                  FROM pg_index i
                  JOIN pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = ANY (i.indkey)
                 WHERE i.indrelid = 'payment_instruction'::regclass
                   AND i.indisprimary
                """, String.class);

        assertThat(primaryKeyColumns)
                .as("ingest idempotency is enforced by the database, not by a check-then-insert")
                .containsExactly("msg_id");
    }

    @Test
    void instructionTableCarriesTheExpectedOutboxCountForTheSweeper() {
        Integer notNull = jdbc.queryForObject("""
                SELECT count(*) FROM information_schema.columns
                 WHERE table_name = 'payment_instruction'
                   AND column_name = 'nb_of_pmt_inf'
                   AND is_nullable = 'NO'
                """, Integer.class);

        assertThat(notNull)
                .as("the terminal-status sweeper counts against nb_of_pmt_inf; a null would make status undecidable")
                .isEqualTo(1);
    }

    @Test
    void sweeperIndexIsPartialSoItNeverScansCompletedInstructions() {
        String definition = jdbc.queryForObject(
                "SELECT indexdef FROM pg_indexes WHERE indexname = 'ix_payment_instruction_accepted'", String.class);

        assertThat(definition).contains("WHERE").contains("ACCEPTED");
    }

    @Test
    void statusHistoryReferencesTheInstruction() {
        Integer foreignKeys = jdbc.queryForObject("""
                SELECT count(*) FROM information_schema.table_constraints
                 WHERE table_name = 'payment_instruction_status_history'
                   AND constraint_type = 'FOREIGN KEY'
                """, Integer.class);

        assertThat(foreignKeys).isEqualTo(1);
    }

    @Test
    void statusColumnRejectsAnUnknownState() {
        jdbc.update("""
                INSERT INTO payment_instruction
                    (msg_id, payload_sha256, raw_payload, status, nb_of_txs, nb_of_pmt_inf,
                     signer_subject_dn, signer_serial, correlation_id)
                VALUES ('CHK-1', decode(repeat('00', 32), 'hex'), '\\x00', 'ACCEPTED', 1, 1,
                        'CN=test', '01', gen_random_uuid())
                """);

        assertThat(jdbc.queryForObject("SELECT status FROM payment_instruction WHERE msg_id = 'CHK-1'", String.class))
                .isEqualTo("ACCEPTED");

        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                        jdbc.update("UPDATE payment_instruction SET status = 'SOMETHING_ELSE' WHERE msg_id = 'CHK-1'"))
                .as("an unknown status must be rejected by the database, not merely by an enum in Java")
                .hasMessageContaining("ck_payment_instruction_status");

        jdbc.update("DELETE FROM payment_instruction WHERE msg_id = 'CHK-1'");
    }
}
