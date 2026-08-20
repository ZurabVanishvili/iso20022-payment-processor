# 0007. Synthesised bank-side fields in the pain.001 → pacs.008 mapping

Status: Accepted
Date: 2026-08-19

## Context

The brief describes emitting `pacs.008` credit-transfer events from an accepted `pain.001`. That
reads like a field-renaming exercise. It is not. `pain.001` is a *customer-to-bank* initiation
message and `pacs.008` is a *bank-to-bank* clearing message, so the target carries settlement
information that the source has no reason to contain.

Comparing the two schemas directly:

| `pacs.008` mandatory element | Available in `pain.001`? |
|---|---|
| `GrpHdr/MsgId`, `CreDtTm`, `NbOfTxs` | derivable |
| `GrpHdr/SttlmInf/SttlmMtd` (`SettlementMethod1Code`) | **no such concept exists in `pain.001`** |
| `CdtTrfTxInf/PmtId/EndToEndId` | yes, `CdtTrfTxInf/PmtId/EndToEndId` |
| `CdtTrfTxInf/IntrBkSttlmAmt` (`ActiveCurrencyAndAmount`) | only via `Amt/InstdAmt`; `Amt/EqvtAmt` requires an FX rate |
| `CdtTrfTxInf/ChrgBr` | **optional** at both `PmtInf` and transaction level |
| `CdtTrfTxInf/Dbtr`, `DbtrAgt` | yes, at `PmtInf` level |
| `CdtTrfTxInf/CdtrAgt` | **optional** in `pain.001` |
| `CdtTrfTxInf/Cdtr` | **optional** in `pain.001` |

So a schema-valid `pain.001` can be *unmappable*: omit `CdtrAgt` and no valid `pacs.008` can be
produced from it. Something has to decide where the missing values come from and what happens when
they cannot be supplied. Doing that implicitly — a default buried in a mapper, or a null that
surfaces as a schema violation three slices later — is how a payment ends up with a settlement
method nobody chose.

A second constraint shaped this: **`pacs.008.001.08` could not be obtained.** `iso20022.org` is
unreachable from this build environment and no published mirror of `.08` was found; `.09` was.

## Decision

**Target `pacs.008.001.09`** (`urn:iso:std:iso:20022:tech:xsd:pacs.008.001.09`, root
`Document/FIToFICstmrCdtTrf`, `GroupHeader93`, `CreditTransferTransaction43`) rather than the
`.08` that pairs with `pain.001.001.09` in CBPR+ usage guidelines. The two are structurally
equivalent for everything this project maps; `.09` is the version whose schema could actually be
retrieved and verified at source, and shipping a schema that has been read beats naming one that
has not.

**The service acts as the debtor's agent.** Three values are therefore *configuration*, declared in
`application.yml` under `iso20022.pacs008.*`, never inline literals:

| Value | Property | Default | Why |
|---|---|---|---|
| `GrpHdr/SttlmInf/SttlmMtd` | `settlement-method` | `CLRG` | Settlement through a clearing system is the only one of `INDA`/`INGA`/`COVE`/`CLRG` that does not imply an account relationship this service knows nothing about |
| `GrpHdr/InstgAgt` BIC | `instructing-agent-bic` | none — **required at startup** | The acting bank's own identifier. There is no defensible default, so the service refuses to start without it |
| `CdtTrfTxInf/ChrgBr` fallback | `default-charge-bearer` | `SLEV` | Used only when `pain.001` supplies neither a transaction-level nor a `PmtInf`-level `ChrgBr`. `SLEV` ("following service level") is the neutral choice |

Derived, not configured: `GrpHdr/MsgId` = `{msgId}-{pmtInfId}` truncated to `Max35Text` (stable, so
a republished outbox row carries the same bank-side reference); `GrpHdr/CreDtTm` = the application
clock at mapping time — a document stamp, not an input to any decision, so unlike `next_attempt_at`
and `received_at` it does not need to be database time and cannot make two instances disagree;
`GrpHdr/NbOfTxs` = count of `CdtTrfTxInf` in the `PmtInf`; `IntrBkSttlmDt` = `PmtInf/ReqdExctnDt`.

**What cannot be synthesised is rejected at ingest, not defaulted.** After XSD validation and
signature verification, and *before* persistence, the mapper runs **once** and its output is carried
into the ingest transaction. If any transaction lacks `CdtrAgt` or `Cdtr`, or uses `Amt/EqvtAmt`
instead of `Amt/InstdAmt`, ingest returns **`422`** with
`type=urn:iso20022-processor:problem:unmappable-instruction` and an `errors` array of XPaths.
Nothing is written.

Mapping once rather than dry-running and then re-mapping is what makes the check and the mapping
literally the same code: there is one call, so they cannot drift into two implementations that
disagree about what is mappable.

## Consequences

