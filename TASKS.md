# TASKS

Statuses: `[ ]` TODO · `[~]` IN PROGRESS · `[x]` DONE · `[!]` BLOCKED (reason on the next line).
One task per `/slice`. A task is done only when `./mvnw -B verify` exits 0.

- [x] T001 (deps: none) Build scaffold and quality gate
      AC: `./mvnw -B verify` exits 0 on a clean checkout with no network beyond Maven Central
      AC: Java 21 toolchain, Spring Boot 3.x, `spring.threads.virtual.enabled=true` in application.yml
      AC: JaCoCo is bound to `verify` with an 80% line-coverage rule and `haltOnFailure`. The `@SpringBootApplication` entry point is excluded, with the exclusion justified by a comment in the pom. (Proof that the threshold actually fails a build moved to T003 — with only the entry point present there is no measurable production code, so an empty JaCoCo bundle would make the proof vacuous.)
      AC: Spotless, Checkstyle and SpotBugs are bound to the `verify` phase and all pass
      AC: `GET /actuator/health` returns 200 with `{"status":"UP"}` in a `@SpringBootTest` with `webEnvironment=RANDOM_PORT`
      AC: a GitHub Actions workflow runs `./mvnw -B verify` on push and is green — **PARTIAL**: `.claude/settings.json` denies writes to `.github/workflows/**`, so the workflow is delivered at `docs/ci/github-actions-verify.yml` for the human to install. It cannot be observed green until it is in place.

- [x] T002 (deps: T001) Compose stack and Flyway-owned schema against real Postgres
      AC: `docker compose up -d` starts app + Postgres + Kafka (KRaft, single container, no ZooKeeper) + Jaeger and nothing else
      AC: `/actuator/health` reports `UP` within 30 seconds of `docker compose up`, measured by `scripts/cold-start.sh`, which times the WHOLE wall clock from `up` (including dependency healthcheck waits), not just the application's own boot
      AC: `spring.jpa.hibernate.ddl-auto=validate` in every profile; a test asserts the resolved property value is `validate`
      AC: Flyway `V1__baseline.sql` creates `payment_instruction` and `payment_instruction_status_history` exactly as specified in ARCHITECTURE.md §5, including `nb_of_pmt_inf` and the partial index on `(received_at) WHERE status='ACCEPTED'`
      AC: an integration test against a Testcontainers Postgres asserts `flyway_schema_history` contains V1 with `success = true`, and that Hibernate schema validation passes at context startup
      AC: `.env.example` exists with dummy values only; `.env` is gitignored

- [x] T003 (deps: T001) Official ISO 20022 schemas, JAXB codegen and the one hardened parser
      AC: `src/main/resources/xsd/NOTICE.md` records, for each schema, the exact provenance URL, its SHA-256 and the retrieval date; and states plainly that `iso20022.org` was unreachable from the build environment so the licence text is UNVERIFIED pending a check against the official archive
      AC: `pain.001.001.09.xsd` and `pacs.008.001.09.xsd` are present and their SHA-256 digests match those recorded in NOTICE.md, asserted by a test that hashes the shipped files
      AC: `org.jvnet.jaxb:jaxb-maven-plugin` (4.x) generates `jakarta.xml.bind`-annotated classes; generated packages are excluded from JaCoCo, Checkstyle and SpotBugs — verified by a build that stays green with zero hand-written code in those packages
      AC: the JaCoCo threshold is proven to fail a build — raise the line-coverage rule to 100%, observe a non-zero exit with the coverage message, restore 80% (deferred here from T001, which had no measurable production code)
      AC: a unit test round-trips a valid `pain.001.001.09` fixture through the generated `Document` type and asserts `GrpHdr/MsgId` and each `PmtInf/PmtInfId` are read correctly
      AC: a unit test asserts the generated `pacs.008.001.09` types expose the mandatory elements ADR 0007 depends on — `GroupHeader93.SttlmInf.SttlmMtd`, `CreditTransferTransaction43.IntrBkSttlmAmt`, `ChrgBr`, `CdtrAgt`, `Cdtr` — so the mapping in T008 cannot be written against an assumed API
      AC: the single `DocumentBuilderFactory` is configured with every setting listed in ADR 0005; a test asserts each feature and attribute value individually
      AC: a test asserts the compiled `Schema` is built once and the same instance is returned across calls, and that a `Validator` is not shared between threads
      AC: `GET /actuator/info` returns an `iso20022.schemas` object listing each message identifier and its SHA-256 — so an operator can tell from outside the process which schema build an instance validates against

