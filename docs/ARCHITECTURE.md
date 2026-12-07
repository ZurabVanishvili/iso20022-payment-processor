# Architecture — ISO 20022 Payment Processor

## 1. Problem statement

A corporate customer submits a signed payment initiation instruction to its bank and must receive
a definitive accept-or-reject answer, under the guarantee that resubmitting the same instruction
never causes the same money to move twice. Once an instruction is accepted, every payment batch it
contains must eventually be handed to the interbank clearing side exactly as instructed, even if
the receiving system crashes, the clearing side is unavailable, or the customer's client retries.
The bank must be able to answer, at any time and for any instruction reference the customer holds,
what state that instruction is in and how it reached that state.

## 2. Context diagram

```mermaid
flowchart LR
    corp["Corporate customer<br/>signs and submits pain.001"]
    ca["Certification authority<br/>issues signing certificates"]
    ops["Operator<br/>inspects DLQ, replays"]

    subgraph sys["ISO 20022 Payment Processor"]
        app["payment-processor"]
    end

    db[("PostgreSQL<br/>instructions, outbox, DLQ")]
    broker["Kafka<br/>payments.pacs008.v1"]
    clearing["Downstream clearing consumer<br/>out of scope"]
    tracing["Jaeger<br/>traces and spans"]

    corp -->|"POST /v1/payments/instructions (XML)"| app
    corp -->|"GET /v1/payments/instructions/{msgId}"| app
    ops -->|"GET /v1/dlq"| app
    ca -.->|"trust anchors, PEM, mounted at boot"| app
    app --> db
    app -->|"pacs.008.001.09"| broker
    broker --> clearing
    app -->|"OTLP"| tracing
```

The certification authority is a configuration-time actor only: the service loads trust anchors at
startup and performs no runtime call to it. Revocation checking is out of scope (§8).

## 3. Component diagram

Packages are by feature. Arrows point in the direction of compile-time dependency.

```mermaid
flowchart TD
    ingest["payment.ingest<br/>controller, admission control,<br/>hardened parse, XSD validation"]
    signature["payment.signature<br/>XMLDSig core validation,<br/>PKIX path validation"]
    instruction["payment.instruction<br/>instruction row, status machine,<br/>status query endpoint"]
    outbox["payment.outbox<br/>outbox writer, pacs.008 mapper,<br/>relay, DLQ, DLQ endpoint"]
    api["payment.api<br/>RFC 9457 problem taxonomy,<br/>RestControllerAdvice"]
    obs["payment.observability<br/>correlation id filter, MDC,<br/>Micrometer, OTel"]

    ingest --> signature
    ingest --> instruction
    ingest --> outbox
    ingest --> api
    instruction --> api
    outbox --> api
    signature --> api
    ingest --> obs
    outbox --> obs
    instruction --> obs
```

`payment.ingest` owns the ingest use case and therefore owns its single transaction boundary: it is
the only component that writes `payment_instruction` and `payment_outbox` in the same transaction.
`payment.instruction` and `payment.outbox` expose repository operations, not transactions. There is
no dependency from `instruction` to `outbox` or the reverse — the use case composes them.

The relay is the second transaction owner and lives inside `payment.outbox`; it never touches
`payment_instruction` rows except through one guarded aggregate-status update.

## 4. Data flow

### 4.1 Happy path — ingest

1. `CorrelationIdFilter` reads `X-Correlation-Id`; if absent or not a UUID it generates one. Puts it
   in the MDC and echoes it on the response.
2. Admission control acquires a permit from a bounded semaphore. No permit within the acquire
   timeout → `429` `urn:...:ingest-overloaded`. (Virtual threads make the *blocking* portion cheap;
   they do not make XSD validation and RSA verification cheap. See §7.)
3. The request body is read into memory with a hard byte cap. Over cap → `413`.
4. `payload_sha256 = SHA-256(raw request bytes)`. Computed over the bytes as received, before any
   canonicalisation, so it is a byte-identity check and nothing more.
5. **One** parse into a DOM using a hardened `DocumentBuilderFactory`
   (`FEATURE_SECURE_PROCESSING=true`, `disallow-doctype-decl=true`, external general and parameter
   entities disabled, `ACCESS_EXTERNAL_DTD=""`, `ACCESS_EXTERNAL_SCHEMA=""`, XInclude off,
   namespace-aware). Failure → `400` `urn:...:malformed-xml`.
