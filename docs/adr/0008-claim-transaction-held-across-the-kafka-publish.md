# 0008. The relay holds its claim transaction across the Kafka publish

Status: Accepted
Date: 2026-08-27

## Context

ADR 0001 removed every place where a database commit and a broker publish were expected to succeed
or fail together — except one, and it did not remove it so much as move it somewhere bounded. The
relay does this, in a single transaction:

```
BEGIN
  SELECT ... FROM payment_outbox WHERE status='PENDING' AND next_attempt_at <= now()
   ORDER BY id LIMIT 100 FOR UPDATE SKIP LOCKED     -- claim
  kafkaTemplate.send(...) x N                        -- issue every send
  future.get(...) x N                                -- await every acknowledgement
  UPDATE payment_outbox SET status='SENT' ...        -- mark
COMMIT
```

So a PostgreSQL transaction, a HikariCP connection and up to 100 row locks are held across a network
round trip to a broker this service does not control. That is the thing a reviewer should stop at,
and this record exists because "it's fine, it's bounded" is an assertion, not an argument.

**Why the lock cannot simply be released earlier.** Publish-then-mark is the only safe ordering —
mark-then-publish loses events outright, and a payment that silently never reached the clearing side
is worse than one that arrived twice. But publish-then-mark is *only* safe while the row is locked.
Release the lock before publishing and a second relay instance claims the same row on its very next
poll and publishes it again: duplication stops being a crash-only outcome and becomes routine, at the
poll interval. The lock is what confines the duplicate window to an actual process death.

## Current approach

Five bounds, deliberately overlapping, none of which can silently drift from another. Three of them
are *time* bounds on how long the transaction may stay open; the other two make sure the three cannot
be configured into contradicting one another:

| Bound | Where | Value |
|---|---|---|
| Transaction timeout | `@Transactional(timeout = 15)` on `publishBatch()` | 15 s |
| Batch budget, checked before every send and every await | `OutboxPublisher.batchBudget()`, **derived** as 70 % of the transaction timeout | 10.5 s |
| Producer delivery timeout | `spring.kafka.producer.properties.delivery.timeout.ms` | 8 s |
| Startup invariant | `RelayProperties` constructor **refuses to start** if `publish-timeout >= transaction-timeout` | — |
| Startup invariant | `ProducerBlockingHeadroomCheck` **refuses to start** if `max.block.ms >= blockingHeadroom` | — |
| Connection-leak alarm | `spring.datasource.hikari.leak-detection-threshold`, set *above* the delivery timeout so a slow broker reads as a publish failure and not as a stream of false leak warnings | 30 s |

Two further properties matter and are easy to miss:

- **Sends are issued before any is awaited.** The batch costs roughly one broker round trip, not one
  per record. This is what raised relay throughput and `records-per-request-avg` in T019
  [PLACEHOLDER: before/after events/s and records-per-request-avg — run `./mvnw -B test -Ptiming` on an idle host]. Awaiting each send in turn would multiply the hold time
  by the batch size, and it is the reason the bound above is credible at all.
- **`@Scheduled` uses a single-threaded scheduler by default.** One relay transaction is in flight per
  instance at any moment, against a pool of 20. "Batch of 100, held across an ACK" reads like pool
  exhaustion until that is said out loud: the relay's maximum draw is **one** connection.

A failure is recorded and **committed** rather than rolled back, because a rollback would discard the
attempt count and the backoff with it and the row would be reclaimed at scheduler speed. That is also
what stops one poison message blocking the queue.

## Advantages

1. **The duplicate window stays as small as the design claims.** Holding the lock is what makes
   publish-then-mark equivalent to "duplicate only if the process died", which is what every consumer
   contract in this system is written against.
2. **One connection per instance.** Not a pool risk in steady state, and the number does not grow with
   batch size.
3. **The bounds cannot drift.** The budget is derived from the transaction timeout rather than
   configured beside it, and the one relationship that must hold is asserted at startup, not in a
   comment. Three tests name it: `startupFailsIfPublishTimeoutCouldOutliveItsTransaction`,
   `aBatchStopsBeforeItsTransactionTimesOut`,
   `aBatchStillRespectsTheBudgetDerivedFromTheTransactionTimeout`.