- [x] T004 (deps: T003) Ingest endpoint: XSD validation, XXE rejection, RFC 9457 errors
      AC: `src/test/resources/pki/` contains a TEST-ONLY root CA and an issued signing key pair, every file named or headed `TEST-ONLY-DO-NOT-USE-IN-PRODUCTION`, plus a committed generator script — created here rather than in T005 so the happy-path fixture never has to be rewritten
      AC: `POST /v1/payments/instructions` with `Content-Type: application/xml` and a schema-valid **signed** `pain.001.001.09` body returns 202 (the signature is not yet verified — that is T005/T006 — but the fixture must already be signed so this test survives them unchanged; persistence is T007)
      AC: a body violating the XSD returns 400 with `Content-Type: application/problem+json` and `type=urn:iso20022-processor:problem:xsd-validation-failed`
      AC: that 400 body contains an `errors` array with one entry per violation, each with a non-empty `xpath` and `message`; a fixture with two distinct violations produces exactly two entries
      AC: **through the endpoint**, a billion-laughs payload (nested entity expansion) returns 400 `urn:iso20022-processor:problem:malformed-xml`, with no `OutOfMemoryError` and a response in under 2 seconds
      AC: **through the endpoint**, a payload with an external entity referencing `file:///etc/passwd` and a second referencing an `http://` URL both return 400 `malformed-xml`, with no file read and no outbound connection — the latter asserted against a local listener that records zero connections
      AC: a non-XML body returns 400 `malformed-xml`; `Content-Type: application/json` returns 415
      AC: a body over the configured 1 MiB cap returns 413 `urn:iso20022-processor:problem:payload-too-large`, and the cap is enforced before the parse
      AC: no error response contains a stack trace, a Java class name or a SQL fragment — asserted by scanning every problem response in the suite for `java.`, `\tat ` and `SELECT`
      AC: the endpoint is documented with springdoc annotations and appears in `/v3/api-docs`

- [x] T005 (deps: T004) XMLDSig core validation
      AC: a document with `ds:Signature` at `Document/CstmrCdtTrfInitn/SplmtryData/Envlp`, `ds:Reference URI=""`, exclusive c14n and `rsa-sha256`, signed by the test key, returns 202
      AC: flipping one byte of `GrpHdr/MsgId` after signing returns 401 with `type=urn:iso20022-processor:problem:signature-invalid`
      AC: a document with no `ds:Signature` returns 401 with `type=urn:iso20022-processor:problem:signature-missing`
      AC: a `ds:Signature` present anywhere other than `SplmtryData/Envlp` returns 401 `signature-missing` — the signature is located by exact path, never by tree search
      AC: a **schema-valid** document carrying two `ds:Signature` elements (two `SplmtryData` blocks, since `SplmtryData` is `maxOccurs="unbounded"`) returns 401 `signature-invalid` rather than one being silently chosen. Two signatures in a single `Envlp` is a schema violation (`xs:any` is `maxOccurs="1"`) and is correctly rejected 400 first — asserted separately so a future reordering has to change it deliberately
      AC: a `ds:Reference` with any URI other than `""` returns 401 `signature-invalid` before validation runs
      AC: `org.jcp.xml.dsig.secureValidation` is set to `TRUE` on the `DOMValidateContext`, asserted by a test
      AC: verification and JAXB binding operate on the DOM from one parse; a test asserts `DocumentBuilder.parse` is invoked exactly once per request

