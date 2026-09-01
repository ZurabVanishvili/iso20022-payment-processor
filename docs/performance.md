# Performance

**These are engineering benchmarks, not production SLAs.** Every number here was measured on one
small developer machine, is reproducible with the commands at the bottom, and is published as it came
out — including the three targets that are still missed. The targets in
[`ARCHITECTURE.md`](ARCHITECTURE.md) §7 are deliberately **not** restated to match whatever this
laptop managed, because a target moved to fit the machine has stopped meaning anything.

## The test environment

| | |
|---|---|
| Host | Windows 10, Docker Desktop, **2 logical CPUs** |
| Sharing those two cores | the application, PostgreSQL, Kafka, Jaeger **and the Gatling load generator** |
| Payload | signed `pain.001.001.09`, 2 `PmtInf` blocks, 3 transactions, ~4.5 KB |
| Per request | a hardened DOM parse, XSD validation, and one RSA-2048 signature verification (all CPU-bound, ADR 0005) |

That environment is the single most important fact on this page. The `ARCHITECTURE.md` §7 targets
assume **4 vCPU dedicated to the application**, with the database and broker elsewhere. There is no
headroom on a 2-vCPU host to measure a 4-vCPU target, so the honest thing is to publish what this host
did and say which claims remain untested.

## What p95 and p99 mean here

Percentiles over the response times of individual HTTP requests within one run. p95 = 95 % of requests
completed at least this fast; p99 = 99 % did. They are reported instead of an average because an
average hides the tail, and the tail is where a saturated CPU, a lock or a full queue first shows up.
`429` responses are counted as errors in the tables below even though they are the service working as
designed — shedding load is a correct outcome, but counting it as a success would flatter the numbers.

Publish lag is different: it is `created_at` → `sent_at` per outbox row, computed **by the database**
over every event in the run. The percentile is taken in SQL rather than interpolated from histogram
buckets, and both endpoints come from one clock, so a drifting host cannot report a different lag for
the same row. The same values feed the `payments.outbox.publish_lag` timer.

## Ingest: latency and throughput

Measured **2026-08-19**.

| Run | Offered | Achieved | p50 | p95 | p99 | Errors | Publish-lag p99 | Notes |
|---|---:|---:|---:|---:|---:|---:|---:|---|
| A | 150 req/s | **133 req/s** | 9 ms | 49 ms | **176 ms** | **0** | not measured | Meets the p99 < 200 ms target |
| B | 150 req/s | 130 req/s | 56 ms | 1,686 ms | 4,009 ms | 179 × `429` | **153 s** | Same offered rate as A, on a busier host |
| C | 300 req/s | 266 req/s | 80 ms | 941 ms | 1,680 ms | 517 × `429` | not measured | Saturated; admission control sheds |
| D | 150 req/s | 133 req/s | 34 ms | 4,223 ms | 7,219 ms | 682 × `429` | **30.2 s** | Same code as B **except** the relay now pipelines its sends (T019) |

Runs A and B offered the same rate and got materially different latencies. That is not noise to be
averaged away: A ran on an otherwise-quiet host, B after a long session with more containers competing
for the same two cores. **On a machine this small the measurement environment moves more than the code
does**, which is the most useful thing these numbers say.

### Which targets pass, and which do not

| Target (`ARCHITECTURE.md` §7) | Status |
|---|---|
| Ingest latency p99 < 200 ms, p50 < 40 ms | **Met** on a quiet host — run A, p50 9 ms / p99 176 ms, zero errors |
| Error rate 0 non-2xx other than deliberate `429` at target load | **Met** — run A |
| Ingest throughput ≥ 500 req/s for 5 min, single instance, 4 vCPU | **Not met, and untested at 4 vCPU.** Reached 133 req/s on 2 shared cores |
| Publish lag p99 < 2 s | **Not met.** 30.2 s, down 5× from 153 s (below) |
| Relay throughput ≥ 1,000 events/s | **Not met.** 488 events/s measured in isolation |
| Cold start `docker compose up` → healthy < 30 s | **Not met.** Median 33 s over three runs (below) |
| Durability: nothing lost or half-written under `docker kill` | **Met** (below) |
| Max request body 1 MiB, `413` above it | **Met**, with a caveat — see the `Expect: 100-continue` gap in [`testing.md`](testing.md) |
| Line coverage ≥ 80 % | **Met** — 89 % |

