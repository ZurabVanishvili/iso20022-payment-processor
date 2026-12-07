# ISO 20022 Payment Processor

[![CI](https://github.com/ZurabVanishvili/iso20022-payment-processor/actions/workflows/verify.yml/badge.svg)](https://github.com/ZurabVanishvili/iso20022-payment-processor/actions/workflows/verify.yml)

## Summary

**Problem.** A client submits a digitally signed ISO 20022 `pain.001` payment initiation over HTTP.
The service has to reject anything malformed or unauthenticated, store each instruction **exactly
once** however many times the client retries (including retries that arrive at the same moment), and
then emit one `pacs.008` event per payment batch to Kafka. A database commit and a broker publish
cannot be made atomic, and the broker or the process can fail between them.

**Solution.** A Spring Boot service with one hardened XML parse feeding XSD validation, XMLDSig
verification and PKIX trust; an idempotent insert keyed on `GrpHdr/MsgId` plus a SHA-256 of the raw
bytes; and a **transactional outbox**: the instruction and its outbox rows commit in one PostgreSQL
transaction, and a relay publishes them to Kafka with `SELECT … FOR UPDATE SKIP LOCKED`, retry with
backoff, and a dead-letter table for records that can never be sent.

**Result.** Every failure mode below has a Testcontainers test against real PostgreSQL and real Kafka.
Writing those tests found one real defect — a broker outage longer than the retry budget dead-lettered
healthy payments — which is fixed. `./mvnw -B verify` runs 170 tests at 89.5 % line
coverage ([how these numbers were obtained](#results)).

## Architecture

![Architecture: REST API, XSD validation, signature and trust, idempotent store, PostgreSQL outbox, relay, Kafka](docs/architecture.png)

Source: [`docs/architecture.mmd`](docs/architecture.mmd), rendered by `scripts/render-cover.sh`.

Three transaction boundaries carry the design: **ingest** writes the instruction, its status history
and one outbox row per `PmtInf`, and never publishes; the **relay** claims outbox rows, publishes, and
marks them `SENT`; the **sweeper** moves an instruction to `PUBLISHED`, `PARTIALLY_DEAD_LETTERED` or
`DEAD_LETTERED` from committed counts only. No code path expects a database commit and a broker
publish to succeed or fail together. Detail: [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md);
security: [`docs/THREAT_MODEL.md`](docs/THREAT_MODEL.md); audit of this codebase:
[`docs/audit.md`](docs/audit.md).

## Quick start

You need Docker and `curl`. The stack is the application, PostgreSQL 16, Kafka 4.0 (KRaft) and Jaeger;
`--wait` returns once every container reports healthy. The application waits for a healthy
PostgreSQL but deliberately not for Kafka: a broker that is down delays publication, never ingest
([ADR 0001](docs/adr/0001-transactional-outbox-for-publish-atomicity.md)).

```bash
docker compose up -d --build --wait
```

> Ports default to 8080 (app), 5432 (PostgreSQL) and 29092 (Kafka). If one is taken, set `APP_PORT`,
> `DB_PORT` or `KAFKA_PORT` first, for example `export APP_PORT=18080 DB_PORT=55432`.

Then run the demo. It posts five synthetic messages from [`demo/messages/`](demo/messages) and prints
the status and a summary of each answer, then shows the valid instruction reaching `PUBLISHED`:

```bash
./demo/send.sh
```

| Message | Expected answer |
|---|---|
| `01-valid.xml` — signed, schema-valid | `202 Accepted`, `Location: /v1/payments/instructions/DEMO-SEND-0001` |
| `02-duplicate.xml` — the same bytes again | `202` with the same `Location`; nothing new is written or published |
| `03-conflict-same-msgid.xml` — same `MsgId`, different amount | `409 duplicate-message-id-payload-mismatch`, both digests returned |
| `04-invalid-xsd.xml` — a mandatory element missing, a code outside its enumeration | `400 xsd-validation-failed`, one entry per violation with its XPath |
| `05-tampered-signature.xml` — amount changed after signing | `401 signature-invalid` |

The same calls with `curl`, using the committed README example:

```bash
curl -i -X POST http://localhost:8080/v1/payments/instructions -H 'Content-Type: application/xml' --data-binary @src/test/resources/fixtures/pain001/signed-example.xml
curl -s http://localhost:8080/v1/payments/instructions/DEMO-0001
```

`202` means **committed, not published**: the relay publishes within its next poll and the status
endpoint then shows `PUBLISHED` with its transition history. The status response carries no payload,
account identifier or party name. OpenAPI is at `/swagger-ui.html`, dead letters at `/v1/dlq`, metrics
at `/actuator/prometheus`, traces in Jaeger at <http://localhost:16686>.

All sample data is synthetic: test-convention BICs (location code `00`), IBANs with check digits `00`
(which no real IBAN can carry) and invented party names. Regenerate the signed samples with
`scripts/sign-examples.sh`; never edit a signed file by hand.

> **The demo stack trusts a private key committed to this repository** (`src/test/resources/pki`, all
> labelled TEST-ONLY), so anyone can sign a document it accepts. A real deployment mounts its own trust
> bundle; the service refuses to start without one. Copy `.env.example` to `.env` to change settings.

When you are done:

```bash
docker compose down -v
```

### API errors

Every error is an RFC 7807 / RFC 9457 problem document (`application/problem+json`) with a stable
`type`. Nothing from an exception's class, cause or stack reaches the wire.

| Status | `type` (suffix of `urn:iso20022-processor:problem:`) | Means |
|---|---|---|
| 400 | `malformed-xml` | Not well-formed, or contains a DTD or external entity |
| 400 | `xsd-validation-failed` | Not valid `pain.001.001.09`; lists every violation with its XPath |
| 400 | `invalid-request` | A path or query parameter failed Bean Validation |
| 401 | `signature-missing` | No `ds:Signature` at the one place it is read from |
| 401 | `signature-invalid` | The bytes do not match the signature |
| 401 | `certificate-untrusted` | The signature is valid, the issuer is not trusted |
| 401 | `certificate-expired` | Chains correctly but is outside its validity window |
| 404 | `instruction-not-found` | No instruction with that `MsgId` |
| 409 | `duplicate-message-id-payload-mismatch` | Same `MsgId`, different bytes; both digests returned |
| 413 | `payload-too-large` | Over the 1 MiB cap, refused before the body is read |
| 422 | `unmappable-instruction` | Schema-valid but cannot become a `pacs.008` (ADR 0007) |
| 429 | `ingest-overloaded` | Admission control shed the request; `Retry-After` included |
| 500 | `internal-error` | A defect in this service; `X-Correlation-Id` links it to the log line |
| 503 | `storage-unavailable` | The database is unreachable; nothing was committed, retrying is safe |

## How it is tested

`./mvnw -B verify` is the gate, locally and in CI: unit tests, then integration tests against **real
PostgreSQL 16 and real Kafka 4.0 via Testcontainers** (never H2 or an in-memory broker, because the
design depends on `ON CONFLICT`, `SKIP LOCKED`, `jsonb` and real producer behaviour), then Spotless,
Checkstyle, SpotBugs and a JaCoCo gate that fails below 80 % line coverage. HTTP-level scenario tests
use REST Assured and AssertJ.

```bash
./mvnw -B verify && ./scripts/test-summary.sh
```

### Failure modes and how they are handled

| Failure mode | What happens | Guarantee | Test that proves it |
|---|---|---|---|
| Client retries the same instruction | `INSERT … ON CONFLICT (msg_id) DO NOTHING` affects no row; digests match; `202` with the original `Location` | One instruction, its outbox rows and its events, however many retries | [`IdempotentPersistenceTest`](src/test/java/dev/payments/iso20022/instruction/IdempotentPersistenceTest.java) |
| Concurrent duplicates (16 identical requests released by one latch) | One insert wins; the other 15 wait on the row, then replay with `202` | Exactly one stored row, one outbox row and one Kafka record per `PmtInf` | [`ConcurrentDuplicateSubmissionTest`](src/test/java/dev/payments/iso20022/scenario/ConcurrentDuplicateSubmissionTest.java) |
| Same `MsgId` reused for different bytes, also concurrently | `409` problem document carrying both SHA-256 digests | The first payload is never overwritten | [`ConcurrentDuplicateSubmissionTest`](src/test/java/dev/payments/iso20022/scenario/ConcurrentDuplicateSubmissionTest.java), [`IdempotentPersistenceTest`](src/test/java/dev/payments/iso20022/instruction/IdempotentPersistenceTest.java) |
| Schema-invalid document | `400` `application/problem+json` with `type`, `title`, `status`, `detail` and every violation's XPath | Nothing stored, nothing published | [`InvalidXsdRejectedWithProblemDetailTest`](src/test/java/dev/payments/iso20022/scenario/InvalidXsdRejectedWithProblemDetailTest.java) |
| Tampered, missing or untrusted signature; XXE; oversized body | `401` / `400` / `413` before any database work | Nothing stored | [`SignatureVerificationTest`](src/test/java/dev/payments/iso20022/signature/SignatureVerificationTest.java), [`CertificateTrustTest`](src/test/java/dev/payments/iso20022/signature/CertificateTrustTest.java), [`PaymentInstructionIngestTest`](src/test/java/dev/payments/iso20022/ingest/PaymentInstructionIngestTest.java) |
| Broker down | Ingest keeps answering `202`; the relay records each failed attempt and backs off (capped at 60 s); a broker failure never dead-letters | No loss: every event is published once the broker is back (at-least-once) | [`BrokerOutageRecoveryTest`](src/test/java/dev/payments/iso20022/scenario/BrokerOutageRecoveryTest.java) |
| Crash after the ingest commit, before publish | Outbox rows stay `PENDING`; the restarted process publishes them | No loss and no duplicate | [`CrashBetweenCommitAndPublishTest`](src/test/java/dev/payments/iso20022/scenario/CrashBetweenCommitAndPublishTest.java) |
| Crash after the broker acknowledged, before the row is marked `SENT` | The mark rolls back; the next poll publishes the event again | **At-least-once**: a duplicate is possible, carrying the same `(msg_id, pmt_inf_id)` headers for the consumer to deduplicate on | [`CrashBetweenPublishAndMarkTest`](src/test/java/dev/payments/iso20022/outbox/CrashBetweenPublishAndMarkTest.java) |
| A record that can never be published (e.g. too large) | Retried with backoff, then moved to `payment_dead_letter`, visible at `GET /v1/dlq` | Never blocks the healthy rows behind it | [`DeadLetterTest`](src/test/java/dev/payments/iso20022/outbox/DeadLetterTest.java) |
| Two relay instances | `SKIP LOCKED` hides a claimed row from the other instance | Each row published once, no lock waits | [`OutboxConcurrencyTest`](src/test/java/dev/payments/iso20022/outbox/OutboxConcurrencyTest.java) |
| Database unavailable at ingest | `503 storage-unavailable` with `Retry-After` | No `202` for anything not committed | [`StorageUnavailableTest`](src/test/java/dev/payments/iso20022/api/StorageUnavailableTest.java) |
| Application container `SIGKILL`ed under load | Uncommitted requests never received `202` | No acknowledged instruction lost or half-written | [`DockerKillDurabilityIT`](src/test/java/dev/payments/iso20022/durability/DockerKillDurabilityIT.java) — opt-in, `./mvnw -B verify -Pdurability` |

The guarantee end to end is **at-least-once delivery with exactly-once storage**. Consumers must
deduplicate on `(msg_id, pmt_inf_id)`; both travel as Kafka headers. Events are not ordered across
relay instances. The full claim-to-test map is in [`docs/testing.md`](docs/testing.md).

## Results

Only numbers produced by a script in this repository and actually run are listed. Anything not
re-measured is marked as a placeholder rather than carried over.

| What | Result | How it was obtained |
|---|---|---|
| Tests in the default gate | 170 tests in 31 classes, 0 failures | `./mvnw -B clean verify`, then `./scripts/test-summary.sh` (sums `target/surefire-reports` and `target/failsafe-reports`) |
| Line coverage (generated JAXB code excluded) | 89.5 % (1066 of 1191 lines) | same run, JaCoCo `target/site/jacoco/jacoco.csv` via `./scripts/test-summary.sh` |
| Failure-mode scenarios | 4 of 4 pass; 1 defect found and fixed (broker outage dead-lettered events) | `src/test/java/.../scenario/`, see [`docs/audit.md`](docs/audit.md) |
| Demo against the compose stack | 5 of 5 requests answered as documented; the valid instruction reached `PUBLISHED` | `./demo/send.sh` |
| Cold start, `docker compose up` to healthy | 14 s to `UP` (budget 30 s), every declared healthcheck healthy; images pre-built, one run on a developer workstation that was also running other stacks | `./scripts/cold-start.sh` |

Load test (`scripts/loadtest.sh`, Gatling, signed payloads with distinct `MsgId`s). Publish lag is
`created_at` → `sent_at` per outbox row, the values behind the `payments.outbox.publish_lag` timer:

| Offered | Achieved | p50 | p95 | p99 | Errors | Publish-lag p99 |
|---|---|---|---|---|---|---|
| [PLACEHOLDER: run `LOAD_RATE=<rate> LOAD_DURATION=300 ./scripts/loadtest.sh` on a host with dedicated cores and record the rate] | [PLACEHOLDER: achieved req/s from the Gatling summary] | [PLACEHOLDER] | [PLACEHOLDER] | [PLACEHOLDER] | [PLACEHOLDER: non-2xx count, `429`s separately] | [PLACEHOLDER: `percentile_disc(0.99)` query in `docs/performance.md`] |

Earlier load-test figures were removed in this pass because they were not re-run; an open overload
defect (T033 in [`TASKS.md`](TASKS.md)) must be resolved before graceful degradation is claimed again.
Method: [`docs/performance.md`](docs/performance.md).

## Design decisions and trade-offs

Each has an ADR with context, consequences and the rejected alternatives — index in
[`docs/adr/README.md`](docs/adr/README.md).

- **Transactional outbox, not 2PC or an after-commit listener** ([ADR 0001](docs/adr/0001-transactional-outbox-for-publish-atomicity.md)). The cost is stated: delivery is at-least-once and consumers must be idempotent.
- **`MsgId` plus a payload digest as the idempotency key** ([ADR 0002](docs/adr/0002-msgid-and-payload-digest-as-idempotency-key.md)). `MsgId` alone cannot tell a retry (`202`) from a reused reference (`409`).
- **The relay holds its claim transaction across the Kafka publish** ([ADR 0008](docs/adr/0008-claim-transaction-held-across-the-kafka-publish.md)). Simple and crash-safe; bounded by a batch budget, a publish timeout and a producer `max.block.ms` that start-up checks assert.
- **Broker failures are retried indefinitely; only record failures dead-letter.** A dead broker is not a poison message ([audit, D1](docs/audit.md#d1--a-broker-outage-dead-letters-healthy-events-defect)).
- **Signature validity and certificate trust are two checks with two error codes** ([ADR 0004](docs/adr/0004-pkix-trust-anchors-from-a-mounted-pem-truststore.md)); one hardened parse feeds validation, verification and binding ([ADR 0005](docs/adr/0005-single-hardened-parse-for-validate-verify-bind.md)).
- **Kafka over ActiveMQ Artemis** ([ADR 0003](docs/adr/0003-kafka-over-activemq-artemis.md)), **signature in `SplmtryData` rather than a BAH** ([ADR 0006](docs/adr/0006-signature-carried-in-supplementarydata-not-the-bah.md)), **synthesised bank-side `pacs.008` fields** ([ADR 0007](docs/adr/0007-synthesised-bank-side-fields-in-the-pacs008-mapping.md)), **JPA kept only for its transaction manager** ([ADR 0009](docs/adr/0009-keeping-jpa-for-the-transaction-manager-with-no-entities.md)).

Known limitations: a reference implementation, not a banking product — one message pair
(`pain.001.001.09` in, `pacs.008.001.09` out), no network connectivity, settlement or FX; no
certificate revocation checking; unauthenticated read endpoints; dead letters are observable but not
re-drivable; `raw_payload` is stored without encryption at rest; the shipped XSDs come from public
mirrors whose provenance is recorded in [`src/main/resources/xsd/NOTICE.md`](src/main/resources/xsd/NOTICE.md).

## Tech stack

Java 21 (virtual threads) · Spring Boot 3.5 (Web MVC, JDBC via `JdbcTemplate`, Actuator, Validation) ·
PostgreSQL 16 with Flyway · Apache Kafka 4.0 (KRaft) with Spring Kafka · JAXB bindings generated from
the ISO 20022 XSDs · JDK XMLDSig and PKIX · Micrometer, Prometheus, OpenTelemetry and Jaeger ·
springdoc-openapi · JUnit 5, AssertJ, REST Assured, Testcontainers, Awaitility, Gatling · Spotless,
Checkstyle, SpotBugs, JaCoCo · Docker Compose · GitHub Actions.