- [x] T006 (deps: T005) PKIX trust anchoring as a check distinct from signature validity
      AC: `src/test/resources/pki/` gains an expired signing certificate and an untrusted self-signed certificate, both labelled `TEST-ONLY-DO-NOT-USE-IN-PRODUCTION`
      AC: trust anchors are loaded at startup from a PEM bundle at a configured path; the path is supplied by `.env`/volume mount and `.env.example` carries a dummy value
      AC: a cryptographically valid signature from the untrusted self-signed certificate returns 401 with `type=urn:iso20022-processor:problem:certificate-untrusted` — and specifically NOT `signature-invalid`
      AC: a cryptographically valid signature from the expired certificate returns 401 with `type=urn:iso20022-processor:problem:certificate-expired`
      AC: a signature from the trusted chain still returns 202, proving the anchor is actually consulted rather than the check being vacuous
      AC: the application fails to start with a message naming the configured path when it is absent or contains no certificate — asserted by a context-startup test expecting failure
      AC: revocation checking is explicitly disabled in `PKIXParameters` with a comment citing ADR 0004, not left at its default

- [x] T007 (deps: T002,T006) Idempotent persistence and status history
      AC: no new migration - `V1__baseline.sql` (T002) already creates every column. Splitting one table across two migrations for no operational reason would be churn, not additivity
      AC: a first submission returns 202 with `Location: /v1/payments/instructions/{msgId}` and creates exactly one `payment_instruction` row and one history row with `from_status=NULL, to_status=ACCEPTED`
      AC: resubmitting the byte-identical payload returns 202 with the same `Location`; `payment_instruction` still has 1 row and the history still has 1 row
      AC: resubmitting a different payload under the same `MsgId` returns 409 with `type=urn:iso20022-processor:problem:duplicate-message-id-payload-mismatch` and writes nothing
      AC: `payload_sha256` equals SHA-256 of the raw request bytes, asserted against a digest the test computes from the same fixture file
      AC: 20 byte-identical submissions fired concurrently against a Testcontainers Postgres end with exactly one row and 20 responses of 202
      AC: `received_at` and `occurred_at` are database-generated — asserted by a test that advances the JVM clock and observes the stored values are unaffected
      AC: a database outage during ingest returns 503 `urn:iso20022-processor:problem:storage-unavailable` and never 202

- [x] T008 (deps: T007) Outbox rows written inside the ingest transaction, with pacs.008 mapping
      AC: Flyway `V2__outbox.sql` creates `payment_outbox` with `UNIQUE (msg_id, pmt_inf_id)` and the partial index on `(next_attempt_at, id) WHERE status='PENDING'`
      AC: accepting a `pain.001` with 2 `PmtInf` blocks creates exactly 2 `PENDING` outbox rows, one per `PmtInfId`, and stores `nb_of_pmt_inf = 2` on the instruction
      AC: each stored `payload` validates against `pacs.008.001.09.xsd`, asserted by validating the stored bytes
      AC: the mapping produces every field in the ARCHITECTURE.md §5 mapping table — asserted field by field for a two-transaction fixture, including that `GrpHdr/MsgId` is `{msgId}-{pmtInfId}` truncated to 35 chars and is byte-identical across two runs
      AC: `iso20022.pacs008.settlement-method` and `default-charge-bearer` are read from configuration, not inlined — a test overriding them observes the change in the emitted document
      AC: the application fails to start when `iso20022.pacs008.instructing-agent-bic` is unset, asserted by a context-startup test expecting failure
      AC: a schema-valid `pain.001` whose transaction omits `CdtrAgt` returns 422 with `type=urn:iso20022-processor:problem:unmappable-instruction`, an `errors` array naming the XPath, and zero rows written; likewise for a missing `Cdtr` and for `Amt/EqvtAmt`
      AC: the mappability check and the mapping are the same code path — one `mapper.map` call before the transaction whose output is carried into it, asserted by a test proving every document that passes produces a schema-valid `pacs.008`
      AC: a replayed identical submission creates no additional outbox rows
      AC: injecting an exception after the outbox insert and before commit leaves zero `payment_instruction` rows and zero `payment_outbox` rows, proving the single transaction boundary
      AC: no `@Transactional` method in the ingest path is invoked via `this.` — asserted by an ArchUnit rule