6. Validate **that DOM** against the pre-compiled, shared, thread-safe `Schema` for
   `pain.001.001.09` using a per-request `Validator` (`Validator` is not thread-safe; `Schema` is).
   An error handler collects *all* failures with their XPath. Any failure → `400`
   `urn:...:xsd-validation-failed` with the full list. Nothing downstream runs.
7. Locate the enveloped signature at
   `Document/CstmrCdtTrfInitn/SplmtryData/Envlp/ds:Signature` in **that same DOM** and core-validate
   it with the JDK `XMLSignatureFactory` (`org.jcp.xml.dsig.secureValidation=true`; the reference
   URI must be `""`). Missing → `401` `urn:...:signature-missing`. Invalid → `401`
   `urn:...:signature-invalid`.
8. Build a certificate path from `KeyInfo/X509Data` and validate it with PKIX against the configured
   trust anchors, checking validity at `now()`. Untrusted → `401`
   `urn:...:certificate-untrusted`. Expired or not-yet-valid → `401`
   `urn:...:certificate-expired`. **Steps 7 and 8 are distinct checks with distinct codes**: a
   cryptographically perfect signature from an unknown issuer is not an authenticated message.
9. Unmarshal **that same DOM node** into JAXB objects. No re-parse, therefore no window in which the
   bytes that were validated and verified differ from the bytes that are bound.
10. Map to `pacs.008`, **once**, carrying the rendered documents into step 11 rather than
    recomputing them. A schema-valid `pain.001` can still be unmappable, because `pacs.008` requires
    `CdtrAgt` and `Cdtr` which `pain.001` marks optional, and because `Amt/EqvtAmt` needs an FX rate
    this system does not have. Any such transaction → `422` `urn:...:unmappable-instruction` with the
    offending XPaths. Nothing is written. Mapping once is what makes the mappability check and the
    mapping the same code rather than two that can disagree. See ADR 0007.
11. One transaction, owned by the ingest use case:
    1. `INSERT INTO payment_instruction (...) ON CONFLICT (msg_id) DO NOTHING` — see §4.2.
    2. `INSERT INTO payment_instruction_status_history` recording `NULL -> ACCEPTED`.
    3. One `INSERT INTO payment_outbox ... ON CONFLICT (msg_id, pmt_inf_id) DO NOTHING` per
       `PmtInf` block, each carrying a rendered `pacs.008.001.09` document.
    4. `COMMIT`.
12. `202 Accepted`, `Location: /v1/payments/instructions/{msgId}`, `X-Correlation-Id: <id>`.

### 4.2 Happy path — relay

1. Each relay instance runs a fixed-delay poll. In one transaction:
   `SELECT ... FROM payment_outbox WHERE status='PENDING' AND next_attempt_at <= now()
   ORDER BY id LIMIT :batch FOR UPDATE SKIP LOCKED`.
2. For each locked row, publish to `payments.pacs008.v1` with key `msg_id` and headers `msg_id`,
   `pmt_inf_id`, `correlation_id`, `outbox_id`.
3. On broker acknowledgement: `UPDATE payment_outbox SET status='SENT', sent_at=now()`.
4. `COMMIT` releases the row locks.

`SKIP LOCKED` is what makes N relay instances safe: a row locked by instance A is invisible to
instance B rather than blocking it. The cost is that global ordering is not preserved (§6).

Steps 1–4 are **one transaction**, so a database connection and up to `batch-size` row locks are held
across a network round trip to the broker. That is the single deliberate coupling in this design; it
is bounded by a transaction timeout, a batch budget derived from it, a producer delivery timeout and a
startup invariant that refuses to boot if the last two could invert. The argument for keeping it, the
alternative that was rejected, and one measured case where those bounds do **not** hold are in
[ADR 0008](adr/0008-claim-transaction-held-across-the-kafka-publish.md).

### 4.2b Terminal status sweeper

Deciding when an instruction is finished is **not** done inside the claiming transaction, and it is
not expressed as "no non-`SENT` outbox rows remain". Both of those are wrong, for two independent
reasons:

- dead-lettering **deletes** the outbox row (§5), so "no non-`SENT` rows remain" is also satisfied by
  a row that failed permanently — a partially dead-lettered instruction would be reported
  `PUBLISHED`;
