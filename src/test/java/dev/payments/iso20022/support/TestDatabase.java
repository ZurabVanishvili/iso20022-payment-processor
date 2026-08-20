package dev.payments.iso20022.support;

import java.util.List;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;

/** Empties the payment tables between tests. */
public final class TestDatabase {

    private static final int MAX_ATTEMPTS = 5;

    /** Children first: the last entry is the parent every other table references. */
    private static final List<String> IN_DELETION_ORDER = List.of(
            "payment_dead_letter", "payment_outbox", "payment_instruction_status_history", "payment_instruction");

    private TestDatabase() {}

    /**
     * Empties every payment table, retrying while a live scheduler keeps writing into them.
     *
     * <p><strong>The race is inherent, and two obvious fixes each trade it for a different
     * failure.</strong> Three test classes deliberately run the relay and the status sweeper against
     * these same tables, so cleanup in a {@code @BeforeEach} genuinely competes with a background
     * writer. Both of these were tried and measured:
     *
     * <ul>
     *   <li>four sequential {@code DELETE}s let the sweeper insert a
     *       {@code payment_instruction_status_history} row between the history delete and the
     *       instruction delete, and the instruction delete then violates a foreign key;
     *   <li>{@code TRUNCATE} closes that window but takes {@code ACCESS EXCLUSIVE} on all four
     *       tables, which deadlocks against a scheduler holding {@code ACCESS SHARE} on them in a
     *       different order - observed as {@code deadlock detected} in {@code RelayThroughputTest};
     *   <li>one statement with data-modifying CTEs takes only {@code ROW EXCLUSIVE}, so it cannot
     *       deadlock - but the parent delete's {@code NO ACTION} foreign-key trigger fires at
     *       statement end against a <em>fresh</em> snapshot, so it still sees a history row the
     *       sweeper committed mid-statement. Reproduced on 1 run in 3.
     * </ul>
     *
     * <p>So the statement shape cannot fix this; only removing the concurrency could, and these
     * classes exist to run those schedulers. The cleanup therefore retries on the one conflict a
     * concurrent writer can cause. It terminates because each pass removes the rows the sweeper
     * needs in order to produce more work.
     */
    public static void clear(JdbcTemplate jdbc) {
        List<String> present =
                IN_DELETION_ORDER.stream().filter(table -> exists(jdbc, table)).toList();
        if (present.isEmpty()) {
            return;
        }

        DataAccessException last = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                jdbc.execute(deleteEverything(present));
                return;
            } catch (DataIntegrityViolationException | PessimisticLockingFailureException e) {
                // The concurrent-writer conflict, and only that. Anything else is a real defect and
                // is rethrown immediately rather than retried into a timeout.
                last = e;
            }
        }
        throw new IllegalStateException(
                "Could not empty the payment tables in " + MAX_ATTEMPTS + " attempts; a scheduler is still writing",
                last);
    }

    /** Children as data-modifying CTEs, the parent as the final delete: one statement, one pass. */
    private static String deleteEverything(List<String> present) {
        var sql = new StringBuilder();
        for (int i = 0; i < present.size() - 1; i++) {
            sql.append(i == 0 ? "WITH " : ", ")
                    .append("c")
                    .append(i)
                    .append(" AS (DELETE FROM ")
                    .append(present.get(i))
                    .append(")");
        }
        if (present.size() > 1) {
            sql.append(' ');
        }
        return sql.append("DELETE FROM ").append(present.getLast()).toString();
    }

    /** Tables arrive slice by slice, so a not-yet-created one is expected rather than an error. */
    private static boolean exists(JdbcTemplate jdbc, String table) {
        Integer found = jdbc.queryForObject(
                "SELECT count(*) FROM information_schema.tables WHERE table_name = ?", Integer.class, table);
        return found != null && found > 0;
    }
}