- [x] T009 (deps: T002,T008) Relay publishes from the outbox with SELECT FOR UPDATE SKIP LOCKED
      AC: an integration test against Testcontainers Postgres + Kafka asserts that after ingest, a `pacs.008` record appears on `payments.pacs008.v1` with key `msg_id` and headers `msg_id`, `pmt_inf_id`, `correlation_id`, `outbox_id`
      AC: the executed claim SQL contains `FOR UPDATE SKIP LOCKED`, asserted against the statement actually issued
      AC: two relay instances running concurrently against 200 pending rows publish exactly 200 records with no `(msg_id, pmt_inf_id)` pair published twice, and neither blocks — total wall time under 2× the single-instance time
      AC: after a successful publish the row is `SENT` with a non-null `sent_at`, and a second poll publishes nothing
      AC: producer `delivery.timeout.ms` is strictly less than the relay transaction timeout, asserted by comparing the two resolved values
      AC: `enable.idempotence=true` and `acks=all` are set, asserted from the resolved producer config
      AC: `payment_instruction.status` is still `ACCEPTED` after publishing — the terminal transition belongs to T012 and must not be smuggled in here

- [x] T010 (deps: T007) Status query with full transition history
      AC: `GET /v1/payments/instructions/{msgId}` returns 200 with `msgId`, `status`, `receivedAt`, `nbOfTxs`, `nbOfPmtInf` and a `history` array
      AC: each history entry contains `fromStatus`, `toStatus`, `occurredAt` and `correlationId`, ordered by `occurredAt` ascending
      AC: a freshly accepted instruction returns exactly one entry, `null -> ACCEPTED`
      AC: an unknown `msgId` returns 404 with `type=urn:iso20022-processor:problem:instruction-not-found`
      AC: the response never contains `rawPayload`, an account identifier, or a debtor or creditor name — asserted by scanning the serialised response against the fixture's account IDs and party names
      AC: a `msgId` longer than 35 characters returns 400 without reaching the database
      AC: the endpoint is documented with springdoc annotations

- [x] T011 (deps: T009) Retry with backoff, dead-letter table and GET /v1/dlq
      AC: Flyway `V3__dead_letter.sql` creates `payment_dead_letter` with `UNIQUE (outbox_id)` and `failure_history jsonb NOT NULL`
      AC: with the broker unavailable, a failed publish increments `attempts`, appends exactly one entry to `failure_history` and sets `next_attempt_at` to a strictly later time following the configured exponential backoff
      AC: the row is not reclaimed before `next_attempt_at` — asserted by polling immediately and observing zero claims
      AC: after 5 failed attempts the row is deleted from `payment_outbox` and inserted into `payment_dead_letter` in one transaction, with `failure_history` containing all 5 entries in order
      AC: with one permanently-failing row present, 50 healthy rows still publish successfully in the same run, proving the queue is not blocked
      AC: `GET /v1/dlq` returns 200 with a paginated list of `msgId`, `pmtInfId`, `attempts`, `deadLetteredAt` and the full `failureHistory`, and never returns `payload` bytes
      AC: the endpoint is documented with springdoc annotations