- two relay instances can hold one outbox row each for the same `msg_id`. Under `READ COMMITTED`
  neither sees the other's uncommitted `SENT`, so an in-transaction check fails for both and the
  instruction stays `ACCEPTED` forever.

Instead, `payment_instruction` records `nb_of_pmt_inf` at ingest, and a **separate sweeper pass runs
each poll cycle in its own transaction**, after and independent of the claim transaction:

```sql
SELECT msg_id, nb_of_pmt_inf FROM payment_instruction
 WHERE status = 'ACCEPTED' ORDER BY received_at LIMIT :batch
   FOR UPDATE SKIP LOCKED
```

For each claimed instruction, with `sent = count(payment_outbox WHERE msg_id = :m AND status='SENT')`
and `dead = count(payment_dead_letter WHERE msg_id = :m)`:

| Condition | New status |
|---|---|
| `sent + dead < nb_of_pmt_inf` | unchanged — still in flight |
| `sent + dead = nb_of_pmt_inf` and `dead = 0` | `PUBLISHED` |
| `sent + dead = nb_of_pmt_inf` and `dead = nb_of_pmt_inf` | `DEAD_LETTERED` |
| `sent + dead = nb_of_pmt_inf` and `0 < dead < nb_of_pmt_inf` | `PARTIALLY_DEAD_LETTERED` |

The transition is applied as `UPDATE payment_instruction SET status = :terminal WHERE msg_id = :m
AND status = 'ACCEPTED'`, and a status-history row is appended **only if that update affected one
row**. That guard is what makes the sweeper idempotent: re-running it appends nothing, and two
sweepers racing on the same instruction resolve on the row lock, with the loser re-evaluating its
`WHERE` clause and matching zero rows.

Because the sweeper reads committed counts rather than in-transaction state, it converges: whichever
poll cycle first observes all `nb_of_pmt_inf` outcomes committed performs the transition. `SKIP
LOCKED` on the sweeper claim keeps N instances from contending.

### 4.3 Failure path A — crash between commit and publish

The window is designed out rather than handled. The inbound row and the outbox rows commit together
in step 10; nothing is published inside that transaction. If the process dies at any point after
`COMMIT` and before the broker acknowledges, the outbox row is still `PENDING` and the next poll —
by this instance after restart, or by any other instance immediately — republishes it. If the
process dies *after* the broker acknowledged but *before* step 3 commits, the event is published
twice. That is the accepted at-least-once semantic: `msg_id` and `pmt_inf_id` travel in the message
so the consumer deduplicates. There is no code path in which a database commit and a broker publish
are expected to succeed or fail together.

### 4.4 Failure path B — duplicate submission

`ON CONFLICT (msg_id) DO NOTHING` returns zero rows. The use case then reads the existing row and
compares `payload_sha256`:

- **equal** → the client retried; respond `202` with the *original* `Location`. No second
  instruction row, no second outbox row, no second status-history row.
- **different** → the client reused a `MsgId` for different content. This is a client defect and is
  made loud: `409` `urn:...:duplicate-message-id-payload-mismatch`, carrying both digests. Nothing
  is written.

Two concurrent identical submissions resolve the same way: exactly one `INSERT` wins, the other
takes the conflict branch, and both callers receive `202`.

## 5. Data model

Flyway owns the schema; `spring.jpa.hibernate.ddl-auto=validate` in every profile. Note that with no
`@Entity` in the repository that setting validates an empty set and is a tripwire for the day one
appears, not an active guard — drift is caught by Flyway owning every DDL statement and by
`SchemaBaselineTest` asserting the real columns, constraints and partial indexes.
[ADR 0009](adr/0009-keeping-jpa-for-the-transaction-manager-with-no-entities.md) explains why the
dependency stays anyway.

### `payment_instruction`

