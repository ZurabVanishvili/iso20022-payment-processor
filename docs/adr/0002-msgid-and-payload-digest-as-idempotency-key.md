# 0002. `GrpHdr/MsgId` plus a payload digest as the idempotency key

Status: Accepted
Date: 2026-08-19

## Context

`POST /v1/payments/instructions` is retried by clients, by load balancers, and by network stacks.
An HTTP `POST` is not idempotent by definition, so idempotency has to come from the payload or from
a protocol the client and server agree on. Getting it wrong means either duplicated payments or
rejected legitimate submissions.

The brief fixes the key: `GrpHdr/MsgId`. That decision is therefore not open. What *is* open, and
what determines whether the requirement is actually satisfiable, is the second half: the brief also
requires that resubmitting a **different** payload under the same `MsgId` returns `409`. `MsgId`
alone cannot distinguish "the client retried" from "the client reused a reference", so a second
piece of state is required.

`MsgId` is `Max35Text` — a schema-level constraint of 1–35 characters with no uniqueness semantics
of its own. Uniqueness is a convention of the sending party, and the whole point of the `409` branch
is that some sending parties break that convention.

## Decision

The idempotency key is `GrpHdr/MsgId`, stored as the **primary key** of `payment_instruction`.
Uniqueness is enforced by the database, not by a check-then-insert in application code.

Alongside it, store `payload_sha256` — **SHA-256 over the raw request bytes exactly as received**,
computed before parsing and before any canonicalisation.

Ingest resolves as:

```
INSERT INTO payment_instruction (...) ON CONFLICT (msg_id) DO NOTHING
  1 row inserted            -> new instruction, write outbox rows, 202 + Location
  0 rows, digest matches    -> replay, 202 + the ORIGINAL Location, nothing written
  0 rows, digest differs    -> 409 urn:...:duplicate-message-id-payload-mismatch, nothing written
```

Emission idempotency is a separate constraint at a separate grain: `UNIQUE (msg_id, pmt_inf_id)` on
`payment_outbox`, so a retried ingest cannot produce a second `pacs.008` for a `PmtInf` block.

## Consequences

### Positive

- Correct under concurrency without any application locking. Two identical requests racing on the
  same connection pool resolve deterministically: exactly one `INSERT` wins, the loser takes the
  conflict branch, and both callers get `202`. There is no check-then-act window because there is no
  check.
- The `409` branch is a genuine defect detector rather than a nuisance. A client that reuses
  `MsgId` for different content learns immediately and loudly, which is the correct outcome for a
  payments client.
- Byte-level digest comparison has no false negatives that matter and no false positives at all. It
  cannot be fooled by reordered attributes or changed whitespace *claiming* to be the same
  instruction, because it does not try to interpret them.
- The response to a replay is the original response, so a client retrying after a timeout converges
  on the same `Location` and the same instruction.

### Negative / accepted cost

- **A semantically identical resubmission that differs by one byte returns `409`, not `202`.** A
  client that re-serialises its instruction with different whitespace, a different attribute order,
  or a regenerated signature (XMLDSig signatures are not deterministic when the signature algorithm
  is randomised) will be rejected. This is a deliberate strictness: the alternative is worse (see
  rejected alternatives) and the fix on the client side is trivial — retry the exact bytes.
- `MsgId` is only 35 characters and is chosen by an external party. A malicious or broken submitter
  can occupy an arbitrary `MsgId` and cause a legitimate later submission to `409`. There is no
  authorisation model here (`ARCHITECTURE.md` §8), so this is accepted residual risk and is recorded
  in `docs/THREAT_MODEL.md`.
- The primary key is a variable-length external string rather than a surrogate. Index entries are
  larger and every child table carries a `varchar(35)` foreign key. At the volumes targeted this is
  irrelevant; at a much larger scale a surrogate key with a unique constraint on `msg_id` would be
  the change.
- `payment_instruction` grows without bound, because the idempotency guarantee is only as long as
  the row is retained. Retention is out of scope, and the honest statement is that idempotency here
  is unbounded in time *because nothing is ever deleted yet*, not because it was designed to be.

## Rejected alternatives

| Alternative | Why rejected |
|---|---|
| **`MsgId` alone, no digest** | Cannot satisfy the brief. Without a payload fingerprint the server cannot distinguish a retry from a reference collision, so it must either return `202` to both — silently discarding a real, different instruction — or `409` to both, breaking every legitimate retry. The requirement that a collision be "loud" is unimplementable without a second piece of state. |
| **Digest over the canonicalised (exc-c14n) XML instead of the raw bytes** | Superficially friendlier: tolerates whitespace and attribute-order differences. Rejected because canonicalisation is a parse, and a parse of untrusted input placed *before* the security checks is an attack surface — it lets a caller influence the idempotency decision through parser behaviour rather than through content. It also makes the digest a function of our XML library version rather than of the customer's bytes, so a dependency upgrade could silently change which submissions are considered duplicates. Byte identity is boring, and boring is correct here. |
| **A client-supplied `Idempotency-Key` HTTP header** | The mainstream API answer, and the brief explicitly rejects it by naming `GrpHdr/MsgId`. It is also weaker in this domain: the key would live outside the signed document, so an attacker able to replay a message could vary the header and defeat deduplication entirely. Keeping the key inside the signed payload means the idempotency key is covered by the signature. |
| **A digest of the whole payload as the sole key (content-addressed, no `MsgId`)** | Makes replays free but makes reference collisions invisible — two genuinely different instructions would simply both be accepted, and the client's broken reference allocation would never surface. It also breaks `GET /v1/payments/instructions/{msgId}`, since the customer holds a `MsgId`, not a digest. |
| **Uniqueness enforced by a `SELECT` before the `INSERT`** | A textbook check-then-act race: two concurrent identical requests both see no row and both insert, and the second fails on the constraint anyway — or worse, succeeds if no constraint exists. The database constraint is the only correct place for this. |
| **Idempotency at `(msg_id, pmt_inf_id)` only, with no instruction-level key** | Would allow a resubmission that adds a `PmtInf` block to partially succeed, producing an instruction whose stored content matches neither submission. Idempotency has to be enforced at the grain the client retries at, which is the whole document. |

## References

- `pain.001.001.09` schema: `GroupHeader85/MsgId` is `Max35Text` (minLength 1, maxLength 35);
  `PaymentInstruction30/PmtInfId` is `Max35Text` — verified directly against the XSD
- ISO 20022 message archive — https://www.iso20022.org/catalogue-messages/iso-20022-messages-archive
- RFC 9457, Problem Details for HTTP APIs — https://www.rfc-editor.org/rfc/rfc9457.html
- PostgreSQL `INSERT ... ON CONFLICT` — https://www.postgresql.org/docs/current/sql-insert.html
- Project brief requirement 4 — `goals/01-iso20022-payment-processor.md`
