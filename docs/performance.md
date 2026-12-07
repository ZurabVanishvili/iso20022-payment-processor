# Performance

**Engineering benchmarks, not production SLAs.** This page describes how performance is measured and
holds only results that were produced by the scripts below and re-run. Load-test, publish-lag, relay
throughput and durability figures from earlier passes were removed in the December 2026 portfolio
pass because they were not re-run then; they remain in the git history (`docs/performance.md` at
commit `9280611`) together with the environment they were measured on. The targets in
[`ARCHITECTURE.md`](ARCHITECTURE.md) §7 are not restated to fit any particular machine.

## Method

| | |
|---|---|
| Payload | signed `pain.001.001.09`, 2 `PmtInf` blocks, 3 transactions, a distinct `MsgId` and a fresh signature per request, so no request takes the cheaper replay path |
| Per request | a hardened DOM parse, XSD validation and one RSA-2048 signature verification, all CPU-bound (ADR 0005) |
| Load generator | Gatling (`src/test/java/dev/payments/iso20022/loadtest/IngestSimulation.java`); payloads are signed before the first request so the generator does not measure its own signing |
| Latency | p50 / p95 / p99 over individual HTTP requests in one run; `429` responses are counted as errors even though shedding load is correct behaviour |
| Publish lag | `created_at` → `sent_at` per outbox row, computed by the database (one clock), the same values the `payments.outbox.publish_lag` timer records |

**Record the host with every result.** On a machine where the application, PostgreSQL, Kafka and the
load generator share a small number of cores, ingest is CPU-bound and the numbers describe the host as
much as the code.

## Results

| Measurement | Result | Script |
|---|---|---|
| Ingest throughput and latency | [PLACEHOLDER: run `LOAD_RATE=<rate> LOAD_DURATION=300 ./scripts/loadtest.sh` and copy the Gatling summary: offered, achieved, p50, p95, p99, errors] | `scripts/loadtest.sh` |
| Publish lag p50 / p99 | [PLACEHOLDER: run the `percentile_disc` query below straight after the load test] | SQL below |
| Relay throughput, single instance | [PLACEHOLDER: run `./mvnw -B test -Ptiming` on an idle host and read `RelayThroughputTest` output] | `-Ptiming` profile |
| Cold start, `docker compose up` to healthy | see the README results table | `scripts/cold-start.sh` |
| Durability under `docker kill` | [PLACEHOLDER: run `./mvnw -B verify -Pdurability` and copy its `durability:` summary line] | `DockerKillDurabilityIT` |

**Open defect.** A load run recorded in [`TASKS.md`](../TASKS.md) as T033 did not shed load
gracefully: ingest transactions held every pool connection `idle in transaction` and the service did
not recover. Graceful degradation is not claimed until T033 is resolved and a run demonstrates it.

## Durability test

`DockerKillDurabilityIT` drives sustained signed ingest, sends `SIGKILL` to the application container
mid-flight (asserting exit code 137, so a graceful shutdown cannot pass for a kill), restarts it, and
checks **per `MsgId`** that every instruction which received `202` is present with its complete set of
outbox rows, and that every unanswered request is either fully applied or entirely absent. It cannot be
a `@SpringBootTest`: an in-JVM test cannot kill its own JVM.

## Reproducing

```bash
docker compose up -d --build --wait

# cold start, with every declared healthcheck asserted healthy
./scripts/cold-start.sh

# ingest latency and throughput; writes an HTML report under target/gatling/
LOAD_RATE=150 LOAD_DURATION=60 ./scripts/loadtest.sh

# publish lag, computed by the database over the run just completed
docker compose exec -T postgres psql -U payments -d payments -c \
  "SELECT count(*), percentile_disc(0.5) WITHIN GROUP (ORDER BY sent_at - created_at) AS p50, \
          percentile_disc(0.99) WITHIN GROUP (ORDER BY sent_at - created_at) AS p99 \
     FROM payment_outbox WHERE status = 'SENT'"

# SIGKILL mid-load
./mvnw -B verify -Pdurability
```