| Column | Type | Notes |
|---|---|---|
| `msg_id` | `varchar(35)` | **PRIMARY KEY — this column enforces ingest idempotency.** `GrpHdr/MsgId`, `Max35Text` |
| `payload_sha256` | `bytea` NOT NULL | SHA-256 of the raw request bytes; discriminates replay (`202`) from collision (`409`) |
| `raw_payload` | `bytea` NOT NULL | as received; supports audit and re-verification. Contains payment PII — see §7 |
| `status` | `varchar(24)` NOT NULL | `ACCEPTED` \| `PUBLISHED` \| `PARTIALLY_DEAD_LETTERED` \| `DEAD_LETTERED` |
| `nb_of_txs` | `integer` NOT NULL | `GrpHdr/NbOfTxs` |
| `nb_of_pmt_inf` | `integer` NOT NULL | count of `PmtInf` blocks = expected outbox rows. The sweeper (§4.2b) compares against it, which is why terminal status survives dead-letter deletion |
| `ctrl_sum` | `numeric(18,5)` NULL | `GrpHdr/CtrlSum`, optional in the schema |
| `initg_pty_nm` | `varchar(140)` NULL | `GrpHdr/InitgPty/Nm` |
| `signer_subject_dn` | `varchar(500)` NOT NULL | subject of the verified end-entity certificate |
| `signer_serial` | `varchar(64)` NOT NULL | hex serial of that certificate |
| `correlation_id` | `uuid` NOT NULL | correlation id of the accepting request |
| `received_at` | `timestamptz` NOT NULL | **database** `now()`, never the application clock |

### `payment_instruction_status_history`

| Column | Type | Notes |
|---|---|---|
| `id` | `bigserial` | PRIMARY KEY |
| `msg_id` | `varchar(35)` NOT NULL | FK → `payment_instruction(msg_id)`, indexed |
| `from_status` | `varchar(24)` NULL | `NULL` for the initial transition |
| `to_status` | `varchar(24)` NOT NULL | |
| `detail` | `text` NULL | e.g. the DLQ reason |
| `correlation_id` | `uuid` NOT NULL | |
| `occurred_at` | `timestamptz` NOT NULL | database `now()` |

Append-only. Idempotency is behavioural, not a constraint: a row is appended only when the guarded
status `UPDATE` reports one affected row.

Index: `CREATE INDEX ... ON payment_instruction (received_at) WHERE status = 'ACCEPTED'` — a partial
index so the sweeper claim in §4.2b never scans completed instructions.

### `payment_outbox`

| Column | Type | Notes |
|---|---|---|
| `id` | `bigserial` | PRIMARY KEY, also the relay's `ORDER BY` |
| `msg_id` | `varchar(35)` NOT NULL | FK → `payment_instruction(msg_id)` |
| `pmt_inf_id` | `varchar(35)` NOT NULL | `PmtInf/PmtInfId` |
| — | — | **UNIQUE `(msg_id, pmt_inf_id)` — this constraint enforces emission idempotency.** |
| `event_type` | `varchar(32)` NOT NULL | `pacs.008.001.09` |
| `partition_key` | `varchar(35)` NOT NULL | `= msg_id`; the Kafka record key |
| `payload` | `bytea` NOT NULL | rendered `pacs.008.001.09` document |
| `status` | `varchar(16)` NOT NULL | `PENDING` \| `SENT` |
| `attempts` | `integer` NOT NULL DEFAULT 0 | |
| `failure_history` | `jsonb` NOT NULL DEFAULT `'[]'` | array of `{attempt, at, error_class, message}` |
| `next_attempt_at` | `timestamptz` NOT NULL DEFAULT `now()` | backoff gate, always database time |
| `created_at` / `sent_at` | `timestamptz` | database time |

Index: `CREATE INDEX ... ON payment_outbox (next_attempt_at, id) WHERE status = 'PENDING'` — a
partial index so the claim query never scans sent history.

`SENT` rows are retained because the sweeper (§4.2b) counts them. Purging them is out of scope (§8)
and cannot be done without also carrying a per-instruction sent-count forward.

**`payload` content — the `pain.001` → `pacs.008.001.09` mapping.** One `PmtInf` becomes one
`Document/FIToFICstmrCdtTrf`. `pacs.008` is a bank-to-bank message and requires values a
customer-to-bank message does not carry, so three fields are configuration and two `pain.001`
optional fields are required by this service (ADR 0007):