### Publish lag: 153 s → 30.2 s, and the target is still missed by ~15×

Run B measured **153 s**. The cause was in the relay: it awaited **each** `send()` before starting the
next, so every record paid a full `acks=all` round trip in series and the producer's own batching never
had a second record to work with. The producer's accounting said so exactly —
`records-per-request-avg` was **1.00**.

The relay now issues every send in a batch before awaiting any of them (T019). Measured against a
sequential baseline timed in the same run on the same host:

| | Sequential | Pipelined |
|---|---:|---:|
| Throughput | 64 events/s | **488 events/s** |
| `records-per-request-avg` | 1.00 | **3.83** |

Run D re-measures end to end: **publish lag p99 30.2 s** over 18,900 events.

**The 2 s target stays as written.** What changed is where the constraint lives. The relay in isolation
now moves 488 events/s against roughly 252/s being created, so the publish mechanism is no longer the
bottleneck; what remains is two cores shared between ingest and the relay — and run D's own ingest
numbers show it, with p99 rising to 7.2 s and 682 requests shed against 176 ms and zero on the quiet
host of run A. The relay is only fast when something else is not using the CPU.

The lag profile is also flat (p50 29.0 s, p99 30.2 s): almost every event waited about the same, which
is the signature of a backlog that formed during the ramp and drained at a steady rate, rather than of
individual slow publishes. On a host where the relay is not fighting ingest for cores — or with relay
instances deployed separately, which `SKIP LOCKED` already permits — this should fall much further.
That is untested here and is not claimed.

### Why 500 req/s was not met

- **Two cores, shared five ways.** Ingest is CPU-bound and competing with PostgreSQL, Kafka, Jaeger
  and a Gatling JVM that is itself doing real work.
