# Audit — ISO 20022 payment processor

Scope: a read of the code, tests, ADRs, `TASKS.md` and `PROGRESS.md` on `main` at `9280611`, before
any change on the `portfolio-polish` branch. The questions were the ones that decide whether a
payment pipeline can be trusted: what happens under concurrent duplicates, when the broker is down,
when the process dies between two steps, and whether transaction boundaries and indexes support the
claims the README makes. Line numbers refer to that commit.

## 1. Message types handled

| Direction | Message | Where |
|---|---|---|
| In (HTTP `POST /v1/payments/instructions`) | `pain.001.001.09` — customer credit transfer initiation, bare `Document`, enveloped XMLDSig in `CstmrCdtTrfInitn/SplmtryData/Envlp` (ADR 0006) | `ingest/PaymentInstructionController.java:53-69` |
| Out (Kafka topic `payments.pacs008.v1`) | `pacs.008.001.09` — FI-to-FI customer credit transfer, **one per `PmtInf` block**, key = `MsgId`, headers `msg_id`, `pmt_inf_id`, `event_type`, `correlation_id`, `outbox_id` | `outbox/Pacs008Mapper.java`, `outbox/OutboxPublisher.java:214-227` |
| Read | instruction status + transition history (`GET /v1/payments/instructions/{msgId}`), dead letters (`GET /v1/dlq`) | `instruction/PaymentInstructionStatusController.java`, `outbox/DeadLetterController.java` |

Both XSDs are compiled to JAXB bindings at build time (`pom.xml`, `jaxb-maven-plugin`). No other ISO
20022 message is parsed or produced.

## 2. Processing flow

1. **Admission control** — semaphore permit or `429` (`PaymentInstructionController.java:57`, `AdmissionControl`).
2. **Bounded read** — body streamed with a 1 MiB cap, `413` on overflow (`PaymentInstructionController.java:80-108`).
3. **Digest** — SHA-256 of the raw bytes, before parsing (`PaymentIngestService.java:87`).
4. **One hardened parse** → DOM (`PaymentIngestService.java:89`, `HardenedXmlParser`).
5. **XSD validation** of that DOM, all violations collected with XPaths → `400 xsd-validation-failed` (`PaymentIngestService.java:93`, `Pain001Validator`).
6. **XMLDSig verification** of the same DOM → `401 signature-*` (`PaymentIngestService.java:97`).
7. **PKIX trust** of the signer chain → `401 certificate-*` (`PaymentIngestService.java:101`).
8. **JAXB bind** of the same DOM, then **pacs.008 mapping** → `422 unmappable-instruction` (`PaymentIngestService.java:103-110`).
9. **One transaction** (`InstructionRecorder.record`, `InstructionRecorder.java:48-102`): instruction row, status-history row, one outbox row per `PmtInf`. Commit → `202 Accepted` + `Location`.
10. **Relay** every 200 ms (`OutboxRelay.java:29`) → `OutboxPublisher.publishBatch` (`OutboxPublisher.java:64-164`): claim with `FOR UPDATE SKIP LOCKED`, send all, await all, mark `SENT`, all in one transaction.
11. **Sweeper** every 1 s (`InstructionStatusSweeper.java:42-74`) moves an instruction out of `ACCEPTED` once `SENT + dead-lettered = nb_of_pmt_inf`.

## 3. Idempotency

**Ingest.** `payment_instruction.msg_id` is the primary key (`V1__baseline.sql:43`) and the insert is a
single `INSERT … ON CONFLICT (msg_id) DO NOTHING` (`PaymentInstructionRepository.java:35-57`). On
conflict the stored `payload_sha256` is compared with the submitted one
(`InstructionRecorder.java:89-97`): equal → replay, `202` with the original `Location`, nothing written;
different → `409 duplicate-message-id-payload-mismatch` with both digests.

**Emission.** `payment_outbox` has `UNIQUE (msg_id, pmt_inf_id)` (`V2__outbox.sql:49`) and
`insertAll` uses `ON CONFLICT (msg_id, pmt_inf_id) DO NOTHING` (`OutboxRepository.java:44-55`). Outbox
rows are only written on the `CREATED` branch (`InstructionRecorder.java:70-83`), so a replay cannot
add events.

**Concurrent duplicates — analysed, no defect.** Under PostgreSQL `READ COMMITTED`, a second
`INSERT … ON CONFLICT DO NOTHING` on the same key **blocks** on the first transaction's uncommitted
index entry. If the first commits, the second affects 0 rows and its following `SELECT payload_sha256`
(a new statement, so a new snapshot) sees the committed row. If the first rolls back, the second
inserts. There is no check-then-act window and no application lock. The existing
`IdempotentPersistenceTest.twentyConcurrentIdenticalSubmissionsProduceOneRow` covered the instruction
row and history only; it did not assert outbox rows or Kafka records, did not start requests behind a
common gate, and did not cover concurrent *different* payloads under one `MsgId`. See §7.

