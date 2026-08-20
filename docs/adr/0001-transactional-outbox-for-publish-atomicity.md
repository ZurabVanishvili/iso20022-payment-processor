# 0001. Transactional outbox for publish atomicity

Status: Accepted
Date: 2026-08-19

## Context

Accepting a `pain.001` produces two effects: a durable record of the instruction, and one
`pacs.008` event per `PmtInf` block handed to the clearing side. These live in two different
systems — PostgreSQL and a message broker — with no shared transaction.

The failure that matters is a crash in the gap between them. If the broker publish happens first
and the commit fails, the clearing side has been told to move money that the bank has no record of
being asked to move. If the commit happens first and the process dies before the publish, an
accepted instruction is silently never executed and no component knows. Both outcomes are the kind
of defect that is discovered by a customer, not by a monitor.

The brief mandates that "there must be no code path in which a database commit and a broker publish
are expected to succeed or fail together". This ADR records *why* that is the right constraint and
what was given up to satisfy it.

## Decision

Write the instruction row, its status-history row, and one `payment_outbox` row per `PmtInf` in a
**single local PostgreSQL transaction**. Publish nothing during ingest.

A separate relay component claims outbox rows with
`SELECT ... WHERE status='PENDING' AND next_attempt_at <= now() ORDER BY id LIMIT :batch FOR UPDATE
SKIP LOCKED`, publishes each to the broker, and marks it `SENT` — all inside its own transaction.
`SKIP LOCKED` means a row locked by one relay instance is invisible to the others rather than
blocking them, so N instances run concurrently with no coordination and no application-level lock.

Delivery is therefore **at-least-once**. `msg_id` and `pmt_inf_id` are carried in the record key and
headers so the consumer can deduplicate.

## Consequences

### Positive

- Atomicity of the two effects is reduced to a property PostgreSQL already guarantees. There is no
  distributed protocol to reason about, and no window to test for, because the window does not
  exist.
- Ingest latency no longer includes broker latency. A broker outage degrades publish lag; it does
  not degrade or fail ingest. This is what makes the 500 req/s p99 < 200 ms target defensible under
  a partial outage rather than only on a good day.
- Retry, backoff, attempt counting and dead-lettering all become ordinary rows in a table that can
  be queried with SQL at 3am, rather than opaque broker-internal state.
- The relay is horizontally scalable and crash-safe by construction: an interrupted claim rolls
  back and the row is simply claimed again.

### Negative / accepted cost

- **Duplicate publishes are guaranteed to happen eventually.** A crash after the broker
  acknowledges but before the marking transaction commits republishes the event. Every downstream
  consumer must be idempotent. This is a real obligation pushed onto other teams and it is stated in
  the README, not buried.
- **Publish ordering is not preserved.** `SKIP LOCKED` plus multiple instances means row 7 can be
  published before row 5. Consumers must be order-independent, or the relay must be run as a single
  instance. Documented in `ARCHITECTURE.md` §8.
- **The relay holds a database transaction across a network call.** A slow broker consumes
  connection-pool slots. Mitigated by a producer timeout configured strictly below the relay's
  transaction timeout and by a small batch size, but it is a genuine coupling and it is in the
  failure-mode table.
- Added latency: an event is not published at commit time but at the next poll, up to one poll
  interval later. Budgeted as p99 publish lag < 2 s.
- One more table, one more background component, one more thing to monitor.

## Rejected alternatives

| Alternative | Why rejected |
|---|---|
| **XA / two-phase commit** across PostgreSQL and the broker | Kafka has no XA resource manager, so this would force the broker choice (ADR 0003) purely to enable 2PC. Even with a JMS broker that supports XA, the protocol has a blocking in-doubt window: a coordinator crash after prepare leaves both resources holding locks until a human resolves them, which converts a transient crash into an operational incident. It also requires a durable transaction log to be as available as the services it coordinates. The cost is very high and the benefit — avoiding duplicates the consumer must handle anyway — is small. |
| **Publish inside `@TransactionalEventListener(AFTER_COMMIT)`** | This is the alternative that looks correct and is not, which is why it is worth naming. The publish runs after the commit succeeds, so the "publish then fail to commit" error is avoided — but a crash between the commit and the listener running loses the event permanently, with nothing on disk recording that it was owed. The listener also runs outside a transaction, so a publish failure has nowhere to record itself; the usual result is a logged exception and a lost payment. It trades a loud failure for a silent one. |
| **Publish first, then commit** | Strictly worse: money is instructed to move before the bank has a record of the instruction. Non-starter. |
| **Change data capture (Debezium on the WAL)** | Genuinely attractive: no polling, no relay transaction held across a network call, lower latency. Rejected on operational surface — it adds Kafka Connect, a connector, replication slots, and the failure mode where an unconsumed slot silently pins WAL until the disk fills. For a reference implementation that must cold-start in under 30 s from `docker compose up` with nothing else required, that is disproportionate. Recorded as the natural next step if publish lag ever becomes the constraint. |
| **Application-level locking (`SELECT ... FOR UPDATE` without `SKIP LOCKED`, or an advisory lock)** | Serialises the relay: instance B blocks behind instance A instead of working on other rows, so adding instances adds nothing. A single poison row being retried also stalls every row behind it. `SKIP LOCKED` exists precisely for this and is mandated by the project constitution. |

## References

- ISO 20022 message archive (pain.001 / pacs.008 definitions) — https://www.iso20022.org/catalogue-messages/iso-20022-messages-archive
- PostgreSQL `SELECT ... FOR UPDATE ... SKIP LOCKED` — https://www.postgresql.org/docs/current/sql-select.html
- Project brief requirements 5 and 6 — `goals/01-iso20022-payment-processor.md`