### Positive

- The service never emits a `pacs.008` containing a value nobody chose. Every synthesised field is
  either configuration with a stated rationale or a documented derivation.
- Unmappable instructions fail loudly at the boundary, with the offending XPath, rather than
  becoming an outbox row that dead-letters five attempts later for a reason the customer cannot see.
- The `422` is the honest status: the document is well-formed and schema-valid (so not `400`) and
  properly signed (so not `401`), but semantically cannot be processed.
- One code path decides mappability, because the check *is* the mapping — a single call whose output
  is reused. There is no second copy of the rule to drift out of step.
- Refusing to start without `instructing-agent-bic` prevents a deployment that would emit
  events attributed to no bank.

### Negative / accepted cost

- **Version drift from the brief.** The plan named `pacs.008.001.08`; this ships `.09`. A reviewer
  comparing against CBPR+ guidelines will see the mismatch. Stated here rather than hidden.
- **`EqvtAmt` is unsupported**, so a legitimate `pain.001` requesting a currency conversion is
  rejected. FX is explicitly out of scope, and inventing a rate would be far worse than refusing.
- The `422` makes this service stricter than the ISO schema. A client whose `pain.001` validates
  against the official XSD can still be rejected. This is documented in the README and OpenAPI, but
  it is a real interoperability cost.
- The rendered documents are held in memory from mapping until commit. For the benchmark fixture
  that is a few KB per in-flight request, bounded by admission control; for a cap-sized `pain.001`
  with hundreds of `PmtInf` blocks it is the largest single allocation on the ingest path. The
  alternative — mapping again inside the transaction — would double the CPU cost and reintroduce the
  possibility of the two runs disagreeing.
- **Party mapping is not complete.** `Nm`, `CtryOfRes` and the full `PstlAdr` structure are carried;
  `Id` (`Party38Choice`) and `CtctDtls` are not, because faithfully translating those trees adds no
  signal to a reference implementation. A production mapper must carry them. Stated here rather than
  dropped quietly, which is the failure mode that matters.
- `GrpHdr/MsgId` truncation to 35 characters can collide if two `PmtInfId`s share a long prefix under
  the same `MsgId`. Bounded by the outbox `UNIQUE (msg_id, pmt_inf_id)`, which is the real
  idempotency key — the bank-side reference is not.

## Rejected alternatives

| Alternative | Why rejected |
|---|---|
| **Default the missing values silently** (`CdtrAgt` = the debtor agent, `Cdtr` = a placeholder) | Fabricates a creditor agent, which in a real system routes money to the wrong bank. The single least acceptable option, and the one an unattended mapper arrives at by accident. |
| **Let the mapper fail at outbox-insert time and dead-letter the row** | Moves a deterministic, client-visible defect into an asynchronous failure path. The customer gets a `202` and discovers days later via the DLQ that nothing was sent. Fail fast at the boundary where the client is still listening. |
| **Reject with `400` instead of `422`** | Would conflate "your XML does not match the ISO schema" with "your XML matches the schema but we cannot act on it". The brief requires the XSD failure to report failing XPaths; overloading `400` makes that response ambiguous about which kind of failure occurred. |
| **Emit a partial `pacs.008` and let the consumer complete it** | Produces a document that does not validate against the published schema, which destroys the one property that makes this pipeline auditable. |
| **Make `SttlmMtd` a per-request input (an HTTP header or `SplmtryData`)** | Lets the customer choose the interbank settlement method, which is the bank's decision, not the customer's. It would also put an unsigned value into a signed pipeline. |
| **Target `pacs.008.001.08` anyway, writing the mapping from published usage guidelines** | Would mean generating JAXB classes and validating against a schema never read at source — inventing element names from PDFs. Directly prohibited by the project constitution. |

## References

- `pacs.008.001.09` XSD inspected directly: `GroupHeader93` requires `SttlmInf` (`SettlementInstruction7`, whose `SttlmMtd` is mandatory, `SettlementMethod1Code` ∈ {`INDA`,`INGA`,`COVE`,`CLRG`}); `CreditTransferTransaction43` requires `PmtId`, `IntrBkSttlmAmt`, `ChrgBr`, `Dbtr`, `DbtrAgt`, `CdtrAgt`, `Cdtr`
- `pain.001.001.09` XSD inspected directly: `CreditTransferTransaction34` requires only `PmtId` and `Amt`; `CdtrAgt` and `Cdtr` are `minOccurs="0"`; `AmountType4Choice` = `InstdAmt` | `EqvtAmt`
- `ChargeBearerType1Code` ∈ {`DEBT`,`CRED`,`SHAR`,`SLEV`}
- RFC 9457 §3, status code selection — https://www.rfc-editor.org/rfc/rfc9457.html
- ADR 0006 — schema provenance and the unread ISO 20022 terms of use