| `pacs.008.001.09` | Source |
|---|---|
| `GrpHdr/MsgId` | `{msgId}-{pmtInfId}`, truncated to 35 chars — stable across republishes |
| `GrpHdr/CreDtTm` | application clock at mapping time — a stamp, not a decision input, so it need not be database time |
| `GrpHdr/NbOfTxs` | count of `CdtTrfTxInf` in the `PmtInf` |
| `GrpHdr/IntrBkSttlmDt` | `PmtInf/ReqdExctnDt` |
| `GrpHdr/SttlmInf/SttlmMtd` | **configured** `iso20022.pacs008.settlement-method`, default `CLRG` |
| `GrpHdr/InstgAgt` | **configured** `iso20022.pacs008.instructing-agent-bic`, required at startup |
| `CdtTrfTxInf/PmtId/EndToEndId` | `CdtTrfTxInf/PmtId/EndToEndId` |
| `CdtTrfTxInf/IntrBkSttlmAmt` | `CdtTrfTxInf/Amt/InstdAmt`; `EqvtAmt` → `422` |
| `CdtTrfTxInf/ChrgBr` | `CdtTrfTxInf/ChrgBr`, else `PmtInf/ChrgBr`, else **configured** default `SLEV` |
| `CdtTrfTxInf/Dbtr`, `DbtrAgt` | `PmtInf/Dbtr`, `PmtInf/DbtrAgt` |
| `CdtTrfTxInf/CdtrAgt`, `Cdtr` | `CdtTrfTxInf/CdtrAgt`, `Cdtr` — optional in `pain.001`, **required here**; absent → `422` |

### `payment_dead_letter`

| Column | Type | Notes |
|---|---|---|
| `id` | `bigserial` | PRIMARY KEY |
| `outbox_id` | `bigint` NOT NULL | **UNIQUE — enforces dead-letter idempotency** |
| `msg_id` / `pmt_inf_id` | `varchar(35)` NOT NULL | |
| `payload` | `bytea` NOT NULL | copied from the outbox row |
| `attempts` | `integer` NOT NULL | |
| `failure_history` | `jsonb` NOT NULL | the complete history, carried across |
| `dead_lettered_at` | `timestamptz` NOT NULL | database `now()` |

Moving a row to `payment_dead_letter` and deleting it from `payment_outbox` happen in the same
transaction, which is why an exhausted message can never block the queue.

## 6. Failure modes

