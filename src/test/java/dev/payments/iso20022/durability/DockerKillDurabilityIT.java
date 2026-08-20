package dev.payments.iso20022.durability;

import static org.assertj.core.api.Assertions.assertThat;

import dev.payments.iso20022.support.Pain001Signer;
import dev.payments.iso20022.support.TestXml;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * Kills the application container mid-load and proves nothing was left half-written.
 *
 * <p>This is deliberately NOT a {@code @SpringBootTest}. The claim being tested is about a process
 * dying, and an in-JVM test cannot kill the JVM it is running in - the most it can do is close a
 * context, which unwinds cleanly and therefore proves nothing. So the application runs in a
 * container, this test drives it over HTTP, and {@code docker kill} sends SIGKILL: no shutdown hook,
 * no graceful drain, no chance to finish a transaction.
 *
 * <p>Assertions are per {@code MsgId}, never aggregated. "The totals add up" would pass while one
 * instruction sat with half its outbox rows, which is exactly the corruption being looked for.
 *
 * <p>Run with {@code ./mvnw -B verify -Pdurability} against a stack already built.
 */
class DockerKillDurabilityIT {

    private static final String APP_PORT = System.getenv().getOrDefault("APP_PORT", "8080");
    private static final String DB_PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String BASE_URL = "http://localhost:" + APP_PORT;
    private static final String JDBC_URL = "jdbc:postgresql://localhost:" + DB_PORT + "/payments";

    private static final String APP_SERVICE = "app";
    private static final int PMT_INF_PER_INSTRUCTION = 2;

    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @Test
    void everyAcknowledgedInstructionSurvivesASigkillIntact() throws Exception {
        compose("up", "-d");
        awaitHealthy(Duration.ofSeconds(120));
        truncate();

        // Recorded BEFORE the kill and read back after it: these are the instructions the client
        // was promised, and every one of them must be whole.
        Set<String> acknowledged = ConcurrentHashMap.newKeySet();
        // Sent but never answered - the connection died with the container. Each of these is
        // allowed to be fully present or entirely absent, and nothing in between.
        Set<String> unanswered = ConcurrentHashMap.newKeySet();

        var stop = new AtomicBoolean();
        var sequence = new AtomicLong();

        try (var drivers = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 16; i++) {
                drivers.submit(() -> {
                    while (!stop.get()) {
                        String msgId = "KILL-%06d".formatted(sequence.incrementAndGet());
                        try {
                            HttpResponse<String> response = submit(msgId);
                            if (response.statusCode() == 202) {
                                acknowledged.add(msgId);
                            }
                        } catch (IOException | InterruptedException e) {
                            // The container went away mid-request. Whether the transaction
                            // committed before it died is unknowable from here, which is precisely
                            // the case the second assertion covers.
                            unanswered.add(msgId);
                            if (e instanceof InterruptedException) {
                                Thread.currentThread().interrupt();
                                return;
                            }
                        }
                    }
                });
            }

            Thread.sleep(Duration.ofSeconds(8));
            long acknowledgedBeforeKill = acknowledged.size();
            assertThat(acknowledgedBeforeKill)
                    .as("the kill has to land during actual traffic, or this test proves nothing")
                    .isGreaterThan(20);

            compose("kill", "-s", "SIGKILL", APP_SERVICE);
            Thread.sleep(Duration.ofSeconds(2));
            stop.set(true);
        }

        assertThat(exitCodeOf(APP_SERVICE))
                .as("SIGKILL is 137; a clean exit would mean the container shut down gracefully and"
                        + " this test measured an orderly shutdown instead of a crash")
                .isEqualTo(137);

        compose("up", "-d", APP_SERVICE);
        awaitHealthy(Duration.ofSeconds(120));

        Map<String, Integer> outboxRowsByMsgId = outboxRowCounts();
        Set<String> storedInstructions = storedInstructionIds();

        // 1. Everything the client was told we had, we have - complete.
        List<String> lost = new ArrayList<>();
        List<String> partial = new ArrayList<>();
        for (String msgId : acknowledged) {
            if (!storedInstructions.contains(msgId)) {
                lost.add(msgId);
            } else if (outboxRowsByMsgId.getOrDefault(msgId, 0) != PMT_INF_PER_INSTRUCTION) {
                partial.add(msgId);
            }
        }

        assertThat(lost)
                .as("a 202 that did not survive is a lost payment instruction - the failure this whole design exists"
                        + " to prevent")
                .isEmpty();
        assertThat(partial)
                .as("an instruction stored without its full set of outbox rows is a half-written record; the ingest"
                        + " transaction is supposed to make that state unreachable")
                .isEmpty();