- **At 300 req/s in run C the service shed cleanly.** 517 requests were refused with `429` and
  `Retry-After` while the rest were still served, and the p99 for the accepted ones stayed bounded.
  That measurement stands. **It does not generalise, and a later run disproved the general claim** —
  see [Overload does not always degrade gracefully](#overload-does-not-always-degrade-gracefully) below.
- **The shape is right.** At 133 req/s the distribution is tight — p50 9 ms, p99 176 ms, zero errors —
  which says the per-request cost is small and the ceiling here is core count, not a lock, a pool or a
  queue. Whether 4 dedicated vCPU reaches 500 req/s is untested and is not claimed.

## Overload does not always degrade gracefully

**Measured 2026-09-01, and this section exists because the earlier runs supported a claim this one
refuses.** Re-running the load test after T025 and T026 — same script, same 150 req/s for 60 s that
run D used — the service did not shed. It wedged.

| | Run D (2026-08-19) | Re-run (2026-09-01) |
|---|---:|---:|
| Offered | 150 req/s | 150 req/s |
| Requests OK | 7,980 | **634** |
| Client timeouts at 60 s | 0 | **7,237** |
| `429` shed | 682 | 2,153 |
| `503` storage-unavailable | 0 | 17 |
| Outbox rows left `PENDING` | 0 | **998 of 1,276** |

The process stayed alive and never recovered. Sixteen minutes after the run finished, PostgreSQL still
showed:

```
state                | wait_event | count | longest
idle in transaction  | ClientRead |    16 | 00:16:43
```

`idle in transaction / ClientRead` means the database had finished the last statement and was waiting
for the *application* to send the next one. It never did. The last statements were
`INSERT INTO payment_instruction` and `INSERT INTO payment_outbox` — threads stuck inside the ingest
transaction, holding a connection, never reaching their commit. HikariCP agreed:

```
payments-pool - Connection is not available, request timed out
(total=20, active=20, idle=0, waiting=236)
```

Forty "apparent connection leak" warnings, every one rooted at
`PaymentInstructionController.submit -> InstructionRecorder`.

**What this is not.** It is not a regression from the recent work. Every outbox row came out of the run
with `attempts = 0` and an empty failure history, so the `max.block.ms` bound added in T026 never fired
once; T025, T028 and T020 touch start-up and error paths only. The configuration involved — 256
admission permits, a 20-connection pool, virtual threads — has been unchanged since T014.

**The leading explanation, and it is untested.** `iso20022.ingest.max-concurrent-ingests` is 256. On
this two-core host that is roughly 128× the carrier threads available to virtual threads and 13× the
connection pool, on a path this very document calls CPU-bound. The permit count appears to be sized
against nothing real. The experiment that would settle it — re-running with the permit count below the
pool size — could not be completed: the wedged container reached a state where Docker itself reported
`PID is zombie and can not be killed`. Tracked as **T033**.

**Environment, stated because it moved during the run.** Three containers belonging to an unrelated
project started on this host partway through, taking it from five competing containers to eight. Run D
was measured on a materially different machine. That does not explain a process that never recovers —
a busy host should produce slow responses, not a permanent wedge — but it is why the *rate* at which
this appeared is not a number worth quoting.

**No publish-lag figure was obtained**, because ingest never sustained: 998 of 1,276 events were still
`PENDING` when the run ended. The 30.2 s in run D therefore remains the most recent measurement, and it
predates T025 and T026. It is stale and is labelled as such rather than replaced with a number this run
did not earn.

## Cold start

Re-measured **2026-08-27** (T023), three consecutive runs, images pre-pulled and pre-built so the
number is about start-up and not about bandwidth:

| Run | `compose up` returned | Healthy after |
|---|---:|---:|
| 1 | 14 s | 40 s |
| 2 | 12 s | **31 s** |
| 3 | 14 s | 33 s |

**Median 33 s against the 30 s budget — missed by about 10 %.** Every declared healthcheck reached
healthy with a failing streak of 0 on all three runs, which is the regression guard for T021 (a Kafka
probe that had failed 3,836 consecutive times while the broker served traffic perfectly, invisible
because nothing consulted it).

The host was running five unrelated containers throughout, so this is not a clean measurement, and the
budget has **not** been restated to 33 s. An earlier session measured 41–46 s on the same machine after
a long working session, and 22 s early in a session; the spread is Docker Desktop state on a two-core
Windows host rather than anything in this code. The honest position is that the 30 s budget is
currently unmet and the measurement is noisy.

`scripts/cold-start.sh` asserts the budget and therefore currently **exits 1** on this host. It is a
benchmark, not a getting-started step, which is why the README's quick start uses
`docker compose up -d --build --wait` instead.

### A real finding, since fixed: the first relay poll paid for the Kafka client inside its transaction

Observed while verifying the README against a cold stack. The first `pacs.008` event took **46 seconds**
to reach the broker, not the second or two a warm relay takes:

```
14:12:07.447  outbox rows committed (created_at)
14:12:08.798  AdminClientConfig logged on thread scheduling-1   <- inside publishBatch()
14:12:37.097  "Instantiated an idempotent producer"
14:12:37.931  Hikari: "Apparent connection leak detected" ... at OutboxRelay.poll
14:12:53.475  rows marked SENT (sent_at)
```

Spring Kafka creates the producer lazily, and with `observation-enabled: true` the first
`KafkaTemplate.send()` also resolves the cluster id through an `AdminClient`. Both happen **inside the
relay's claim transaction**, so one database connection was held for 46 s — long enough to trip
Hikari's 30 s leak detector, whose stack trace is what identified the cause.

It is a once-per-process cost and invisible in steady state, which is why every load number above —
all taken against a warm producer — missed it. It is also a genuine hole in the bound ADR 0008 claims:
`delivery.timeout.ms`, the derived batch budget and `@Transactional(timeout = 15)` each fail to cover
it, for three different reasons.

**Fixed (T025).** `KafkaClientWarmUp` builds the producer, fetches the topic metadata and resolves the
cluster id at start-up, on a virtual thread that holds no transaction and no database connection.
Re-measured on the same host with the same cold-stack procedure — `docker compose down`, then
`up -d --build --wait`, then a single POST:

| Cold-stack first event | Before | After |
|---|---:|---:|
| `created_at` → `sent_at` | **46 s** | **0.146 s** |
| Hikari "apparent connection leak" warnings | 1 | **0** |
| Thread that built the Kafka client | `scheduling-1`, inside `publishBatch()` | `kafka-client-warmup` |

The client still costs about 2.2 s to build. It is simply built somewhere that holds nothing, which
was always the point — the 46 s was never the client being slow, it was the client being built in the
wrong place.

The warm-up is best effort: if the broker is down at start-up it logs and gives up, and the relay pays
the cost on its first poll exactly as before. Making readiness depend on the broker would be the
coupling ADR 0001 exists to remove.

**That same measurement then set `max.block.ms` (T026).** The phase breakdown above is what made the
value a decision rather than a guess: metadata resolution against a just-started broker is the 2.35 s,
and `max.block.ms` is exactly the property that bounds it. The ceiling is 4.5 s — what the 10.5 s batch
budget leaves inside a 15 s transaction, since the budget is only checked *between* sends — so the
value is **4 s**, and `ProducerBlockingHeadroomCheck` refuses to start if the arithmetic ever stops
holding. Three consecutive full suite runs with it in place: 157 tests, 0 failures, 0 errors, and no
send ever hit the 4 s bound.

## Durability under `docker kill`

Measured **2026-08-19**:

```
durability: 253 acknowledged, 378 unanswered, 254 stored, 0 lost, 0 partial
```

253 instructions had been acknowledged with `202` before the kill; every one came back complete. 254
were stored — the extra one is an unanswered request whose transaction had committed before the process
died, which is exactly what the second assertion permits. **Nothing was lost and nothing was
half-written.**

The harness drives sustained ingest, sends `SIGKILL` to the application container mid-flight (asserting
exit code 137, so it cannot accidentally measure a graceful shutdown), restarts it, and then checks
**per `MsgId`** — never in aggregate — that every instruction which received a `202` is present with its
complete set of outbox rows, and that every unanswered request is either fully applied or entirely
absent. An aggregate assertion would pass while one instruction sat half-written, which is precisely
the corruption being looked for.

This cannot be a `@SpringBootTest`: an in-JVM test cannot kill the JVM it runs in, and closing a
context unwinds cleanly and proves nothing.

## What the load test does, and two mistakes worth recording

Every request carries a **distinct** `MsgId` with a **fresh signature**. Reusing payloads would turn
most of the run into idempotent replays, which skip the outbox insert and would flatter the numbers by
measuring the cheaper path.

The first version signed inside the request-body callback. Gatling evaluates that on its Netty
event-loop threads, so RSA signing serialised the whole injector and the run reported **42 req/s with
zero `429`s** — the tell-tale shape of a saturated *load generator*, not a saturated server. Payloads
are now signed in parallel before the first request, which is also why the Gatling JVM is given 3 GB:
roughly 4.5 KB per request, held for the whole run.

A second, smaller version of the same mistake: `Pain001Signer` reloaded the PKCS12 keystore on every
call, and PBE key derivation is deliberately slow. Caching it took pre-signing from 18 ms to 6.7 ms per
document.

**A load test that measures its own driver is worse than no load test, because it produces a number.**

## Reproducing all of it

```bash
docker compose up -d --build --wait

# cold start, with the 30 s budget assertion
./scripts/cold-start.sh

# ingest latency and throughput; writes an HTML report under target/gatling/
LOAD_RATE=150 LOAD_DURATION=60 ./scripts/loadtest.sh

# publish lag p99, computed by the database over the run just completed
docker compose exec -T postgres psql -U payments -d payments -c \
  "SELECT count(*), percentile_disc(0.5) WITHIN GROUP (ORDER BY sent_at - created_at) AS p50, \
          percentile_disc(0.99) WITHIN GROUP (ORDER BY sent_at - created_at) AS p99 \
     FROM payment_outbox WHERE status = 'SENT'"

# SIGKILL mid-load
./mvnw -B verify -Pdurability
```