| Failure | Detection | System response | Operator action |
|---|---|---|---|
| Duplicate delivery — identical payload | `ON CONFLICT (msg_id) DO NOTHING` affects 0 rows and `payload_sha256` matches | `202` with the original `Location`; no second row anywhere; `payments.ingest.duplicate` counter | None. Expected client retry. |
| Duplicate delivery — same `MsgId`, different payload | conflict, digests differ | `409` `urn:...:duplicate-message-id-payload-mismatch` with both digests; nothing written; `payments.ingest.msgid_collision` counter | Contact the submitting client — their reference allocation is broken. |
| Duplicate delivery — downstream | consumer sees the same `msg_id`/`pmt_inf_id` twice | Not prevented. At-least-once is the contract; keys are carried in the record and headers | Consumers must deduplicate on `(msg_id, pmt_inf_id)`. |
| Poison message — outbox row that never publishes | `attempts >= max_attempts` on a claimed row | Row is moved to `payment_dead_letter` with `failure_history` and **deleted** from the outbox in one transaction. Because the row is deleted, the sweeper counts `payment_dead_letter` alongside `payment_outbox` — otherwise the instruction would be mis-reported as `PUBLISHED` (§4.2b). `payments.outbox.dead_lettered` counter | `GET /v1/dlq`, read the history, fix the cause. Replay is out of scope (§8). |
| Poison message — malformed inbound XML | hardened parse or XSD validation fails | `400` before any persistence. A message that cannot be parsed is never stored and so can never poison the queue | None. |
| Downstream unavailable — broker down | publish times out or the send future fails with a Kafka `RetriableException` | Row stays `PENDING`, `attempts++`, `failure_history` appended, `next_attempt_at = now() + backoff(attempts)` (exponential, capped at 60 s). **A transient failure never dead-letters**, however long the outage: only a failure that blames the record counts towards `max-attempts`. Ingest is unaffected and keeps returning `202`; every event is published once the broker is back. Asserted by `BrokerOutageRecoveryTest`, which pauses the broker past the retry budget | Watch `payments.outbox.pending` and `payments.outbox.oldest_pending_seconds`; restore the broker. Nothing to replay. |
| Downstream unavailable — broker slow, not down | publish latency approaches the producer timeout | Producer timeout is configured strictly below the relay transaction timeout, so a slow broker fails the batch rather than holding database connections until the pool starves | Reduce relay batch size; scale relay instances. |
| DB deadlock | Postgres `40P01` surfaces as `DeadlockLoserDataAccessException` | The relay claim is the only multi-row lock acquisition and it always orders by `id`, so relay-vs-relay deadlock is not reachable. Ingest touches one instruction row plus its own new outbox rows. A deadlock is therefore a defect: the batch rolls back, rows return to `PENDING`, and the exception is logged with `msg_id` | Investigate — this should be zero. |
| DB unavailable at ingest | connection acquisition, transaction start or `COMMIT` fails | `503` `urn:...:storage-unavailable` with `Retry-After`, and `payments.ingest.storage_unavailable` increments. **No `202` is ever returned for an uncommitted instruction.** Asserted by `StorageUnavailableTest`, which closes the connection pool and drives a real request through the whole pipeline. A `DataIntegrityViolationException` or bad SQL is deliberately *not* mapped here: that is a defect in this service and must not be dressed up as an outage | Restore the database. Clients retry safely — idempotency makes that free. |
| Partial write — crash mid-ingest | not detectable; prevented | Instruction, status history and all outbox rows are one local transaction. There is no state in which the instruction exists without its outbox rows | None. Asserted by the `docker kill` durability test. |
| Partial write — crash between commit and publish | not detectable; absorbed | Row remains `PENDING`; the next poll republishes. See §4.3 | None. |
| Partial publish — some `PmtInf` events sent, others not | per-row `status`; sweeper sees `sent + dead < nb_of_pmt_inf` | Sent rows stay `SENT` and are never resent; only `PENDING` rows are retried. The instruction stays `ACCEPTED` until every `PmtInf` has an outcome, then becomes `PUBLISHED`, `PARTIALLY_DEAD_LETTERED` or `DEAD_LETTERED` (§4.2b) | None while in flight. An instruction stuck in `ACCEPTED` with a rising age is the alert. |
| Instruction stuck in `ACCEPTED` — sweeper never converges | `payments.instruction.oldest_accepted_seconds` gauge exceeds threshold | No automatic action. The sweeper is idempotent and keeps retrying every cycle, so this indicates a lost outbox row or a `nb_of_pmt_inf` mismatch, not a stuck sweeper | Compare `nb_of_pmt_inf` against `count(outbox) + count(dead_letter)` for the `msg_id`. A mismatch is a data defect and must be investigated, not patched by adjusting the counter. |
| Clock skew between application instances | not detectable at runtime; designed around | Every timestamp that participates in a decision — `next_attempt_at`, `received_at`, `occurred_at`, `sent_at` — is generated by the **database**, so all instances share one clock. Application time is used only for log lines and metrics. Certificate validity is checked against application time and is the one deliberate exception, documented in ADR 0004 | Keep hosts on NTP; skew affects certificate expiry judgement only. |
| Backpressure — ingest arrival rate exceeds capacity | bounded admission semaphore has no permit within the acquire timeout | `429` `urn:...:ingest-overloaded` with `Retry-After`; `payments.ingest.rejected` counter. The service sheds load deterministically rather than accumulating unbounded virtual threads on a CPU-bound path and collapsing | Scale out; the permit count is configuration, not code. |
| Backpressure — oversized payload | body exceeds the configured byte cap | `413` `urn:...:payload-too-large`, streamed-and-aborted, never buffered whole | None. |
| XXE / billion laughs / external entity | hardened parser rejects at parse time | `400` `urn:...:malformed-xml`. DTDs are disallowed outright, so entity expansion is unreachable rather than merely bounded | None. Covered by an explicit test. |
| Signature valid but issuer unknown | PKIX path validation fails to build to a trust anchor | `401` `urn:...:certificate-untrusted` — deliberately *not* the same code as an invalid signature | Check the mounted trust anchors. |
| Schema-valid but unmappable instruction (`CdtrAgt`/`Cdtr` absent, or `EqvtAmt` used) | dry-run of the `pacs.008` mapper at ingest, before persistence | `422` `urn:...:unmappable-instruction` with the offending XPaths; nothing written. Fails at the boundary while the client is still listening, rather than dead-lettering asynchronously (ADR 0007) | Tell the client which element to add. No operator action on this side. |

## 7. Non-functional targets

Targets for a single application instance limited to 4 vCPU / 4 GiB, against Postgres and Kafka in
the same `docker compose` stack, with a signed `pain.001` containing 2 `PmtInf` blocks.

