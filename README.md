# ISO 20022 Payment Processor

[![CI](https://github.com/ZurabVanishvili/iso20022-payment-processor/actions/workflows/verify.yml/badge.svg)](https://github.com/ZurabVanishvili/iso20022-payment-processor/actions/workflows/verify.yml)

A corporate customer POSTs a digitally signed ISO 20022 `pain.001` payment initiation. The service
must authenticate it, store it exactly once no matter how many times the client retries, and then get
one `pacs.008` credit-transfer event per payment batch to the interbank clearing side — surviving its
own crash, a dead broker and duplicate delivery on the way. That is the whole engineering problem, and
almost all of the interesting design is in the word **and**: a database commit and a broker publish
cannot be made atomic, so the system is built so that nothing ever needs them to be.

---

## Why this project exists

This is a **reference implementation**, built entirely from public specifications, to show how the
hard parts of payment-message ingestion and reliable event publication are actually done: XML
signature verification that is not fooled by wrapping, PKIX trust that is a separate decision from
signature validity, idempotency that survives concurrent retries, and a transactional outbox whose
guarantees are stated rather than hoped for.

**It is not a banking product.** It does not connect to any payment network, it does not clear or
settle anything, and it implements a deliberate subset of ISO 20022 — one message pair, `pain.001.001.09`
in and `pacs.008.001.09` out. Every performance number in it was measured on one small laptop and is
published with the target it missed. See [Known limitations](#known-limitations), which is the section
worth reading first if you are here to judge the engineering rather than the feature list.

## Architecture

```mermaid
flowchart TB
    client["Corporate customer"]

    subgraph app["payment-processor  (Spring Boot, Java 21)"]
        direction TB
        admit["admission control<br/><i>bounded semaphore → 429</i>"]
        parse["hardened XML parse<br/><i>one DOM, no DTD, no entities</i>"]
        xsd["XSD validation<br/><i>pain.001.001.09</i>"]
        dsig["XMLDSig verification<br/><i>signature matches KeyInfo cert?</i>"]
        pkix["PKIX trust validation<br/><i>is that cert one we trust?</i>"]
        map["pacs.008 mapping<br/><i>unmappable → 422, nothing written</i>"]

        subgraph tx1["TRANSACTION 1 — ingest, in InstructionRecorder"]
            direction TB
            write["INSERT payment_instruction ON CONFLICT DO NOTHING<br/>INSERT status history<br/>INSERT payment_outbox, one per PmtInf"]
        end

        subgraph tx2["TRANSACTION 2 — relay, OutboxPublisher every 200 ms"]
            direction TB
            claim["SELECT ... FOR UPDATE SKIP LOCKED<br/>then publish every record and await all<br/>then UPDATE status = SENT"]
        end

        subgraph tx3["TRANSACTION 3 — terminal status sweeper, every 1 s"]
            direction TB
            sweep["count SENT + dead-lettered vs nb_of_pmt_inf<br/>then guarded UPDATE out of ACCEPTED"]
        end
    end

    db[("PostgreSQL<br/>payment_instruction<br/>payment_outbox<br/>payment_dead_letter")]
    kafka["Kafka<br/><b>payments.pacs008.v1</b><br/>key = msg_id"]
    consumer["clearing consumer<br/><i>out of scope</i>"]

    client -->|"signed pain.001 XML"| admit
    admit --> parse --> xsd --> dsig --> pkix --> map --> write
    write -->|"one COMMIT"| db
    db --> claim
    claim -->|"pacs.008.001.09"| kafka
    kafka -.-> consumer
    db --- sweep
    client -->|"GET status by MsgId"| db

    style tx1 fill:#e8f0fe,stroke:#4285f4
    style tx2 fill:#fde8e8,stroke:#ea4335
    style tx3 fill:#e8f5e9,stroke:#34a853
```

**The three transaction boundaries are the architecture.** Everything else is detail:

- **Transaction 1** writes the instruction *and* its outbox rows and nothing else. It never publishes.
- **Transaction 2** claims outbox rows, publishes, and marks them sent. It never touches instructions.
- **Transaction 3** decides when an instruction is finished, from committed counts only.

There is no code path in which a database commit and a broker publish are expected to succeed or fail
together. Full detail, including the failure-mode table: [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).

## Request lifecycle

What happens between `curl` and `202`:

1. **Admission control** takes a permit from a bounded semaphore. None free within 50 ms → `429` with
   `Retry-After`. Virtual threads make *blocking* cheap; they do nothing for RSA verification, and an
   unbounded number of requests on a CPU-bound path is a pile-up, not throughput.
2. **The body is read with a hard 1 MiB cap**, streamed and abandoned if it exceeds it — never
   buffered whole and measured afterwards.
3. **The raw bytes are hashed** (SHA-256) *before* parsing, so the idempotency key is a property of
   what the client sent rather than of our parser.
4. **One hardened parse** into a DOM. No DTD, no external entities, no XInclude, recoverable errors
   made fatal.
5. **That DOM is validated** against the `pain.001.001.09` XSD. Every violation is reported with its
   XPath, not just the first.
6. **That same DOM's signature is verified** — located by exact path, exactly one `ds:Signature` in
   the whole document, covering the whole document.
7. **The certificate chain from `KeyInfo` is validated with PKIX** against mounted trust anchors. This
   is a *separate* step with a *separate* error code, because step 6 succeeding proves only that
   someone owns a private key.
8. **That same DOM is bound** to JAXB objects. No re-parse anywhere in 4–8, so the tree that was
   verified cannot differ from the tree that is acted upon.
9. **The `pacs.008` documents are rendered once.** A schema-valid `pain.001` can still be unmappable
   (`pacs.008` requires `Cdtr`/`CdtrAgt`, which `pain.001` makes optional) → `422`, nothing written,
   while the client is still listening.
10. **One transaction** writes the instruction row, a status-history row and one outbox row per
    `PmtInf`, each carrying its rendered `pacs.008`. Commit.
11. **`202 Accepted`** with `Location` and `X-Correlation-Id`. `202` means *committed*, not published —
    and that distinction is the point of the next section.

## Reliability model

**Delivery is at-least-once, end to end. It is not exactly-once, and no part of this system claims to
be.** Here is exactly where each guarantee comes from.

| Mechanism | What it gives you |
|---|---|
| `payment_instruction` PRIMARY KEY `(msg_id)` + `ON CONFLICT DO NOTHING` | One row per `MsgId`, decided by the database in one statement — never a `SELECT` then an `INSERT` |
| `payload_sha256` compared on conflict | Tells a **retry** (identical bytes → `202`, original `Location`, nothing written) from a **collision** (different bytes → `409` carrying both digests). `MsgId` alone cannot |
| `payment_outbox` UNIQUE `(msg_id, pmt_inf_id)` + `ON CONFLICT DO NOTHING` | A replayed ingest emits no second event. Without it, a client retry racing the original sends a duplicate payment instruction to clearing |
| One transaction for instruction + history + outbox rows | No state exists in which an accepted instruction is missing its events. Proved by SIGKILL, not by argument |
| `SELECT … FOR UPDATE SKIP LOCKED` | N relay instances, no leader election, no lock contention. A row locked by one is *invisible* to the others rather than blocking them |
| **Publish, then mark** — in that order, inside the claim transaction | A crash between the two rolls back the mark, releases the lock, and the row is claimed and published again |
| Exponential backoff (1 s → 60 s capped), failure **committed** not rolled back | A rollback would discard the attempt count with it and a broken row would spin at scheduler speed |
| Dead-letter after 5 attempts, moved and **deleted** from the outbox in one transaction | A message that can never succeed stops competing with healthy traffic for every batch |
| Terminal status from committed counts in a separate transaction | Survives dead-letter deletion and two relays holding different rows of the same instruction |

### The duplicate window, stated plainly

Publish-then-mark means there is a window — broker acknowledged, marking commit not yet durable — in
which a process death causes the event to be published **twice**. That is deliberate. The other
ordering, mark-then-publish, loses the event entirely, and a payment that silently never reached
clearing is far worse than one that arrived twice carrying the keys needed to recognise it.

So: **every consumer must deduplicate on `(msg_id, pmt_inf_id)`.** Both travel in the record key and
in Kafka headers precisely so a consumer can do that without unmarshalling an ISO 20022 document
first. `acks=all` plus producer idempotence *bounds* the duplicate rate; it does not change the
contract.

This is not a claim in a document. `CrashBetweenPublishAndMarkTest` publishes a real record to a real
broker, discards the marking commit exactly as a killed process would, runs the next poll, and asserts
that two records arrive carrying the same deduplication key.

**Events are also not ordered.** `SKIP LOCKED` trades global ordering for concurrent relays.
Consumers must be order-independent, or you run a single relay.

## Security model

Four checks, deliberately distinct, in this order — cheapest and most structural first, so hostile
input never reaches the cryptographic code with an arbitrary shape.

**1. Hardened XML parsing (XXE and entity expansion).** `FEATURE_SECURE_PROCESSING`,
`disallow-doctype-decl`, external general and parameter entities off, `ACCESS_EXTERNAL_DTD` and
`ACCESS_EXTERNAL_SCHEMA` set to "no protocol permitted", XInclude off, plus an `EntityResolver` that
throws and an `ErrorHandler` that makes recoverable errors fatal. Because **no DTD is permitted at
all**, billion-laughs is unreachable rather than merely bounded. The feature list is held as a
constant that both the parser and its test read, so a test cannot pass by re-listing what it checks.

**2. XSD validation.** Against a pre-compiled, shared, thread-safe `Schema` (a per-request `Validator`,
because `Validator` is not thread-safe). Establishes structure before any crypto runs. All violations
are collected with XPaths.

**3. XMLDSig verification.** `org.jcp.xml.dsig.secureValidation` is set explicitly rather than left to
a JDK default. The signature is found by **exact path** (`Document/CstmrCdtTrfInitn/SplmtryData/Envlp`)
and never by searching the tree — searching is what makes **signature wrapping** possible. Counted
across the *whole* document: two `ds:Signature` elements is a rejection, not a choice. Exactly one
reference with `URI=""` is required, so a signature cannot cover a chosen subtree while the rest goes
unsigned.

**4. PKIX trust validation.** The certificate arrives in `KeyInfo`, supplied by the same untrusted
party that supplied the document. Verifying the signature against it proves possession of a private
key and **nothing about who holds it** — an attacker generates a keypair in a second. Only this step
turns a valid signature into an authenticated message: the chain must build to an anchor in a mounted
PEM bundle. A self-signed root in `KeyInfo` is stripped, not rejected. Validity in time is checked
first and reported separately.

**Signature validity and certificate trust are never collapsed into one error code.** A
cryptographically perfect signature from an unknown issuer gets `certificate-untrusted`, not
`signature-invalid`, because an operator seeing one reaches for the client and the other means looking
at the truststore. If the trust bundle is missing or empty the service **refuses to start** — an empty
trust set would reject every message with a client-fault error code.

Threat model, including accepted residual risk: [docs/THREAT_MODEL.md](docs/THREAT_MODEL.md).

### Errors

Every error is an RFC 9457 problem document. Nothing derived from an exception's class, cause or stack
reaches the wire.

| Status | `type` (suffix of `urn:iso20022-processor:problem:`) | Means |
|---|---|---|
| 400 | `malformed-xml` | Not well-formed, or contains a DTD or external entity |
| 400 | `xsd-validation-failed` | Carries **every** violation with its XPath, not just the first |
| 400 | `invalid-request` | A path or query parameter failed Bean Validation at the boundary |
| 401 | `signature-missing` | No `ds:Signature`, or not at the one place one is read from |
| 401 | `signature-invalid` | The bytes do not match the signature |
| 401 | `certificate-untrusted` | The signature is **valid** — the issuer is not one we trust |
| 401 | `certificate-expired` | Chains correctly, but outside its validity window |
| 404 | `instruction-not-found` | No instruction with that `MsgId` |
| 409 | `duplicate-message-id-payload-mismatch` | Same `MsgId`, different bytes. Both digests are returned |
| 413 | `payload-too-large` | Over the 1 MiB cap. With `Expect: 100-continue` the refusal arrives **before** the body is sent, so an oversized request uploads nothing |
| 422 | `unmappable-instruction` | Schema-valid but cannot become a `pacs.008` (ADR 0007) |
| 429 | `ingest-overloaded` | Admission control shed the request; `Retry-After` included |
| 500 | `internal-error` | A defect in this service. Nothing from the exception reaches the wire; the `X-Correlation-Id` on the response ties it to the log line that has the stack |
| 503 | `storage-unavailable` | The database could not be reached. **No `202` is ever returned for an instruction that did not commit**, so retrying is free |

## Concurrency

Three places where two things genuinely race, and what resolves each:

**Two clients submitting the same `MsgId` at once.** One `INSERT … ON CONFLICT DO NOTHING` wins, the
other takes the conflict branch and compares digests. Both callers get an answer that is correct for
what they sent. There is no application-level lock and no check-then-act window, because the decision
is one statement.

**Two relay instances draining the outbox.** `FOR UPDATE SKIP LOCKED` is the whole answer. Plain
`FOR UPDATE` would make instance B *wait* on rows instance A holds, serialising the relay and making a
second instance pure cost. `SKIP LOCKED` makes those rows *invisible* to B instead, so instances add
throughput and one slow row stalls nothing behind it — and no leader election is needed, because two
relays can never hold the same row. The claim is `ORDER BY id`, so relay-versus-relay deadlock is not
reachable. The exact SQL is a constant that a test asserts on, because dropping `SKIP LOCKED` in a
refactor would leave every functional test green while quietly serialising the system.

**Two sweepers deciding one instruction is finished.** `SKIP LOCKED` again on the claim, and then a
*guarded* `UPDATE … WHERE status = 'ACCEPTED'`: a history row is appended only if that update affected
one row. The loser re-evaluates its `WHERE` clause, matches zero rows, and appends nothing. That is
what makes the sweep idempotent without a unique constraint that would turn a benign re-run into an
error someone has to catch and ignore.

The relay holds a database transaction across the Kafka publish. That is the one deliberate coupling
in the design, it is bounded three ways, and one first-poll case where those bounds are **not** enough
was measured and is documented rather than hidden:
[ADR 0008](docs/adr/0008-claim-transaction-held-across-the-kafka-publish.md).

## Testing strategy

154 tests, 152 of them in the default gate. **Integration tests run against real PostgreSQL and real
Kafka via Testcontainers.** H2 and
in-memory brokers are not used anywhere, because this design depends on `ON CONFLICT DO NOTHING`,
`FOR UPDATE SKIP LOCKED`, `jsonb` and `bytea` behaviour that a substitute does not reproduce — a green
suite against H2 would be evidence of nothing.

| Test level | What is verified |
|---|---|
| **Unit** | backoff arithmetic, the `pacs.008` mapping table, admission-control permit accounting, XSD violation collection |
| **Integration** | real PostgreSQL and Kafka: idempotency constraints, transaction boundaries, the full HTTP pipeline, RFC 9457 shapes |
| **Concurrency** | two relay publishers over one outbox; two sweepers racing one instruction; 20 simultaneous identical submissions |
| **Security** | XXE, billion laughs, any DTD at all, tampered content, misplaced signature, two signatures, partial-document reference, untrusted issuer, expired certificate |
| **Failure** | crash between broker ACK and DB mark; retry with backoff; DLQ after exhaustion; poison row not blocking its batch; database outage → `503` |
| **Observability** | correlation id across the broker boundary, one JSON log object per line, a counter on every failure path, no PII in any metric tag |
| **Durability** | `SIGKILL` mid-load: nothing lost, nothing half-written, asserted per `MsgId` |
| **Performance** | ingest latency and throughput, publish lag, relay batching |

The full claim-to-test map — every property this README asserts, next to the test that fails if it
stops being true — plus the known test gaps: [docs/testing.md](docs/testing.md).

## Performance

**These are engineering benchmarks on one laptop, not production SLAs.** Measured on a **2-logical-CPU**
Windows host running Docker Desktop with the application, PostgreSQL, Kafka, Jaeger **and the load
generator all sharing those two cores**. p95/p99 are percentiles over individual request latencies
within a run; `429` responses are counted as errors even though shedding load is correct behaviour.

| Run | Offered | Achieved | p50 | p95 | p99 | Errors | Publish-lag p99 |
|---|---:|---:|---:|---:|---:|---:|---:|
| A | 150 req/s | **133 req/s** | 9 ms | 49 ms | **176 ms** | **0** | not measured |
| C | 300 req/s | 266 req/s | 80 ms | 941 ms | 1,680 ms | 517 × `429` | not measured |
| D | 150 req/s | 133 req/s | 34 ms | 4,223 ms | 7,219 ms | 682 × `429` | **30.2 s** |

Publish lag is `created_at` → `sent_at` per event, computed **by the database** over every row in the
run — the same values the `payments.outbox.publish_lag` timer records.

**Targets currently met:** ingest latency (p99 176 ms against a 200 ms target, zero errors, run A);
durability under `docker kill`; 89 % line coverage (998 of 1,123) against an 80 % floor.

**Graceful degradation under overload is no longer claimed.** Run C shed cleanly with `429` at
300 req/s, and that measurement stands — but a re-run on 2026-09-01 at only 150 req/s, on a busier
host, did not degrade: it **wedged**, with all 20 pool connections held by ingest transactions sitting
`idle in transaction` for sixteen minutes and 236 threads queued behind them. The process never
recovered. That is a real defect and it is tracked as **T033**, not smoothed over; see
[docs/performance.md](docs/performance.md).

**Targets currently missed, and left as written:** 500 req/s (reached 133 on two shared cores, and
untested on the 4 dedicated vCPU the target assumes); publish-lag p99 under 2 s (**30.2 s**, improved
5× from 153 s once the relay stopped awaiting each send in turn, but still ~15× over); relay throughput
1,000 events/s (**488**); 30 s cold start (**median 33 s** over three runs).

**Likely bottlenecks:** core count, not a lock or a pool. Ingest is CPU-bound — a DOM parse, XSD
validation and an RSA-2048 verification per request — and at 133 req/s the distribution is tight
(p50 9 ms), which is the signature of a small per-request cost against too few cores. The relay in
isolation moves 488 events/s against ~252/s being created, so the publish mechanism is no longer the
constraint; two cores shared between ingest and the relay is.

Method, every run, the cold-start re-measurement, the durability output, **and the two load-test
mistakes worth recording** — including the version that measured its own driver and reported a
confident 42 req/s: [docs/performance.md](docs/performance.md).

## Quick start

You need Docker and `curl`. Nothing else.

```bash
docker compose up -d --build --wait
```

That one command brings up the application, PostgreSQL, Kafka (KRaft, no ZooKeeper) and Jaeger, and
returns only once every container reports healthy. First run builds the image, so allow a few minutes;
after that it is well under a minute.

> If port 8080 or 5432 is taken on your machine, `export APP_PORT=18080 DB_PORT=55432` first — every
> command here and both scripts honour it. That is how these commands were verified, because 8080
> belongs to something else on the build host.

To build and test from source (JDK 21 and a working Docker daemon; the Maven wrapper is committed):

```bash
./mvnw -B verify
```

That is the full gate: unit, integration, concurrency, security and observability tests, then Spotless,
Checkstyle, SpotBugs and JaCoCo (which fails below 80 % line coverage). It is exactly what CI runs.

Two suites are excluded from the default gate because they need the compose stack up and take minutes:

```bash
./mvnw -B verify -Pdurability      # SIGKILLs the app container mid-load
./mvnw -B gatling:test -Ploadtest  # the load test behind the numbers above
```

> **The demo stack trusts a private key that is committed to this repository.** `docker-compose.yml`
> mounts `src/test/resources/pki/trust-anchors.pem` so the example below works out of the box, which
> means anyone can sign a document this stack accepts. A real deployment mounts its own bundle, and the
> service refuses to start without one.

## Example request

Submit the committed signed example:

```bash
curl -i -X POST http://localhost:8080/v1/payments/instructions \
  -H 'Content-Type: application/xml' \
  --data-binary @src/test/resources/fixtures/pain001/signed-example.xml
```

```
HTTP/1.1 202 Accepted
Location: /v1/payments/instructions/DEMO-0001
X-Correlation-Id: d8290715-3abe-4e21-82c4-4fdcee8d2f3a
```

Ask what happened to it:

```bash
curl -s http://localhost:8080/v1/payments/instructions/DEMO-0001
```

```json
{
  "msgId": "DEMO-0001",
  "status": "ACCEPTED",
  "receivedAt": "2026-08-27T14:12:07.447320Z",
  "nbOfTxs": 3,
  "nbOfPmtInf": 2,
  "ctrlSum": 1350.00000,
  "signerSubjectDn": "CN=TEST-ONLY-DO-NOT-USE-IN-PRODUCTION Signer,OU=...,O=Nobody,C=XX",
  "history": [
    { "fromStatus": null, "toStatus": "ACCEPTED", "occurredAt": "...", "correlationId": "..." }
  ]
}
```

Ask again a second later and `status` is `PUBLISHED`, with a second history entry: the relay has
picked the outbox rows up and the sweeper has seen every one of them reach the broker. That gap is the
design, not a delay to apologise for — the `202` means *committed*, not *published*. Measured on a
genuinely cold stack, the first event's outbox-to-broker lag is **0.146 s**; it used to be 46 s,
because the first relay poll built the Kafka client inside its own transaction. What that cost, how
it was found and why it is fixed the way it is:
[ADR 0008](docs/adr/0008-claim-transaction-held-across-the-kafka-publish.md).

Note what is **not** in that response: no payload, no account identifier, no debtor or creditor name.
The status projection drops PII *in the type*, so no future endpoint can leak it by reusing the record.

Submit **the same bytes** again and you get `202` with the same `Location`, no second row and no second
event. Submit *different* bytes under the same `MsgId` and you get `409` carrying both payload digests
— a client defect, made loud.

Other things to look at while it is running:

| What | Where |
|---|---|
| OpenAPI | <http://localhost:8080/swagger-ui.html> |
| Dead letters | <http://localhost:8080/v1/dlq> |
| Metrics | <http://localhost:8080/actuator/prometheus> |
| Traces | <http://localhost:16686> (Jaeger) |
| Which schemas this instance enforces | <http://localhost:8080/actuator/info> |

When you are done:

```bash
docker compose down
```

## Important engineering decisions

Nine decisions where a competent engineer could reasonably have chosen otherwise. Each ADR states its
context, the decision, the consequences, and the **alternatives that were rejected and why** — indexed
with one-sentence summaries in [docs/adr/README.md](docs/adr/README.md).

- [**Why a PostgreSQL transactional outbox**](docs/adr/0001-transactional-outbox-for-publish-atomicity.md) — and why not 2PC, and why not the far more common after-commit listener
- [**Why at-least-once instead of claiming exactly-once**](docs/adr/0001-transactional-outbox-for-publish-atomicity.md) — the same ADR, because the honest guarantee is a consequence of the outbox rather than a separate choice
- [**Why `MsgId` plus a payload digest, not `MsgId` alone**](docs/adr/0002-msgid-and-payload-digest-as-idempotency-key.md) — one cannot distinguish a retry from a reused reference
- [**Why Kafka over ActiveMQ Artemis**](docs/adr/0003-kafka-over-activemq-artemis.md) — once the outbox has paid for delivery semantics, the comparison is about consumer replay and cold start, not guarantees
- [**The XML signature trust model**](docs/adr/0004-pkix-trust-anchors-from-a-mounted-pem-truststore.md) — why signature validity and certificate trust are two checks with two error codes, and why revocation checking is the largest accepted gap
- [**Why one hardened parse, not three**](docs/adr/0005-single-hardened-parse-for-validate-verify-bind.md) — two fewer hardening surfaces, and no time-of-check/time-of-use gap for a wrapping attack
- [**Where the signature lives, and why it is not a BAH**](docs/adr/0006-signature-carried-in-supplementarydata-not-the-bah.md) — `pain.001` has no `Sgntr` element, and what this choice costs in interoperability
- [**Which `pacs.008` fields are synthesised**](docs/adr/0007-synthesised-bank-side-fields-in-the-pacs008-mapping.md) — customer-to-bank in, bank-to-bank out, and why `422` at the boundary beats a dead letter later
- [**Why the relay holds its transaction across the Kafka publish**](docs/adr/0008-claim-transaction-held-across-the-kafka-publish.md) — the one deliberate coupling, its three bounds, the measured case where they are not enough, and why the textbook refactor is still the wrong change here
- [**Why the JPA starter stays although nothing uses it**](docs/adr/0009-keeping-jpa-for-the-transaction-manager-with-no-entities.md) — there is no `@Entity`, so `ddl-auto=validate` guards nothing; what actually guards the schema, and why the obvious cleanup is the wrong trade

## Known limitations

Said plainly, because scope honesty is worth more than a longer feature list.

- **This is a portfolio and reference implementation, not a production system.** No real bank
  connectivity, no SWIFT integration, no settlement, no FX, no ledger accounting, no UI.
- **A deliberate subset of ISO 20022.** One message pair: `pain.001.001.09` in, `pacs.008.001.09` out.
  No `pacs.002` status reports, no `camt` reporting back to the customer. No claim of full coverage.
- **Not all performance targets are met.** 500 req/s, publish-lag p99 under 2 s, relay throughput
  1,000 events/s and the 30 s cold start are all currently missed. The numbers are published as
  measured and the targets have not been rewritten to match the hardware.
- **No certificate revocation checking (CRL/OCSP).** The largest accepted security gap; ADR 0004 says
  why and what the residual risk is.
- **`raw_payload` stores customer PII indefinitely.** It is never logged and never returned by any
  endpoint, but there is no encryption at rest, no retention policy and no erasure path.
- **The read endpoints are unauthenticated.** Trust is established by the message signature on the
  write path only. There is no per-record access control and no notion of one submitter reading
  another's instruction.
- **The DLQ is observable, not re-drivable.** You can diagnose a dead-lettered event; you cannot replay
  it from the API.
- **No ordering guarantee across `pacs.008` events**, by design.
- **The shipped XSDs come from third-party mirrors.** `iso20022.org` was unreachable from the build
  environment, so the ISO 20022 terms of use have not been read at the primary source.
  [`src/main/resources/xsd/NOTICE.md`](src/main/resources/xsd/NOTICE.md) records the exact URLs and
  digests, and a build-time test fails if either schema drifts from its recorded digest. **Read that
  before relying on the validation for anything beyond local development.**

## Repository map

| Looking for | Go to |
|---|---|
| **Ingestion** — endpoint, admission control, hardened parse, XSD validation | [`src/main/java/dev/payments/iso20022/ingest/`](src/main/java/dev/payments/iso20022/ingest/) |
| **Security** — XMLDSig core validation, PKIX trust | [`src/main/java/dev/payments/iso20022/signature/`](src/main/java/dev/payments/iso20022/signature/) |
| **The one ingest transaction** | [`ingest/InstructionRecorder.java`](src/main/java/dev/payments/iso20022/ingest/InstructionRecorder.java) |
| **Outbox** — claim SQL, relay, publisher, DLQ, `pacs.008` mapper | [`src/main/java/dev/payments/iso20022/outbox/`](src/main/java/dev/payments/iso20022/outbox/) |
| **The `SKIP LOCKED` claim itself** | [`outbox/OutboxRepository.java`](src/main/java/dev/payments/iso20022/outbox/OutboxRepository.java) |
| **Persistence** — instruction rows, status machine, sweeper, status endpoint | [`src/main/java/dev/payments/iso20022/instruction/`](src/main/java/dev/payments/iso20022/instruction/) |
| **Schema** — Flyway migrations, the only owner of DDL | [`src/main/resources/db/migration/`](src/main/resources/db/migration/) |
| **Error taxonomy** — RFC 9457 problem types and the advice that emits them | [`src/main/java/dev/payments/iso20022/api/`](src/main/java/dev/payments/iso20022/api/) |
| **Observability** — correlation id, metrics, queue-depth gauges | [`src/main/java/dev/payments/iso20022/observability/`](src/main/java/dev/payments/iso20022/observability/) |
| **Tests** — mirrors the main packages, plus `support/` for the signer and Testcontainers bases | [`src/test/java/dev/payments/iso20022/`](src/test/java/dev/payments/iso20022/) |
| **ADRs** — indexed, one sentence each | [`docs/adr/README.md`](docs/adr/README.md) |
| **Architecture** — data flow, data model, failure-mode table, non-functional targets | [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) |
| **Testing** — claim-to-test map, determinism notes, known gaps | [`docs/testing.md`](docs/testing.md) |
| **Security** — threat model and accepted residual risk | [`docs/THREAT_MODEL.md`](docs/THREAT_MODEL.md) |
| **Performance** — method, every run, cold start, durability | [`docs/performance.md`](docs/performance.md) |
| **CI** — the workflow behind the badge | [`.github/workflows/verify.yml`](.github/workflows/verify.yml) |
| **Backlog and build log** — every open defect, and how the repo got here | [`TASKS.md`](TASKS.md), [`PROGRESS.md`](PROGRESS.md) |