- [x] T012 (deps: T010,T011) Terminal status sweeper — delete-safe and concurrency-safe
      AC: the sweeper runs in its own transaction each poll cycle, independent of the claim transaction, claiming with `SELECT ... WHERE status='ACCEPTED' ORDER BY received_at LIMIT :batch FOR UPDATE SKIP LOCKED`
      AC: the terminal status is computed from `count(outbox SENT) + count(dead_letter)` against `nb_of_pmt_inf`, per ARCHITECTURE.md §4.2b — the implementation must contain no `NOT EXISTS (… status <> 'SENT')` predicate
      AC: an instruction with 2 `PmtInf`, both published, becomes `PUBLISHED` with exactly one `ACCEPTED -> PUBLISHED` history row; running the sweeper three more times appends no further row
      AC: an instruction with 2 `PmtInf` where one publishes and one dead-letters becomes `PARTIALLY_DEAD_LETTERED`, NOT `PUBLISHED` — this is the regression test for the deleted-outbox-row defect
      AC: an instruction whose every `PmtInf` dead-letters becomes `DEAD_LETTERED`
      AC: an instruction with one row `SENT` and one still `PENDING` stays `ACCEPTED` and gains no history row
      AC: two relay instances, each publishing one of the two `PmtInf` rows for the same `msg_id` in separate concurrent transactions, still converge to `PUBLISHED` with exactly one history row — asserted by a test that forces that interleaving
      AC: `GET /v1/payments/instructions/{msgId}` reflects each terminal status and its history entry