**These are design targets, and four of them have not been met on the hardware available.** Every
measurement, its method and its environment are in [`performance.md`](performance.md); the summary is
that the run was made on a 2-logical-CPU host sharing those two cores with the
database, the broker, the tracing UI and the load generator; it reached 133 req/s at p99 176 ms with
zero errors, and at 300 req/s the service shed load with `429` rather than degrading. The target
below is deliberately left at 500 req/s: restating a target to match whichever machine was available
is how a number stops meaning anything.

| Target | Value | How it is proven |
|---|---|---|
| Ingest throughput | ≥ 500 req/s sustained for 5 minutes | committed load-test script; results table in [`performance.md`](performance.md) |
| Ingest latency | p99 < 200 ms, p50 < 40 ms | same run |
| Error rate under target load | 0 non-2xx responses other than deliberate `429` | same run |
| Cold start | `docker compose up` → `/actuator/health` `UP` in < 30 s. **Re-measured 2026-08-27: 40 s, 31 s, 33 s — median 33 s, missed by ~10 %.** Left as written rather than restated to 33 s; the host was running five unrelated containers and the spread across sessions (22 s to 46 s on the same unchanged compose file) is Docker Desktop state, not this code | `scripts/cold-start.sh`, which also asserts every declared healthcheck reaches healthy |
| Relay throughput | ≥ 1 000 events/s, single instance, batch 100, poll 200 ms | load-test tail measurement |
| Publish lag | p99 outbox `created_at` → `sent_at` < 2 s at target load. **Measured 30.2 s — see [`performance.md`](performance.md) run D.** Was 153 s until T019 made the relay pipeline its sends (64 → 488 events/s in isolation, `records-per-request-avg` 1.00 → 3.83). The publish mechanism is no longer the constraint; the residual is two cores shared between ingest and the relay. Still missed by ~15×, and left as written | metric `payments.outbox.publish_lag` |
| Durability | zero lost or half-written instructions under `docker kill` mid-load | dedicated durability test |
| Max request body | 1 MiB | rejected with `413` above the cap |
| Admission concurrency | 256 permits, 50 ms acquire timeout | `429` beyond it |
| Delivery attempts before DLQ | 5, backoff 1 s → 60 s capped exponential | DLQ integration test |
| Line coverage | ≥ 80 %, build fails below | JaCoCo; generated JAXB sources excluded |

Two properties drive these numbers and are worth stating outright:

- **Virtual threads do not make this path fast.** The mandated virtual threads remove the cost of
  *blocking* on the database and the broker. XSD validation and RSA-SHA256 verification are
  CPU-bound, and an unbounded number of virtual threads on a CPU-bound path is a pile-up, not
  throughput. Bounded admission control (§6) is therefore not optional decoration; it is what makes
  the latency target meaningful under overload.
- **The compiled `Schema` is built once at startup and shared.** `Schema` is thread-safe;
  `Validator` is not. Constructing a `Schema` per request costs roughly two orders of magnitude and
  would put throughput in the single digits.

**PII.** `raw_payload` contains debtor and creditor names, addresses and account identifiers. It is
stored because signature re-verification and audit require the exact bytes. Controls: it is never
logged, never returned by any endpoint, and no account identifier or party name appears in any log
line or metric tag. Encryption at rest and a retention/erasure policy are out of scope (§8) and are
called out in `docs/THREAT_MODEL.md` as accepted residual risk.

## 8. Explicitly out of scope

- Real bank connectivity, SWIFT network integration, settlement, FX, and ledger accounting.
- Any user interface. The DLQ is an API, not a console.
- The downstream consumer of `pacs.008`. This project publishes; it does not clear.
- `pacs.002` payment status reports and `camt` cash-management reporting back to the customer.
- Certificate revocation checking (CRL/OCSP). Trust is anchor-and-validity only; ADR 0004 states
  why and what the residual risk is.
- Message-level encryption and encryption at rest.
- DLQ replay. The DLQ is observable and diagnosable, not re-drivable.
- Retention, archival and purging of `SENT` outbox rows and `raw_payload`.
- Multi-tenancy. One trust-anchor set, one schema, one logical customer population.
- Authorisation. Trust is established by the message signature; there is no per-record access
  control and no notion of one submitter reading another's instruction. `GET /v1/payments/…` is
  unauthenticated in this reference implementation and is documented as such.
- Ordering guarantees across `pacs.008` events. `SKIP LOCKED` deliberately trades global order for
  concurrent relay instances; consumers must be order-independent.
- Horizontal scaling beyond "N stateless instances against one Postgres". No sharding, no
  partitioning strategy, no read replicas.