4. **No compensating machinery.** No third status, no lease column, no reaper, no reconciliation job —
   and therefore no lease timeout that is quietly a correctness parameter.

## Risks

1. **A slow broker becomes database hold time.** Bounded at ~10.5 s per poll per instance, and a
   genuinely slow broker fails the batch instead: rows stay `PENDING`, backoff applies, ingest is
   untouched because ingest never publishes.
2. **`idle in transaction` sessions during a broker slowdown.** Correct, expected, and alarming to a
   DBA who has not read this page. Named here so it can be recognised rather than escalated.
3. **The first poll after start-up was *not* bounded by any of the above. Fixed; kept here because
   the reasoning outlived the bug.**
   Spring Kafka creates the producer lazily, and with `observation-enabled: true` the first
   `KafkaTemplate.send()` also resolves the cluster id through an `AdminClient`. Both happen inside
   the claim transaction. On the 2-vCPU host used for the original performance runs, the
   application log showed, in order: the outbox rows committing; `AdminClientConfig` logged on
   thread `scheduling-1`, inside `publishBatch()`; the idempotent producer being instantiated;
   Hikari's "Apparent connection leak detected" rooted at `OutboxRelay.poll`; and only then the rows
   being marked `SENT`.

   **[PLACEHOLDER: first-poll hold time — reproduce by disabling `KafkaClientWarmUp` and timing `created_at` → `sent_at` of the first event on a cold stack]**, one connection, one transaction. All three time bounds in the table above missed
   it, for three different reasons:

   - `batchBudget()` is checked *between* sends; this blocking is *inside* the first
     `kafkaTemplate.send()`, before a record is appended to the accumulator.
   - `delivery.timeout.ms` starts once the record is in the accumulator, so it does not cover client
     construction or metadata resolution either.
   - `@Transactional(timeout = 15)` is applied to *statements*. Time spent not issuing a statement is
     not noticed until the next one, so client start-up that outlasts a 15 s transaction does not
     abort it.
   - `max.block.ms` — the property that *would* bound the metadata wait — sits at its 60 s default and
     is the one relationship in this design that is **not** asserted against the transaction timeout.

   It is a once-per-process cost and invisible in steady state, which is exactly why nothing caught
   it: every load measurement in this repository was taken against a warm producer. It took running
   the README's own quick start against a genuinely cold stack.

   **`KafkaClientWarmUp` now builds the client at start-up, on a virtual thread that holds no
   transaction and no connection.** Re-measured on the same host, same cold-stack procedure: the
   first event's `created_at` to `sent_at` is [PLACEHOLDER: re-measure on a cold stack with `docker compose up`, then the publish-lag query in `docs/performance.md`], and the Hikari leak
   warning is gone. The client still takes time to build - it is simply built somewhere
   that costs nothing.

   The warm-up is deliberately **best effort and off the start-up thread**. Resolving a cluster id
   contacts the broker, so doing it inline would make readiness depend on the broker being up, which
   is the exact coupling ADR 0001 exists to remove. If it fails, the relay pays the cost on its first
   poll exactly as it did before - nothing is worse for having tried. It is also gated on
   `iso20022.relay.enabled`, so a process with the relay switched off never reaches for a broker.

   **`max.block.ms` is now asserted too** (T026), and working out against what turned the loose
   version of that rule into the right one. The ceiling is not the transaction timeout: the budget is
   checked *between* sends, so a send issued one nanosecond inside it still runs to completion, and a
   batch can last `batchBudget` plus one blocking call.

   ```
   batchBudget (10.5 s)  +  max.block.ms  <  transaction-timeout (15 s)
   =>  max.block.ms  <  4.5 s
   ```

   Set to **4 s**, above the cold metadata fetch for a topic being auto-created on a just-started
   broker, which `KafkaClientWarmUp` times in its own phase breakdown log line
   [PLACEHOLDER: producer / metadata / cluster-id milliseconds from that log line on a cold stack]. `ProducerBlockingHeadroomCheck` refuses to
   start if the two ever stop adding up, and refuses equally when the property is **absent**, because
   Kafka's 60 s default is four times the whole transaction — "unconfigured" is the worst case here,
   not a neutral one.

   With that, every way a batch can outlive its transaction is bounded at startup rather than in a
   comment.