**Delivery.** At-least-once. `OutboxPublisher` publishes and then marks inside one transaction
(`OutboxPublisher.java:113-123`); a crash after the broker ack and before the commit republishes. This
is documented in ADR 0001 and proved by `CrashBetweenPublishAndMarkTest`. Consumers must deduplicate
on `(msg_id, pmt_inf_id)`, both carried as headers.

## 4. Outbox implementation

| Aspect | Implementation | Assessment |
|---|---|---|
| Claim | `SELECT … WHERE status='PENDING' AND next_attempt_at <= now() ORDER BY id LIMIT ? FOR UPDATE SKIP LOCKED` (`OutboxRepository.java:19-27`) | Correct; ordered claim rules out relay-vs-relay deadlock; asserted by `OutboxConcurrencyTest.theClaimQueryUsesSkipLocked` |
| Batch budget | 70 % of the 15 s transaction timeout, checked between sends (`OutboxPublisher.java:80-101`, `RelayProperties.java:67-69`) | Correct; rows past the deadline stay `PENDING` with no attempt recorded |
| Failure recording | `attempts + 1`, `failure_history` appended, `next_attempt_at = now() + backoff` (`DeadLetterRepository.java:26-44`), committed with the batch rather than rolled back | Correct for a single bad row |
| Dead-lettering | `attempts >= max-attempts` → copy to `payment_dead_letter`, delete from outbox (`OutboxPublisher.java:166-187`, `DeadLetterRepository.java:52-63`) | **Defect D1** — see §6 |
| Backoff | exponential from 1 s, capped at 60 s (`OutboxPublisher.java:206-212`) | Correct |

## 5. Transaction boundaries and indexes

**Boundaries.** One per use case, all reached through a Spring proxy (no self-invocation):
`InstructionRecorder.record` (`@Transactional`, `InstructionRecorder.java:48`) for ingest;
`OutboxPublisher.publishBatch` (`@Transactional(timeout = 15)`, `OutboxPublisher.java:64`) for the relay,
driven by `OutboxRelay`; `InstructionStatusSweeper.sweep` (`@Transactional(timeout = 15)`,
`InstructionStatusSweeper.java:42`) driven by its scheduler. Validation, signature checks and mapping
all happen **before** the ingest transaction opens (`PaymentIngestService.java:71-75`), so no
connection is held during CPU-bound work. The relay deliberately holds its transaction across the
Kafka publish; ADR 0008 records the bounds.

**Indexes.** Every hot query has a supporting index:

| Query | Index |
|---|---|
| ingest insert / conflict lookup by `msg_id` | `pk_payment_instruction` (`V1__baseline.sql:43`) |
| relay claim (`status='PENDING' AND next_attempt_at <= now() ORDER BY id`) | partial `ix_payment_outbox_pending (next_attempt_at, id) WHERE status='PENDING'` (`V2__outbox.sql:60-62`) |
| sweeper claim (`status='ACCEPTED' ORDER BY received_at`) | partial `ix_payment_instruction_accepted (received_at) WHERE status='ACCEPTED'` (`V1__baseline.sql:52-54`) |
| sweeper outcome count by `msg_id` on outbox / dead letter | `uq_payment_outbox_msg_pmt_inf` (leading `msg_id`), `ix_payment_dead_letter_msg_id` (`V3__dead_letter.sql:40`) |
| status history by `msg_id` | `ix_payment_instruction_status_history_msg_id (msg_id, occurred_at)` (`V1__baseline.sql:74-75`) |
| DLQ listing | `ix_payment_dead_letter_recent (dead_lettered_at DESC, id DESC)` (`V3__dead_letter.sql:39`) |

Every foreign key's referencing column is the leading column of an index, so parent deletes do not
scan children. No missing index was found.

## 6. Defects and risks

### D1 — A broker outage dead-letters healthy events (defect)

`OutboxPublisher.recordFailure` (`OutboxPublisher.java:166-187`) counts **every** failed publish
towards `max-attempts`, whatever the cause. A broker that is down or unreachable fails every row with
a retriable Kafka error (`org.apache.kafka.common.errors.TimeoutException`, a `RetriableException`) or
with the relay's own await timeout. With the shipped configuration (`application.yml`:
`max-attempts: 5`, backoff 1 s doubling) the fifth failure arrives after backoffs of 1 + 2 + 4 + 8 s
plus up to the 8 s publish timeout per attempt, so an outage of roughly a minute moves **every pending
event** to `payment_dead_letter`, deletes it from the outbox, and the sweeper then reports the
instruction `DEAD_LETTERED`. The DLQ is not re-drivable (README "Known limitations"), so those
payments are never published after the broker recovers.

