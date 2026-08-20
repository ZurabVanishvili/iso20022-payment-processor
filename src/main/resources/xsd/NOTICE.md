# ISO 20022 message schemas — provenance and licence status

## READ THIS FIRST — the licence has NOT been verified

The ISO 20022 terms of use could **not** be retrieved from the environment this project was
built in. `https://www.iso20022.org/terms-use` was requested five times on **2026-08-19**, via
two different HTTP clients, and returned `ECONNRESET` or timed out every time. The host was
unreachable, not slow.

Web search results quote the site as stating that ISO 20022 material "is intended to be used and
reproduced freely by all interested users under the ISO 20022 Intellectual Property Right
Policy". **That wording has not been read at the primary source and must not be relied on.**

Before this repository is published or used for anything beyond local development, someone with
network access to `iso20022.org` must:

1. read `https://www.iso20022.org/terms-use` and the ISO 20022 Intellectual Property Right Policy;
2. replace this section with the terms verbatim, plus the retrieval date;
3. re-download both schemas from
   `https://www.iso20022.org/catalogue-messages/iso-20022-messages-archive` and confirm the
   SHA-256 values below match. **If they do not match, the shipped copies are not the official
   schemas** and everything validated against them is suspect;
4. if redistribution turns out to be restricted, delete these files and switch to a build-time
   fetch against the pinned digests, accepting that the build then requires network access.

Until step 1 is done, treat these files as unlicensed third-party copies.

## Shipped schemas

| File | SHA-256 | Bytes | Retrieved from | Date |
|---|---|---|---|---|
| `pain.001.001.09.xsd` | `de038b373e47b0077b1832ddd81f4b2f1eb25d35721f62da1e38b7f5a09fda24` | 56918 | `https://raw.githubusercontent.com/fortesp/xsd2xml/master/tests/resources/pain.001.001.09.xsd` | 2026-08-19 |
| `pacs.008.001.09.xsd` | `96f0ea8fbbc9e90bfae7eecb9a8ca75abc1d7cf0f267daeede97fd1260c0d65b` | 61097 | `https://gist.githubusercontent.com/khajavi/9427855b4230b2826d67120de97dc68b/raw/pacs.008.001.09.xsd` | 2026-08-19 |

Neither URL is the ISO 20022 archive. Both are third-party published copies, used because the
official host was unreachable. This is recorded rather than smoothed over: a payment validated
against a schema of unverified provenance is validated against nothing in particular.

`SchemaProvenanceTest` hashes the shipped files on every build and fails if either digest drifts
from the table above, so a silent edit to a schema cannot pass the gate.

## Why `pacs.008.001.09` and not `.08`

The plan named `pacs.008.001.08`, which is the version CBPR+ usage guidelines pair with
`pain.001.001.09`. No published copy of `.08` could be located from this environment; `.09` could.
The two are structurally equivalent across every element this project maps. Shipping the version
that was actually read beats naming a version that was not. ADR 0007 records the consequence.

## Structural facts verified directly from these files

Recorded here so no downstream code is written against a recalled API.

**`pain.001.001.09`** — `targetNamespace urn:iso:std:iso:20022:tech:xsd:pain.001.001.09`

- `Document` → `CstmrCdtTrfInitn` (`CustomerCreditTransferInitiationV09`)
  → `GrpHdr` (`GroupHeader85`) + `PmtInf` (`PaymentInstruction30`, 1..n) + `SplmtryData` (0..n)
- `GroupHeader85/MsgId` is `Max35Text` (minLength 1, maxLength 35)
- `SupplementaryDataEnvelope1` is `<xs:any namespace="##any" processContents="lax"/>` — this is
  what makes an enveloped `ds:Signature` inside `SplmtryData/Envlp` valid against the unmodified
  schema. ADR 0006 rests entirely on this line.
- `CreditTransferTransaction34` requires only `PmtId` and `Amt`. `CdtrAgt` and `Cdtr` are
  `minOccurs="0"`.
- `AmountType4Choice` = `InstdAmt` | `EqvtAmt`

**`pacs.008.001.09`** — `targetNamespace urn:iso:std:iso:20022:tech:xsd:pacs.008.001.09`

- `Document` → `FIToFICstmrCdtTrf` (`FIToFICustomerCreditTransferV09`)
  → `GrpHdr` (`GroupHeader93`) + `CdtTrfTxInf` (`CreditTransferTransaction43`, 1..n) + `SplmtryData`
- `GroupHeader93` requires `MsgId`, `CreDtTm`, `NbOfTxs` and **`SttlmInf`**
  (`SettlementInstruction7`, whose `SttlmMtd` is mandatory,
  `SettlementMethod1Code` ∈ {`INDA`, `INGA`, `COVE`, `CLRG`})
- `CreditTransferTransaction43` requires `PmtId`, `IntrBkSttlmAmt`, `ChrgBr`, `Dbtr`, `DbtrAgt`,
  **`CdtrAgt`**, **`Cdtr`**
- `ChargeBearerType1Code` ∈ {`DEBT`, `CRED`, `SHAR`, `SLEV`}

The last two bullets are why ADR 0007 exists: a schema-valid `pain.001` can be unmappable, and the
mapper must reject it at ingest rather than default the missing values.