## Alternative: publish outside the transaction, behind an in-flight lease

The textbook fix. Claim in a short transaction that commits `status='IN_FLIGHT'` with `claimed_by` and
`claimed_at`; publish with no transaction open; mark `SENT` in a second short transaction. A reaper
returns `IN_FLIGHT` rows older than a lease to `PENDING`.

**What it buys.** No connection and no row lock held across the network. Database hold time collapses
to two short statements. A slow or starting broker cannot touch the pool at all, and the
first-poll case disappears as a category rather than as a bug.

**What it costs.**

- A third status and two columns, plus a reaper — three moving parts where there are currently none.
- **The lease timeout becomes a correctness parameter.** Too short and a row is republished while the
  first publish is still in flight; too long and a genuine crash strands an event for the whole lease.
  Today that parameter does not exist: the row lock *is* the lease, and it is released by the database
  at exactly the moment the process stops existing.
- The crash window moves from "the marking commit did not happen" to "the lease has not expired yet",
  which is harder to reason about, harder to test, and impossible to test as directly as
  `CrashBetweenPublishAndMarkTest` tests it now.
- **It does not change the guarantee.** Delivery stays at-least-once and consumers still deduplicate
  on `(msg_id, pmt_inf_id)`. The entire cost buys latency isolation, not a stronger contract.

## Decision

**Keep the current model.** Fix the one place it is genuinely unbounded, which is narrower than the
alternative and does not touch the guarantee:

- **T025** — create the Kafka producer and resolve the cluster id at start-up, outside any
  transaction, so the first poll does not pay for them. Acceptance is a re-measurement, not an
  argument.
- **T026** — set `max.block.ms` strictly below the relay transaction timeout and assert it in
  `RelayProperties` exactly as `publish-timeout` is asserted, so the last unasserted relationship in
  this design stops being unasserted.

The alternative is not rejected because it is wrong — in a system where the broker is routinely slow
and the connection pool is the scarce resource, it is the better design. It is rejected **here**
because it trades a lease timeout for a row lock, and a row lock released by the database on process
death is the strongest primitive available for the property this system actually needs. Taking it on
would also invalidate every assertion in `OutboxConcurrencyTest`, `DeadLetterTest` and
`CrashBetweenPublishAndMarkTest`, so the refactor would arrive with *new* tests rather than with proof
that the old behaviour was preserved — which is the clearest signal available that it is the wrong
change to make in this repository at this time.

## Rejected alternatives

- **Kafka transactions with a chained transaction manager.** Two transactional resources coordinated
  best-effort, for a guarantee ADR 0001 has already declined to claim. It adds a second thing that can
  fail half-way, in exchange for wording.
- **`batch-size = 1`.** Removes the batching that T019 introduced to raise relay throughput and does not
  change the fact that a transaction spans a network call — it just makes the hold shorter and the
  throughput worse.
- **A larger connection pool.** Treats the symptom. The relay's maximum draw is one connection per
  instance; a pool that is starving has a different cause.
- **Gating application start-up on a healthy broker** (`depends_on: service_healthy` in compose), so
  the first poll never meets a cold broker. This directly contradicts ADR 0001: the outbox exists so
  that broker availability is not an ingest requirement. A down broker must degrade publish lag and
  nothing else.

## Consequences

- The relay's database hold time is bounded in steady state, and the bounds are enforced by a
  startup assertion and a derived budget rather than by documentation.
- One relationship — `max.block.ms` against the transaction timeout — is currently unasserted, is
  named as such here, and is tracked as T026 rather than left to be discovered.
- The first poll of a cold process can hold a connection for tens of seconds on a small host. This is
  recorded with its measurement (`docs/performance.md`) and tracked as T025. It is a real defect and
  it is not being hidden behind "bounded".
- Anyone proposing the in-flight-lease refactor now has the argument to beat, including what it would
  cost in tests.
