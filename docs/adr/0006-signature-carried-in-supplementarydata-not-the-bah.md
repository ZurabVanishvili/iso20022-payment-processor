# 0006. The signature is carried in `SplmtryData/Envlp`, not in a Business Application Header

Status: Accepted
Date: 2026-08-19

## Context

The brief states that the request body is a `pain.001.001.09` document and that "the document
carries an enveloped XMLDSig". Taken literally these two statements are in tension, because
`pain.001.001.09` is a closed content model: `Document` contains exactly `CstmrCdtTrfInitn`, which
contains exactly `GrpHdr`, one or more `PmtInf`, and zero or more `SplmtryData`. There is no
element named `Sgntr` and no obvious place for a `ds:Signature`.

Real interbank deployments resolve this by not putting the signature in the document at all. They
wrap the `Document` together with a Business Application Header (`head.001.001.nn`, root `AppHdr`)
inside an envelope, and place the `ds:Signature` in `AppHdr/Sgntr`. Mastercard's reference
implementation shows exactly this shape: an outer `RequestPayload` containing `AppHdr` and
`Document`, with the signature added as a child of `AppHdr`, using exclusive canonicalization,
`rsa-sha256`, and the enveloped-signature transform.

So the decision is a real fork, and it changes the endpoint contract, the schema set that must be
acquired and compiled, and the error taxonomy. It was resolved by inspecting the schema rather than
by argument.

**The discriminating fact.** Reading the `pain.001.001.09` XSD directly:

```xml
<xs:complexType name="SupplementaryData1">
    <xs:sequence>
        <xs:element maxOccurs="1" minOccurs="0" name="PlcAndNm" type="Max350Text"/>
        <xs:element name="Envlp" type="SupplementaryDataEnvelope1"/>
    </xs:sequence>
</xs:complexType>
<xs:complexType name="SupplementaryDataEnvelope1">
    <xs:sequence>
        <xs:any namespace="##any" processContents="lax"/>
    </xs:sequence>
</xs:complexType>
```

`processContents="lax"` with `namespace="##any"` means a `ds:Signature` placed inside `Envlp` is
accepted by the **unmodified official schema**: the validator looks for a declaration for the
`http://www.w3.org/2000/09/xmldsig#` namespace, does not find one (we do not import it), and skips
the subtree rather than failing. The brief's literal reading is therefore not only possible, it is
schema-valid without touching the ISO schema.

## Decision

The request body of `POST /v1/payments/instructions` is a bare `pain.001.001.09` `Document`. The
enveloped signature lives at:

```
Document / CstmrCdtTrfInitn / SplmtryData / Envlp / ds:Signature
```

with `ds:Reference URI=""` (enveloped-signature transform, exclusive canonicalization,
`rsa-sha256`), so the signature covers the entire `Document` minus itself — including `GrpHdr/MsgId`,
which is the idempotency key (ADR 0002). Exactly one `SplmtryData` block may contain a signature;
a document carrying more than one `ds:Signature` is rejected as `signature-invalid` rather than
having one silently chosen.

The signature is located by an explicit, absolute path check, not by "find the first `ds:Signature`
anywhere in the tree". A `ds:Signature` appearing anywhere else in the document is not a signature
this service will honour — that difference is what makes signature-wrapping attacks unreachable.

Consequently the compiled schema set is exactly one XSD: `pain.001.001.09`. No `head.001`, no
`xmldsig-core-schema.xsd`, no project-defined envelope element.

## Consequences

### Positive

- The endpoint contract is exactly what the brief describes and what the README can show in a
  `curl` one-liner: post a `pain.001` document, get a `202`.
- Validation uses the official ISO schema **unmodified**. Nothing is patched, relaxed, or
  regenerated to make signatures fit, so there is no divergence between what this service validates
  and what ISO 20022 publishes — which is the property a reviewer will actually check.
- One XSD means one JAXB generation unit, one compiled `Schema`, and a smaller surface for
  ADR 0005's single-parse design.
- The idempotency key is inside the signed region, so a replay cannot vary `MsgId` to defeat
  deduplication.

### Negative / accepted cost

- **This is not what real interbank messaging looks like.** A payments engineer will expect
  `AppHdr/Sgntr` and should be told plainly why they are not seeing it. That is the reason this ADR
  exists rather than the decision being made silently in a controller.
- The BAH also carries `Fr`/`To`/`BizMsgIdr`/`MsgDefIdr` — routing and message-identification data
  that this design simply does not have. A production system needs it. This one does not route.
