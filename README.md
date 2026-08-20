# ISO 20022 Payment Processor

Ingests signed ISO 20022 `pain.001` payment initiations, validates and authenticates them, persists
them exactly once, and emits `pacs.008` credit-transfer events reliably in the presence of crashes,
duplicate delivery and downstream outages.

This is a **reference implementation**. It is built entirely from public specifications and it is
deliberately explicit about what it does not do — see [Out of scope](#out-of-scope) and
[docs/THREAT_MODEL.md](docs/THREAT_MODEL.md).

---

## Run it

You need Docker and `curl`. Nothing else.

```bash
docker compose up -d --build
./scripts/cold-start.sh
```

> If port 8080 or 5432 is already taken on your machine, `export APP_PORT=18080 DB_PORT=55432`
> first — every command below and both scripts honour them. That is how the commands in this file
> were verified, because 8080 belongs to something else on the build host.
>
> Every fenced command here is executed by `./scripts/verify-readme.sh`, so it cannot drift. That
> script is also why there is no `| jq` anywhere below: this page claims you need only Docker and
> `curl`, and running the commands is what caught the claim being untrue.

`cold-start.sh` waits for the service and prints how long it took. Then submit a signed payment:

```bash
curl -i -X POST http://localhost:8080/v1/payments/instructions \
  -H 'Content-Type: application/xml' \
  --data-binary @src/test/resources/fixtures/pain001/signed-example.xml
```

```
HTTP/1.1 202 Accepted
Location: /v1/payments/instructions/DEMO-0001
X-Correlation-Id: 6f1c0a2e-...
```

Ask what happened to it:

```bash
curl -s http://localhost:8080/v1/payments/instructions/DEMO-0001
```

```json
{
  "msgId": "DEMO-0001",
  "status": "ACCEPTED",
  "receivedAt": "2026-08-19T20:03:43.473313Z",
  "nbOfTxs": 3,
  "nbOfPmtInf": 2,
  "ctrlSum": 1350.00000,
  "signerSubjectDn": "CN=TEST-ONLY-DO-NOT-USE-IN-PRODUCTION Signer, ...",
  "history": [
    { "fromStatus": null, "toStatus": "ACCEPTED", "occurredAt": "...", "correlationId": "..." }
  ]
}
```

Ask again a second later and `status` is `PUBLISHED`, with a second history entry: the relay has
picked the outbox rows up and the sweeper has seen every one of them reach the broker. That gap is
the design, not a delay to apologise for — the `202` means *committed*, not *published*.

Note what is **not** there: no payload, no account identifier, no debtor or creditor name. The
status projection drops PII in the type, so no future endpoint can leak it by reusing the record.

Submit **the same bytes** again and you get `202` and the same `Location`, with no second row and no
second event. Submit *different* bytes under the same `MsgId` and you get `409` carrying both
payload digests — that is a client defect and it is meant to be loud.

Other things to look at:

| What | Where |
|---|---|
| OpenAPI | <http://localhost:8080/swagger-ui.html> |
| Dead letters | <http://localhost:8080/v1/dlq> |
| Metrics | <http://localhost:8080/actuator/prometheus> |
| Traces | <http://localhost:16686> (Jaeger) |
| Which schemas this instance enforces | <http://localhost:8080/actuator/info> |

> **The demo stack trusts a key that is committed to this repository.** `docker-compose.yml` mounts
> `src/test/resources/pki/trust-anchors.pem` so the example above works out of the box. Anyone can
> sign a document that stack will accept. A real deployment mounts its own bundle, and the service
> refuses to start without one.

## Build and test

```bash
./mvnw -B verify
```

Integration tests run against **real** PostgreSQL and **real** Kafka via Testcontainers — H2 and
in-memory brokers are not used anywhere, because they hide the dialect, `jsonb` and `SKIP LOCKED`
behaviour this design depends on. The gate also runs Spotless, Checkstyle, SpotBugs and JaCoCo
(fails below 80% line coverage).

Two suites are excluded from the default gate because they need the compose stack:

```bash
./mvnw -B verify -Pdurability      # kills the app container mid-load
./mvnw -B gatling:test -Ploadtest  # the load test below
```

---

## How it works

```mermaid
flowchart LR
    corp["Corporate customer"] -->|"signed pain.001"| ingest

    subgraph app["payment-processor"]
        ingest["admission control<br/>hardened parse<br/>XSD validation<br/>signature + trust<br/>pacs.008 mapping"]
        relay["relay<br/>FOR UPDATE SKIP LOCKED"]
        sweeper["status sweeper"]
    end

    db[("PostgreSQL<br/>instruction + outbox + DLQ")]
    kafka["Kafka<br/>payments.pacs008.v1"]

    ingest -->|"one transaction"| db
    db --> relay --> kafka
    db --- sweeper
```

The whole design turns on one idea: **the instruction and its outbox rows commit together, and
nothing publishes inside that transaction.** A separate relay claims outbox rows with
`SELECT ... FOR UPDATE SKIP LOCKED`, publishes, and marks them sent. There is no code path in which
a database commit and a broker publish are expected to succeed or fail together.

The consequences are stated rather than hidden:

- **Delivery is at-least-once.** A crash between the broker acknowledgement and the marking commit
  republishes the event. Every consumer must deduplicate on `(msg_id, pmt_inf_id)`, which travel in
  the record key and headers.
- **Events are not ordered.** `SKIP LOCKED` trades global ordering for concurrent relay instances.
  Consumers must be order-independent, or run a single relay.

Full detail: [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md), including the failure-mode table.

### Decisions worth arguing about

Each of these is a place a competent engineer could reasonably have chosen otherwise, so each has an
ADR with its rejected alternatives:

| | |
|---|---|
| [0001](docs/adr/0001-transactional-outbox-for-publish-atomicity.md) | Transactional outbox, over 2PC and over an after-commit listener |
| [0002](docs/adr/0002-msgid-and-payload-digest-as-idempotency-key.md) | `GrpHdr/MsgId` plus a raw-bytes digest as the idempotency key |
| [0003](docs/adr/0003-kafka-over-activemq-artemis.md) | Kafka over Artemis, once the outbox has already paid for delivery semantics |
| [0004](docs/adr/0004-pkix-trust-anchors-from-a-mounted-pem-truststore.md) | Trust anchored in a mounted PEM bundle; signature validity and trust as two distinct checks |
| [0005](docs/adr/0005-single-hardened-parse-for-validate-verify-bind.md) | One hardened parse shared by validation, verification and binding |
| [0006](docs/adr/0006-signature-carried-in-supplementarydata-not-the-bah.md) | The signature lives in `SplmtryData/Envlp`, not in a Business Application Header |
| [0007](docs/adr/0007-synthesised-bank-side-fields-in-the-pacs008-mapping.md) | Which `pacs.008` fields are synthesised, and what happens when they cannot be |

### Errors

Every error is an RFC 9457 problem document. The distinctions are load-bearing:

| Status | `type` (suffix of `urn:iso20022-processor:problem:`) | Means |
|---|---|---|
| 400 | `malformed-xml` | Not well-formed, or contains a DTD or external entity |
| 400 | `xsd-validation-failed` | Carries **every** violation with its XPath, not just the first |
| 401 | `signature-missing` | No `ds:Signature` where one is read from |
| 401 | `signature-invalid` | The bytes do not match the signature |
| 401 | `certificate-untrusted` | The signature is **valid** — the issuer is not one we trust |
| 401 | `certificate-expired` | Chains correctly, but outside its validity window |
| 409 | `duplicate-message-id-payload-mismatch` | Same `MsgId`, different bytes. Both digests are returned |
| 413 | `payload-too-large` | Over the 1 MiB cap |
| 422 | `unmappable-instruction` | Schema-valid but cannot become a `pacs.008` (see ADR 0007) |
| 429 | `ingest-overloaded` | Admission control shed the request; `Retry-After` included |

`signature-invalid` and `certificate-untrusted` are never collapsed into one code. A
cryptographically perfect signature from an unknown issuer is not an authenticated message, and an
operator seeing one of these reaches for the client while the other means checking the truststore.

---

## Load test

### Results

Run it yourself:

```bash
docker compose up -d --build
./scripts/cold-start.sh
LOAD_RATE=150 LOAD_DURATION=60 ./scripts/loadtest.sh
```

Measured on **2026-08-19**, on a **2-logical-CPU** Windows host running Docker Desktop, with the
application, PostgreSQL, Kafka, Jaeger **and the load generator all sharing those two cores**:

| Run | Offered | Achieved | p50 | p95 | p99 | Errors | Publish-lag p99 | Notes |
|---|---:|---:|---:|---:|---:|---:|---:|---|
| A | 150 req/s | **133 req/s** | 9 ms | 49 ms | **176 ms** | **0** | not measured | Meets the p99 < 200 ms ingest target |
| B | 150 req/s | 130 req/s | 56 ms | 1,686 ms | 4,009 ms | 179 × `429` | **153 s** | Same offered rate as A, on a busier host; the run where publish lag was measured |
| C | 300 req/s | 266 req/s | 80 ms | 941 ms | 1,680 ms | 517 × `429` | not measured | Saturated; admission control sheds |
| D | 150 req/s | 133 req/s | 34 ms | 4,223 ms | 7,219 ms | 682 × `429` | **30.2 s** | Same code as B **except** the relay now pipelines its sends (T019) |

Runs A and B offered the same rate and got materially different ingest latencies. That is not noise
to be averaged away: A ran on an otherwise-quiet host, B after a long session with more containers
and warm caches competing for the same two cores. On a machine this small the measurement
environment moves more than the code does, which is itself the most useful thing these numbers say.

Publish lag is `created_at` → `sent_at` per event, computed by the database over run B's 19,906
events. It is read from the same values the `payments.outbox.publish_lag` timer records; the exact
percentile is taken in SQL rather than interpolated from histogram buckets.

### Publish lag: 153 s → 30.2 s, and the target is still missed

`ARCHITECTURE.md` §7 targets a p99 publish lag under 2 s.

Run B measured **153 s**. The cause was in the relay: it awaited **each** `send()` before starting
the next, so every record paid a full `acks=all` round trip in series and the producer's own batching
never had a second record to work with. The producer's own accounting said so exactly —
`records-per-request-avg` was **1.00**.

The relay now issues every send in a batch before awaiting any of them (T019). Measured against a
sequential baseline timed in the same test run on the same host:

| | Sequential | Pipelined |
|---|---:|---:|
| Throughput | 64 events/s | **488 events/s** |
| `records-per-request-avg` | 1.00 | **3.83** |

Run D re-measures end to end: **publish lag p99 30.2 s**, down 5× from 153 s over 18,900 events.

**The 2 s target is still missed, by about 15×, and it stays as written.** What changed is where the
constraint lives. The relay in isolation now moves 488 events/s against roughly 252/s being created,
so the publish mechanism is no longer the bottleneck; what remains is two cores shared between ingest
and the relay, and run D's own ingest numbers show it — p99 rose to 7.2 s with 682 requests shed,
against 176 ms and zero on the quiet host of run A. The relay is only fast when something else is not
using the CPU.

The lag profile is also flat (p50 29.0 s, p99 30.2 s): almost every event waited about the same,
which is the signature of a backlog that formed during the ramp and drained at a steady rate rather
than of individual slow publishes. On a host where the relay is not fighting ingest for cores — or
with relay instances deployed separately, which `SKIP LOCKED` already permits — this number should
fall much further. That is untested here and is not claimed.

### The 500 req/s target was not met, and here is why

`ARCHITECTURE.md` §7 sets 500 req/s at p99 < 200 ms **on a single instance limited to 4 vCPU**, with
the database and broker elsewhere. That is not the machine above. Rather than restate the target to
match what this laptop happened to do, the measured numbers are published as they came out:

- **Two cores, shared five ways.** Ingest is CPU-bound — a hardened DOM parse, XSD validation and an
  RSA-2048 signature verification per request (ADR 0005) — and it is competing with PostgreSQL,
  Kafka, Jaeger and a Gatling JVM that is itself doing real work. There is no headroom to measure a
  4-vCPU target on a 2-vCPU host.
- **At 300 req/s the service degrades exactly as designed.** It did not fall over, thrash, or start
  timing out: 517 requests were shed with `429` and `Retry-After` while the rest were still served,
  and the p99 for the accepted ones stayed bounded. That is admission control doing its job, and it
  is a more useful result than a number that happened to hit a target.
- **The shape is right.** At 133 req/s the distribution is tight — p50 9 ms, p99 176 ms, zero errors
  — which says the per-request cost is small and the ceiling here is core count, not a lock, a pool
  or a queue. Whether 4 dedicated vCPU reaches 500 req/s is untested and this README will not claim
  it does.

### What the load test does, and one mistake worth recording

Every request carries a **distinct** `MsgId` with a **fresh signature**. Reusing payloads would turn
most of the run into idempotent replays, which skip the outbox insert and would flatter the numbers
by measuring the cheaper path.

The first version signed inside the request body callback. Gatling evaluates that on its Netty
event-loop threads, so RSA signing serialised the whole injector and the run reported **42 req/s
with zero `429`s** — the tell-tale shape of a saturated *load generator*, not a saturated server.
Payloads are now signed in parallel before the first request. A second, smaller version of the same
mistake: `Pain001Signer` reloaded the PKCS12 keystore on every call, and PBE key derivation is
deliberately slow — caching it took pre-signing from 18 ms to 6.7 ms per document.

A load test that measures its own driver is worse than no load test, because it produces a number.


---

## Durability under `docker kill`

```bash
docker compose up -d --build
./mvnw -B verify -Pdurability
```

Measured on **2026-08-19**:

```
durability: 253 acknowledged, 378 unanswered, 254 stored, 0 lost, 0 partial
```

253 instructions had been acknowledged with `202` before the kill; every one of them came back
complete. 254 were stored — the extra one is an unanswered request whose transaction had committed
before the process died, which is exactly the outcome the second assertion permits. **Nothing was
lost and nothing was half-written.**

The harness drives sustained ingest, sends **`SIGKILL`** to the application container mid-flight
(asserting exit code 137, so it cannot accidentally measure a graceful shutdown), restarts it, and
then checks **per `MsgId`** — never in aggregate — that:

1. every instruction that received a `202` is present with its **complete** set of outbox rows;
2. every request that got no answer is either fully applied or entirely absent, never partial.

An aggregate assertion would pass while one instruction sat half-written, which is precisely the
corruption being looked for.

This cannot be a `@SpringBootTest`: an in-JVM test cannot kill the JVM it runs in, and closing a
context unwinds cleanly and proves nothing.

---

## Out of scope

Said plainly, because scope honesty is worth more than a longer feature list:

- Real bank connectivity, SWIFT integration, settlement, FX, ledger accounting, any UI.
- The downstream `pacs.008` consumer. This project publishes; it does not clear.
- `pacs.002` status reports and `camt` reporting back to the customer.
- **Certificate revocation checking (CRL/OCSP).** The largest accepted gap — ADR 0004 says why.
- Encryption at rest, retention, and erasure. `raw_payload` holds customer PII indefinitely.
- Authorisation. The read endpoints are unauthenticated; trust is established by the message
  signature on the write path only.
- DLQ replay. The dead-letter queue is observable and diagnosable, not re-drivable.
- Ordering guarantees across `pacs.008` events.

## Schema provenance — read this before relying on validation

`iso20022.org` was **unreachable** from the environment this was built in, so the shipped XSDs come
from third-party mirrors and the ISO 20022 terms of use have **not** been read at the primary
source. [`src/main/resources/xsd/NOTICE.md`](src/main/resources/xsd/NOTICE.md) records the exact
URLs, digests and what must be done before this is used for anything beyond local development. A
build-time test fails if either schema drifts from its recorded digest.