        // 2. Everything we never answered is all-or-nothing.
        List<String> halfWritten = unanswered.stream()
                .filter(storedInstructions::contains)
                .filter(msgId -> outboxRowsByMsgId.getOrDefault(msgId, 0) != PMT_INF_PER_INSTRUCTION)
                .toList();

        assertThat(halfWritten)
                .as("an unanswered request may be fully applied or not applied at all, never partially")
                .isEmpty();

        // 3. No instruction anywhere is half-written, including ones this test never saw.
        List<String> anyPartial = storedInstructions.stream()
                .filter(msgId -> msgId.startsWith("KILL-"))
                .filter(msgId -> outboxRowsByMsgId.getOrDefault(msgId, 0) != PMT_INF_PER_INSTRUCTION)
                .toList();

        assertThat(anyPartial)
                .as("scanned every stored instruction, not just the ones tracked here")
                .isEmpty();

        System.out.printf(
                "durability: %d acknowledged, %d unanswered, %d stored, 0 lost, 0 partial%n",
                acknowledged.size(), unanswered.size(), storedInstructions.size());
    }

    private HttpResponse<String> submit(String msgId) throws IOException, InterruptedException {
        byte[] signed = Pain001Signer.sign(TestXml.fixtureWithMsgId(msgId));

        HttpRequest request = HttpRequest.newBuilder(URI.create(BASE_URL + "/v1/payments/instructions"))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/xml")
                .POST(HttpRequest.BodyPublishers.ofByteArray(signed))
                .build();

        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private void awaitHealthy(Duration budget) throws Exception {
        Instant deadline = Instant.now().plus(budget);
        while (Instant.now().isBefore(deadline)) {
            try {
                HttpResponse<String> response = http.send(
                        HttpRequest.newBuilder(URI.create(BASE_URL + "/actuator/health"))
                                .timeout(Duration.ofSeconds(2))
                                .GET()
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() == 200 && response.body().contains("\"status\":\"UP\"")) {
                    return;
                }
            } catch (IOException expected) {
                // Still starting: keep polling until the timeout.
            }
            Thread.sleep(500);
        }
        throw new IllegalStateException("Application never became healthy within " + budget);
    }

    private static void compose(String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of("docker", "compose"));
        Collections.addAll(command, args);

        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int exit = process.waitFor();
        if (exit != 0) {
            throw new IllegalStateException("docker compose " + String.join(" ", args) + " failed: " + output);
        }
    }

    private static int exitCodeOf(String service) throws Exception {
        Process idProcess = new ProcessBuilder("docker", "compose", "ps", "-a", "-q", service).start();
        String containerId = new String(idProcess.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        idProcess.waitFor();

        Process inspect =
                new ProcessBuilder("docker", "inspect", containerId, "--format", "{{.State.ExitCode}}").start();
        String exitCode = new String(inspect.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        inspect.waitFor();

        return Integer.parseInt(exitCode);
    }

    private static Connection connect() throws Exception {
        return DriverManager.getConnection(JDBC_URL, "payments", "payments");
    }

    private static void truncate() throws Exception {
        try (Connection connection = connect();
                var statement = connection.createStatement()) {
            statement.execute("DELETE FROM payment_dead_letter");
            statement.execute("DELETE FROM payment_outbox");
            statement.execute("DELETE FROM payment_instruction_status_history");
            statement.execute("DELETE FROM payment_instruction");
        }
    }

    private static Set<String> storedInstructionIds() throws Exception {
        Set<String> ids = new java.util.HashSet<>();
        try (Connection connection = connect();
                var statement = connection.createStatement();
                ResultSet rows = statement.executeQuery("SELECT msg_id FROM payment_instruction")) {
            while (rows.next()) {
                ids.add(rows.getString(1));
            }
        }
        return ids;
    }

    private static Map<String, Integer> outboxRowCounts() throws Exception {
        Map<String, Integer> counts = new java.util.HashMap<>();
        try (Connection connection = connect();
                var statement = connection.createStatement();
                ResultSet rows = statement.executeQuery("""
                        SELECT msg_id, count(*) AS rows_for_instruction
                          FROM (SELECT msg_id FROM payment_outbox
                                UNION ALL
                                SELECT msg_id FROM payment_dead_letter) AS every_event
                         GROUP BY msg_id
                        """)) {
            while (rows.next()) {
                counts.put(rows.getString("msg_id"), rows.getInt("rows_for_instruction"));
            }
        }
        return counts;
    }
}
