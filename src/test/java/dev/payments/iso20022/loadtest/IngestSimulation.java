package dev.payments.iso20022.loadtest;

import static io.gatling.javaapi.core.CoreDsl.ByteArrayBody;
import static io.gatling.javaapi.core.CoreDsl.constantUsersPerSec;
import static io.gatling.javaapi.core.CoreDsl.details;
import static io.gatling.javaapi.core.CoreDsl.global;
import static io.gatling.javaapi.core.CoreDsl.rampUsersPerSec;
import static io.gatling.javaapi.core.CoreDsl.scenario;
import static io.gatling.javaapi.http.HttpDsl.http;
import static io.gatling.javaapi.http.HttpDsl.status;

import dev.payments.iso20022.support.Pain001Signer;
import dev.payments.iso20022.support.TestXml;
import io.gatling.javaapi.core.ScenarioBuilder;
import io.gatling.javaapi.core.Simulation;
import io.gatling.javaapi.http.HttpProtocolBuilder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

/**
 * The ingest load test.
 *
 * <p>Gatling rather than k6, and the reason is not preference. Every request must carry a
 * <em>distinct</em> {@code MsgId}, or the service correctly treats it as an idempotent replay and
 * skips the outbox insert - which would flatter the numbers by measuring the cheaper path. The
 * signature covers {@code GrpHdr/MsgId}, so a unique MsgId means a fresh signature per request, and
 * signing has to happen in the load driver. On the JVM that is one call to the project's own signer.
 *
 * <p><strong>Every payload is signed before the run starts, not during it.</strong> The first
 * version of this simulation signed inside {@code body(...)}, which Gatling evaluates on its Netty
 * event-loop threads: RSA signing there serialises the whole injector, and the run measured 42 req/s
 * with no {@code 429}s at all - the service was never the constraint, the driver was. A load test
 * that saturates its own generator measures the generator. Pre-signing costs memory and a few
 * seconds of start-up and makes the request path pure HTTP.
 *
 * <pre>
 *   docker compose up -d --build
 *   ./scripts/loadtest.sh
 * </pre>
 */
public class IngestSimulation extends Simulation {

    private static final String BASE_URL = System.getProperty("loadtest.baseUrl", "http://localhost:8080");
    private static final int TARGET_RATE = Integer.getInteger("loadtest.rate", 500);
    private static final Duration DURATION = Duration.ofSeconds(Long.getLong("loadtest.duration", 300L));
    private static final Duration RAMP = Duration.ofSeconds(Long.getLong("loadtest.ramp", 30L));

    /** Distinct per run, so a re-run cannot collide with the rows the previous one left behind. */
    private static final String RUN_ID = Long.toHexString(System.nanoTime());

    private final List<byte[]> payloads = presign();
    private final AtomicInteger cursor = new AtomicInteger();

    private final Iterator<Map<String, Object>> feeder = new Iterator<>() {
        @Override
        public boolean hasNext() {
            return true;
        }

        @Override
        public Map<String, Object> next() {
            // Wraps if the run outlives the pool. Those requests become idempotent replays and
            // still return 202, so the run does not fail - but the pool is sized with margin so it
            // should not happen, and the report says how many were generated.
            int index = cursor.getAndIncrement() % payloads.size();
            return Map.of("payload", payloads.get(index));
        }
    };

    private final HttpProtocolBuilder protocol = http.baseUrl(BASE_URL)
            .contentTypeHeader("application/xml")
            .acceptHeader("application/problem+json")
            .shareConnections();

    private final ScenarioBuilder ingest = scenario("Ingest signed pain.001")
            .feed(feeder)
            .exec(http("POST /v1/payments/instructions")
                    .post("/v1/payments/instructions")
                    .body(ByteArrayBody("#{payload}"))
                    .check(status().is(202)));

    public IngestSimulation() {
        setUp(ingest.injectOpen(
                        // Ramp first: measuring a cold JIT and an empty connection pool as though
                        // they were steady state is how load tests produce numbers nobody can
                        // reproduce.
                        rampUsersPerSec(1).to(TARGET_RATE).during(RAMP),
                        constantUsersPerSec(TARGET_RATE).during(DURATION)))
                .protocols(protocol)
                .assertions(
                        // The targets from ARCHITECTURE.md 7. Asserted, so a regression fails the
                        // run rather than being noticed later in a chart.
                        global().responseTime().percentile(99).lt(200),
                        global().failedRequests().count().is(0L),
                        details("POST /v1/payments/instructions")
                                .requestsPerSec()
                                .gt((double) TARGET_RATE * 0.95));
    }

    /**
     * Signs the whole run's worth of documents up front, in parallel.
     *
     * <p>Sized from the injection profile with margin: the ramp averages half the target rate, then
     * the steady phase runs at it.
     */
    private static List<byte[]> presign() {
        int rampRequests = (int) (TARGET_RATE * RAMP.toSeconds() / 2);
        int steadyRequests = (int) (TARGET_RATE * DURATION.toSeconds());
        int poolSize = (int) ((rampRequests + steadyRequests) * 1.05) + 100;

        byte[] template = TestXml.fixture("fixtures/pain001/valid-two-payment-info.xml");
        String templateText = new String(template, StandardCharsets.UTF_8);

        long startedAt = System.nanoTime();
        List<byte[]> signed = IntStream.range(0, poolSize)
                .parallel()
                .mapToObj(index -> {
                    String msgId = "LOAD-%s-%08d".formatted(RUN_ID, index);
                    return Pain001Signer.sign(templateText
                            .replace("<MsgId>MSG-20260819-0001</MsgId>", "<MsgId>" + msgId + "</MsgId>")
                            .getBytes(StandardCharsets.UTF_8));
                })
                .toList();

        System.out.printf(
                "loadtest: pre-signed %,d unique documents (%,d KB) in %,d ms%n",
                signed.size(),
                signed.stream().mapToLong(payload -> payload.length).sum() / 1024,
                Duration.ofNanos(System.nanoTime() - startedAt).toMillis());

        return signed;
    }
}