This contradicts ADR 0001 ("A broker outage degrades publish lag; it does not degrade or fail
ingest") in the way that matters most: ingest succeeded, and the event is then silently stranded. The
failure-mode table in `ARCHITECTURE.md` §6 relied on an operator alert firing "before the DLQ threshold
is reached", which a one-minute budget does not allow for. The `DeadLetterTest` javadoc already states
the intended distinction — "this row is broken" versus "everything is broken" — but the code did not
make it.

Fix: transient failures (retriable Kafka exceptions, the relay's own await timeout, interruption) are
still recorded and backed off, but never dead-letter. Only a non-retriable failure (for example
`RecordTooLargeException`) counts towards the poison-message budget.

Proved by `scenario/BrokerOutageRecoveryTest`, committed first on its own (`934d523`) and run against
the unfixed code, where it failed: both events of the message were dead-lettered while the broker was
paused. The fix (`dc19016`, `OutboxPublisher.isTransient`) makes it pass; `DeadLetterTest` (a poison
row on a healthy broker) still dead-letters as before.

### R1 — Relay transaction timeout is a literal, not the property (risk, not fixed)

`@Transactional(timeout = 15)` (`OutboxPublisher.java:64`, `InstructionStatusSweeper.java:42`) is a
literal, while the batch budget and the producer headroom check derive from
`iso20022.relay.transaction-timeout` (`RelayProperties.java:57-83`). `transactionTimeoutSeconds()` is
never called. Changing the property today changes the budget but not the real timeout. Harmless while
both say 15 s; a trap for whoever tunes it. Recorded, not changed, because no scenario here exercises it.

### R2 — `failure_history` grows during long outages (accepted consequence of D1's fix)

Each failed attempt appends one JSON entry. With the fix, a row keeps retrying through an outage at the
60 s backoff cap, so it gains about one entry per minute of outage. Bounded by outage length, not by
traffic; acceptable for a reference implementation, worth trimming in production.

### R3 — Overload wedge (open, tracked as T033)

`TASKS.md` T033 records a load-test run in which ingest transactions sat `idle in transaction` holding
every pool connection. The leading hypothesis (admission permits far above pool size) is untested.
Not reproduced or addressed in this pass; the performance claims that depended on it are withdrawn in
the README.

### R4 — Synthetic data used real bank identifiers (fixed)

The test fixtures and the committed signed example used real-world BICs and well-known example IBANs
belonging to real banks, plus company-like names, and ADR 0006 named a real card scheme. Replaced
(`8768c01`, `2dacc7c`) with obviously synthetic values: test-convention BICs (location code `00`) and
IBANs with check digits `00`, which no real IBAN can carry. `scripts/sign-examples.sh` regenerates the
signed examples from the synthetic fixture.

### R5 — A broker that is down before the relay's first send blocks that send (risk, documented)

Found while writing `BrokerOutageRecoveryTest`. If the broker is unreachable before the producer has
ever connected, the first `send` blocks inside the Kafka client while it looks up cluster metadata,
up to `max.block.ms`, before any future is returned. This is the first-poll case ADR 0008 already
describes; the test therefore warms the relay with one published message before pausing the broker,
so it exercises the outage it is meant to and not this one. Not changed in this pass.

## 7. Test coverage

**What exists** (27 classes on `main`): unit tests for parser hardening, backoff, mapping and admission
control; Testcontainers integration tests against real PostgreSQL 16 and Kafka 4.0 for idempotency,
outbox, relay, dead-lettering, sweeper races, status query, observability and tracing; a crash test for
the ack-to-mark window (`CrashBetweenPublishAndMarkTest`); a database-outage test
(`StorageUnavailableTest`); an opt-in `SIGKILL` durability test (`DockerKillDurabilityIT`, profile
`durability`) and a Gatling simulation (profile `loadtest`). `docs/testing.md` maps each claim to its
test.

**What was missing:**

| Scenario | Gap |
|---|---|
| Concurrent duplicates | No start gate, no assertion on outbox rows or Kafka records, no concurrent-collision case |
| Invalid XSD → ProblemDetail | Covered by `PaymentInstructionIngestTest.reportsEveryViolationWithAnXpath`, but not asserting `title`, `status`, `detail` or that nothing was persisted |
| Broker down → retry → publish after recovery | **No test.** Dead-lettering was only tested with a poison row on a healthy broker |
| Crash between ingest commit and publish | Not tested as a process restart; only the ack-to-mark window was |
| REST Assured | Not used; tests drive HTTP with `TestRestTemplate` |

## 8. Scenario tests

One clearly named Testcontainers test per failure mode, each run against the unchanged code first so
a failure is evidence of a defect rather than of a new test:

| Scenario | Test | Against the unchanged code |
|---|---|---|
| Duplicate processed exactly once, including concurrent duplicates | `scenario/ConcurrentDuplicateSubmissionTest` | Passed. 16 simultaneous identical submissions: one stored instruction, one history row, one outbox row and one Kafka record per PmtInf, every client given the same `Location`. 16 different payloads under one MsgId: one 202, fifteen 409s. No defect. |
| Invalid XSD rejected with ProblemDetail | `scenario/InvalidXsdRejectedWithProblemDetailTest` | Passed. 400 `application/problem+json` with type, title, status, detail, correlation id and every violation with an XPath; nothing persisted. No defect. |
| Broker down → persisted, retried, published after recovery | `scenario/BrokerOutageRecoveryTest` | **Failed**: both events dead-lettered during the outage. Defect D1, fixed in `dc19016`; passes since. |
| Crash between commit and publish | `scenario/CrashBetweenCommitAndPublishTest` | Passed. A second application context (the "restarted process") publishes what the first committed, exactly one record per PmtInf. No defect. |
