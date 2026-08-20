# GOAL: iso20022-payment-processor

## Mission

A service that ingests ISO 20022 payment initiation messages (`pain.001`), validates and
authenticates them, persists them exactly once, and emits downstream credit-transfer events
(`pacs.008`) reliably in the presence of crashes, duplicate delivery and downstream outages.

This is a **reference implementation for a public portfolio**. The evaluation criterion is not
"does it work on the happy path" — it is "would a payments engineer reading this diff believe the
author has operated a system like this in production".

## Why this design and not a simpler one

Payment ingestion is interesting precisely because the naive version is wrong: HTTP retries
duplicate messages, a crash between `COMMIT` and `publish` loses or doubles an effect, and XML
from an external party is an attack surface. Every requirement below exists to force those
problems into the open rather than hide them.

## Functional requirements

1. **Ingest** — `POST /v1/payments/instructions`, `Content-Type: application/xml`, body is a
   `pain.001.001.09` document. Returns `202 Accepted` with a location header.
2. **Schema validation** — validate against the official XSD before any parsing into domain
   objects. Reject with `400` + RFC 9457 `ProblemDetail` listing the failing XPath. Never
   partially process an invalid document.
3. **Signature verification** — the document carries an enveloped XMLDSig. Verify the signature,
   then verify the signing certificate chains to a configured trust anchor and is not expired.
   These are two distinct checks and must fail with two distinct error codes. Reject with `401`.
4. **Idempotent persistence** — `GrpHdr/MsgId` is the idempotency key. Re-submitting an identical
   message returns the original result and creates no second row. Re-submitting a *different*
   payload under the same `MsgId` returns `409` — this is a client defect and must be loud.
5. **Transactional outbox** — the inbound record and the outbound event are written in a single
   local transaction. A separate relay publishes from the outbox. There must be no code path in
   which a database commit and a broker publish are expected to succeed or fail together.
6. **Relay** — polls the outbox using `SELECT ... FOR UPDATE SKIP LOCKED`, publishes, marks sent.
   Safe to run N instances concurrently. At-least-once delivery, with the `MsgId` carried through
   so consumers can deduplicate.
7. **Poison handling** — a message failing processing N times moves to a dead-letter table with
   the full failure history and is exposed via `GET /v1/dlq`. It must never block the queue.
8. **Status query** — `GET /v1/payments/instructions/{msgId}` returns current state and
   the full state-transition history with timestamps.

## Non-functional requirements

- Sustain 500 ingest requests/second on a single instance with p99 < 200ms, proven by a committed
  load-test script and a results table in the README.
- Cold start to healthy in under 30 seconds via `docker compose up`.
- Zero data loss under `docker kill` of the application mid-load. Prove it: a test that kills the
  container during ingestion and asserts that every accepted message is either fully processed or
  absent, never half-written.
- Line coverage ≥ 80%, integration tests against real Postgres and real broker via Testcontainers.

## Technical constraints

- Java 21, Spring Boot 3.x, virtual threads for the blocking ingest path.
- PostgreSQL. Flyway migrations. `ddl-auto=validate`.
- Messaging: Kafka (or Artemis — decide in an ADR, justify against the alternative).
- JAXB with XSD-driven generation from the official ISO 20022 schemas. **XXE protection is
  mandatory and must be covered by an explicit test that feeds a billion-laughs / external-entity
  payload and asserts rejection.**
- springdoc OpenAPI, Micrometer + OpenTelemetry, structured JSON logs with correlation id.
- `docker compose` brings up app + Postgres + broker + a tracing UI, and nothing else is required.

## Deliverables beyond code

- `docs/ARCHITECTURE.md` with the failure-mode table.
- ADRs covering, at minimum: outbox vs 2PC vs listener-based publishing; the choice of
  idempotency key; broker choice; how signature trust is anchored.
- `README.md` that a stranger can follow start to finish, including the load-test results.
- A `docs/THREAT_MODEL.md` — assets, trust boundaries, what an attacker who controls the inbound
  XML can attempt, and which control stops each attempt.

## Explicitly out of scope

Real bank connectivity, SWIFT network integration, settlement, FX, ledger accounting, a UI.
Say so in the README. Scope honesty is itself a senior signal.