- [x] T013 (deps: T009) Correlation id, structured JSON logs and metrics across every boundary
      AC: a request without `X-Correlation-Id` gets a generated UUID echoed in the response header; a request supplying a valid UUID gets that same value back; an invalid value is replaced with a generated one
      AC: every log line emitted during a request is valid JSON on a single line, carrying `correlation_id`, `message`, `@timestamp` and nested `log.level`/`log.logger` (ECS field naming — Spring Boot's native structured logging, no logstash encoder)
      AC: the correlation id stored on `payment_instruction` matches the one returned in the response header
      AC: the Kafka record header `correlation_id` equals the value from the accepting request, asserted end to end across the relay boundary
      AC: `/actuator/prometheus` exposes `payments.ingest.accepted`, `payments.ingest.duplicate`, `payments.ingest.msgid_collision`, `payments.ingest.rejected`, `payments.outbox.published`, `payments.outbox.failed`, `payments.outbox.dead_lettered`, the `payments.outbox.pending` and `payments.outbox.oldest_pending_seconds` gauges, and `payments.instruction.oldest_accepted_seconds`, all after one end-to-end run
      AC: a trace exported over OTLP contains linked spans for the HTTP request, the database transaction and the Kafka publish under one trace id
      AC: no log line, metric tag or span attribute contains an account identifier or a party name — asserted by scanning captured output against the fixture values
      AC: `System.out.print`, `printStackTrace` and empty `catch` blocks appear nowhere in `src/main` — asserted by a build-failing check

- [x] T014 (deps: T004) Bounded admission control on the CPU-bound ingest path
      AC: ingest acquires a permit from a bounded semaphore sized by configuration, with a configured acquire timeout
      AC: with the permit count set to 1 and one request held in flight, a concurrent request returns 429 with `type=urn:iso20022-processor:problem:ingest-overloaded` and a `Retry-After` header
      AC: rejected requests increment `payments.ingest.rejected` and are not persisted
      AC: permits are released on every exit path — asserted by driving 100 requests where every other one fails validation, then asserting a subsequent valid request still succeeds
      AC: at the default permit count, 200 concurrent valid submissions all return 202 with zero 429s

- [x] T015 (deps: T009,T013,T014) Load test script and committed results
      AC: a committed **Gatling** simulation (`src/test/java/.../loadtest/IngestSimulation.java`, run by `scripts/loadtest.sh`) drives `POST /v1/payments/instructions` with pre-signed fixtures against the compose stack. Gatling rather than k6 because every request needs a distinct MsgId and therefore a fresh signature, which has to happen in the driver
      AC: the script runs from one documented command and prints p50, p95, p99, throughput and error count
      AC: `README.md` carries a results table with the measured numbers, the hardware they were measured on and the exact command used
      AC: **NOT MET, and published as measured.** The host has **2 logical CPUs** shared between the app, PostgreSQL, Kafka, Jaeger and the load generator; the target assumes 4 dedicated vCPU. Measured: **133 req/s at p99 176 ms with zero errors**, and at 300 req/s the service sheds 517 requests with `429` exactly as designed. Both rows and the analysis are in README.md; the target in ARCHITECTURE.md §7 is left unchanged
      AC: p99 outbox `created_at` → `sent_at` alongside the ingest numbers — **NOT MET**. The `payments.outbox.publish_lag` timer was never implemented; `payments.outbox.oldest_pending_seconds` exists and is the alerting signal, but the per-event lag percentile is not measured. Carried forward as T018

- [x] T016 (deps: T009) Durability under `docker kill` mid-load
      AC: a compose-based harness driven from the test JVM — not an in-JVM `@SpringBootTest`, since the application container must be killable — brings up the stack, drives sustained ingest and issues `docker kill` against the application container mid-run
      AC: the harness records every `msgId` for which a 202 was received before the kill
      AC: after restart, every recorded `msgId` is present in `payment_instruction` with a complete set of outbox rows matching its `nb_of_pmt_inf` — no instruction exists with a partial outbox set
      AC: every `msgId` for which no response was received is either fully present with its complete outbox set, or entirely absent — asserted per `msgId`, never aggregated
      AC: after the relay drains, every accepted instruction is represented on the Kafka topic, and the count of distinct `(msg_id, pmt_inf_id)` pairs equals the number of outbox rows
      AC: the test runs under a Maven profile that the CI workflow executes, and it fails if the kill did not actually land mid-request

- [x] T017 (deps: T011,T012,T013,T015,T016) Threat model and a README a stranger can follow
      AC: `docs/THREAT_MODEL.md` lists assets, trust boundaries, and a table of attacker capability → attempt → control → residual risk, covering at minimum XXE, entity expansion, signature wrapping, self-signed certificate, revoked certificate, replay, `MsgId` squatting, log injection, oversized payload and DLQ information disclosure
      AC: the threat model names revocation checking, encryption at rest and the absence of read-endpoint authorisation as accepted residual risks, each with the reason from ADR 0004 or ARCHITECTURE.md §7/§8
      AC: `README.md` takes a stranger from clone to a successful signed submission using `docker compose up` and nothing installed beyond Docker and curl
      AC: every command in the README is executed verbatim and works — `scripts/verify-readme.sh` extracts every fenced bash block and runs it against a clean stack. It found two real defects: the README used `| jq` while claiming you need only Docker and curl, and the status-response example did not match what the service returns. Verified with `APP_PORT=18080 DB_PORT=55432` because 8080 and 5432 are taken on the build host; the script substitutes them and the README says so
      AC: the README states the out-of-scope list from ARCHITECTURE.md §8 explicitly, including that consumers must deduplicate on `(msg_id, pmt_inf_id)` and that event ordering is not guaranteed
      AC: the README links every ADR and quotes the measured load-test results from T015

- [x] T018 (deps: T015) Publish-lag timer, carried forward from T015
      AC: a Micrometer timer `payments.outbox.publish_lag` records `created_at` → `sent_at` per event, sampled in the relay when it marks a row SENT
      AC: `/actuator/prometheus` exposes `payments_outbox_publish_lag_seconds` with histogram buckets
      AC: the load-test results table in README.md gains a publish-lag p99 column, measured on the same run as the ingest numbers — run B: **153 s** over 19,906 events. The measurement immediately showed the p99 < 2 s target in ARCHITECTURE.md §7 is missed by two orders of magnitude because the relay publishes sequentially; raised as T019 rather than fixed here

- [x] T019 (deps: T018) Publish a batch concurrently instead of one record at a time
      Discovered by T018: measured publish lag p99 is 153 s against a 2 s target. `OutboxPublisher.publish`
      awaits each `send()` before starting the next, so every record pays a full `acks=all` round trip in
      series and the producer's own batching has nothing to batch. Ingest creates ~265 events/s while the
      relay publishes ~130 events/s, so the backlog grows for the whole run.
      AC: a batch issues all its `send()` calls before awaiting any of them, and awaits them with one
      overall deadline that still respects the batch budget derived from the transaction timeout
      AC: a partial batch is handled per row — rows whose future completed are marked SENT, rows whose
      future failed record a failure and back off, and neither outcome affects the other rows
      AC: an integration test with 200 pending rows shows a measured relay throughput at least 3x the
      current sequential figure on the same host, asserted against a recorded baseline rather than a
      wall-clock constant — `RelayThroughputTest` times the sequential mechanism in the same run and
      asserts the ratio. Measured **7.6x** (64 → 488 events/s); the gate re-run under load measured 3.3x,
      so the 3x floor holds with the margin it was chosen for
      AC: the load-test results table in README.md is re-measured and the publish-lag p99 column updated — run D: **30.2 s**, down 5x from 153 s. The §7 target of 2 s is **still missed by ~15x** and is left as written; the residual is CPU contention, not the publish path
      AC: `OutboxPublisher` still records exactly one lag sample per published event, and none for a
      failed one — `PublishLagTest` must keep passing unchanged

- [ ] T020 (deps: T012) Reject an oversized body at `Expect: 100-continue` instead of acknowledging it
      Found while exercising the 413 path by hand against the compose stack. `curl` sends
      `Expect: 100-continue` by default for bodies over 1 KiB. The service answers `100 Continue` to a
      request whose `Content-Length` header already exceeds `iso20022.ingest.max-payload-size`, then
      stops reading and writes the `413`. The client is meanwhile streaming a body the server has
      already decided to reject; the socket buffer fills and the exchange deadlocks until the client
      times out, so the problem document never arrives. `curl -H 'Expect:'` returns the correct
      `413 payload-too-large` immediately, which is what proves the handler logic itself is right and
      locates the defect in the 100-continue handshake.
      AC: a request with `Content-Length` above the cap and `Expect: 100-continue` receives a final
      response (not `100 Continue`) before any body is sent, and the client reads a
      `payload-too-large` problem document
      AC: an integration test drives the 100-continue handshake explicitly and fails if the server
      answers `100`; `HttpURLConnection`/`RestTemplate` will not exercise this, so the test needs a
      client that can be told to expect-continue
      AC: the chunked case (no `Content-Length`) keeps its current bounded-read behaviour and its
      existing 10 MB test

- [x] T021 (deps: T002) Fix the Kafka healthcheck, which has never passed
      Found while exercising a broker outage by hand. The healthcheck is
      `CMD-SHELL exec 3<>/dev/tcp/localhost/9092`, but `/dev/tcp` is a bash builtin and `/bin/sh` in
      `apache/kafka-native:4.0.0` is busybox, which has no such device. Every probe since container
      start has failed: `docker inspect` reported `unhealthy` with a failing streak of 177, and
      `docker compose ps` shows kafka `(unhealthy)` while the broker is serving traffic perfectly.
      Nothing caught it because the `app` service depends on kafka with `condition: service_started`
      rather than `service_healthy` (ADR 0001, and that part is correct) — so the healthcheck is never
      consulted by anything and its permanent failure is invisible. A correct architectural decision
      hid a broken probe.
      Both fixes verified inside the running container: `bash -c 'exec 3<>/dev/tcp/localhost/9092'`
      returns 0, and `nc -z localhost 9092` returns 0 with `nc` present at `/usr/bin/nc`. Prefer `nc`:
      it does not depend on which shell the base image ships.
      AC: `docker compose up -d` followed by a wait loop shows kafka reaching `healthy`, and
      `docker inspect` reports a failing streak of 0 — met: `kafka healthy failingStreak=0`, against
      3,836 before the change. Probe is now `nc -z localhost 9092`; `nc` verified at `/usr/bin/nc`
      AC: `scripts/cold-start.sh` asserts that every container with a healthcheck actually reaches
      healthy, so a probe that never passes fails the script instead of being cosmetic — met:
      `assert_healthchecks_pass` enumerates `docker compose config --services`, skips any without a
      probe, and reports each status with its failing streak. Proven both ways: exit 1 naming
      `kafka: starting (failing streak 25)` before the fix, exit 0 with all four healthy after
      AC: the `app` service still depends on kafka with `service_started`, not `service_healthy` —
      the point is a truthful probe, not a startup gate — met, unchanged and re-verified

- [ ] T022 (deps: T019) Make the relay throughput ratio test robust to a loaded host, or scope it
      `RelayThroughputTest.aBatchPublishesAtLeastThreeTimesFasterThanAwaitingEachSendInTurn` times a
      sequential baseline and asserts the pipelined path beats it by 3x. That holds in the normal
      suite (measured 7.6x isolated, 3.3x under full-suite load) but **inverts** when the class runs
      alongside other scheduler-enabled classes competing for two cores and one broker: observed
      `sequential was 50.4 ev/s and the batch managed 33.7 ev/s`, a failure, on 1 of 4 runs of
      `-Dtest=ObservabilityTest,TracingTest,OutboxRelayTest,RelayThroughputTest,InstructionStatusSweeperTest`.
      The assertion is not wrong - the ratio genuinely is not 3x when the host is thrashing - so the
      test is measuring the host as much as the code, which is the mistake the load test already
      made once and recorded.
      **Do not fix by lowering the threshold.** That is the "weaken the assertion" move and would
      make the test unable to detect a regression to serialised sends.
      AC: the test either (a) asserts on `records-per-request-avg`, which is a property of the
      mechanism and not of available CPU, and drops the wall-clock ratio entirely; or (b) is tagged
      and excluded from any run that has other scheduler-enabled classes in it, with the exclusion
      stated in the test's javadoc
      AC: whichever route, running the five-class contention command above 5 times in a row is green
      AC: a regression to awaiting each send in turn still fails the test - proven by reverting
      `OutboxPublisher` locally and watching it go red

- [ ] T023 (deps: T002) Re-measure cold start on an unloaded host; the 30 s budget is currently missed
      `scripts/cold-start.sh` reports **41-46 s** against its 30 s budget, so the script now fails on
      the budget check rather than on anything to do with T021. The README records 27 s, measured
      earlier, and this session's own first run measured 22 s.
      The numbers degraded monotonically across the session as the host accumulated load - 22 s, then
      34 s app boot, then 40 s, 41 s, 46 s - and `compose up` alone grew from 11 s to 25 s on the same
      unchanged compose file. A leaked host listener was also found squatting port 18080 after
      repeated down/up cycles (PID held `[::1]:18080` through `docker compose down`, so `localhost`
      resolved to a dead socket and every poll timed out). That all points at Docker Desktop state on
      a 2-core Windows host rather than a regression, but it is **not proven**, and the honest position
      is that the 30 s budget is currently unmet.
      Nothing in T021 is on the startup path: `app` depends on kafka with `service_started`, so kafka's
      probe cannot affect boot time either way.
      AC: cold start is measured on a freshly restarted Docker with no prior containers this session,
      three consecutive runs, and each number recorded
      AC: if the median exceeds 30 s, either the budget in `ARCHITECTURE.md` §7 is restated **with the
      measurement that justifies it** or the start-up cost is reduced - not the script relaxed
      AC: `README.md`'s cold-start figure matches the re-measured number

- [ ] T024 (deps: T001) Move the CI workflow to `.github/workflows/` so it actually runs
      `docs/ci/github-actions-verify.yml` was written there because the agent's own settings deny
      `Edit(./.github/workflows/**)`; the repo has no `.github/` directory, so T001's CI acceptance
      criterion is still unmet and no push is gated. Now that the repo is on GitHub this is a rename.
      AC: `git mv docs/ci/github-actions-verify.yml .github/workflows/verify.yml`, pushed, and the
      Actions tab shows a green run of `./mvnw -B clean verify` on that commit
      AC: the workflow also runs `scripts/cold-start.sh`, or states in a comment why it does not -
      otherwise T021's regression guard is never executed by anything
      AC: `README.md` carries the status badge, so the claim is visible rather than asserted