- `processContents="lax"` cuts both ways: because the signature subtree is *skipped* by schema
  validation rather than validated, a malformed `ds:Signature` passes XSD validation and is caught
  only at step 7 (signature verification). That is the correct outcome — verification is the
  authority on signature well-formedness — but it means a schema-valid document is not necessarily
  a well-formed-signature document, and the error taxonomy has to reflect that.
- `SplmtryData` is designed for market-practice extensions, not for security envelopes. Using it for
  a signature is legal but is a slight abuse of intent.
- Migrating to the BAH shape later is not a refactor; it is a new endpoint version, because the
  request body changes shape entirely.
- **The decision assumes the official XSD can be shipped, and that has not been confirmed at the
  primary source.** `https://www.iso20022.org/terms-use` could not be retrieved from this
  environment (repeated connection resets). Search results quote the site as saying ISO 20022
  material "is intended to be used and reproduced freely by all interested users under the ISO 20022
  Intellectual Property Right Policy", but that wording has not been read at source. T003 must read
  it, record it verbatim with a retrieval date in `src/main/resources/xsd/NOTICE.md`, and fall back
  to a build-time fetch against a pinned SHA-256 if redistribution turns out to be restricted —
  which would cost the offline build. Committing a schema whose licence has not been read is not
  something a public portfolio repository should do.

## Rejected alternatives

| Alternative | Why rejected |
|---|---|
| **BAH-wrapped business message: envelope root containing `AppHdr` (head.001.001.nn) + `Document`, signature in `AppHdr/Sgntr`** | The standards-faithful option and the one used in production (Mastercard's reference implementation, SWIFT/CBPR+ practice). Rejected because it contradicts the brief's stated contract — the body would no longer be a `pain.001` document — and because the outer envelope element is **not itself an ISO 20022 artefact**: `RequestPayload`, `BizMsgEnvlp` and similar are network- or vendor-specific, so we would have to define our own root and then be non-standard at the very layer we adopted the pattern for standards fidelity. It also adds two more schemas to acquire, license and compile for no functional gain in a system that does not route messages. Recorded as the correct shape for a system that actually sits on an interbank network. |
| **Detached signature in an HTTP header (JWS over the body, or an RFC 9421 message signature)** | Cleaner protocol engineering, trivially streamable, and it would remove the DOM-materialisation cost of ADR 0005. Rejected because the brief specifies an enveloped XMLDSig, and because moving the signature outside the document breaks the property that the signature travels with the message — a stored `raw_payload` would no longer be self-verifying at audit time. |
| **Signature as a sibling of `Document` under a project-defined envelope, without a BAH** | Gets the signature out of `SplmtryData` without the cost of `head.001`. Rejected as the worst of both: non-standard like the BAH option, without the BAH option's justification of matching real practice. |
| **Extend or patch the ISO schema to add a `Sgntr` element** | Would make validation pass against a schema that is no longer the published one, so "validated against the official XSD" would become false. Non-starter for a project whose credibility rests on that claim. |
| **Locate the signature by searching the whole document for any `ds:Signature`** | Convenient and the usual sample-code approach. Rejected because it is the enabling condition for XML signature wrapping: an attacker relocates a validly-signed subtree so the verifier and the business-logic reader walk different parts of the tree. Requiring one exact path removes the ambiguity. |

## References

- `pain.001.001.09` XSD, `SupplementaryDataEnvelope1` = `<xs:any namespace="##any" processContents="lax"/>` — inspected directly from a published copy of the schema at https://raw.githubusercontent.com/fortesp/xsd2xml/master/tests/resources/pain.001.001.09.xsd (to be replaced in T003 by the copy retrieved from the ISO 20022 archive)
- ISO 20022 message archive — https://www.iso20022.org/catalogue-messages/iso-20022-messages-archive
- ISO 20022 Business Application Header (BAH) — https://www.iso20022.org/catalogue-messages/additional-content-messages/business-application-header-bah
- ISO 20022 BAH FAQ — https://www.iso20022.org/sites/default/files/2020-10/BAH_FAQ_v11.pdf
- Mastercard `xmlsignverify-core-java`, signed/unsigned ISO 20022 message example — https://github.com/Mastercard/xmlsignverify-core-java/blob/master/docs/ISO20022_Example_Signed_Unsigned_Message.md
- ISO 20022 terms of use — https://www.iso20022.org/terms-use (**not retrievable from this environment; T003 must read and record it**)
- W3C XML Signature 1.1, enveloped-signature transform — https://www.w3.org/TR/xmldsig-core1/
