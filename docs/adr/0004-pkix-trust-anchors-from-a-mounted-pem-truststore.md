# 0004. Trust anchored in a mounted PEM truststore, validated as two distinct checks

Status: Accepted
Date: 2026-08-19

## Context

The inbound `pain.001` carries an enveloped XMLDSig whose `KeyInfo/X509Data` contains the signer's
certificate — supplied by the same untrusted party that supplied the document. Verifying that the
signature matches that certificate proves only that whoever holds that private key produced the
document. It proves nothing about who they are.

This is the classic and frequently-shipped mistake in XML signature code: `XMLSignature.validate()`
returns `true`, the code logs "signature valid", and an attacker who self-signed a certificate ten
seconds ago is authenticated. The two questions — *is this signature cryptographically sound* and
*is the key that made it one we trust* — are independent, and the brief is explicit that they must
fail with two distinct error codes.

A third question, certificate validity in time, is separable again: a certificate that chains
correctly to a trusted anchor but expired last month is a different operational situation
(the client needs to renew) from one that never chained at all (the client is unknown or hostile),
and the operator response differs.

## Decision

**Three checks, three outcomes, in this order.** All three return `401`; the `ProblemDetail.type`
distinguishes them.

1. **Core signature validation.** `XMLSignatureFactory` from the JDK (`java.xml.crypto`) with the
   secure validation mode explicitly asserted on the `DOMValidateContext`
   (`org.jcp.xml.dsig.secureValidation` = `TRUE`; it is already the JDK default since JDK 17, and we
   set it anyway so the guarantee is visible in the code and survives a policy change). The
   signature is validated against the DOM produced by the single hardened parse (ADR 0005) — never
   a re-parse. The `ds:Reference` URI must be `""`; any other reference target is rejected before
   validation rather than followed.
   Failure → `urn:...:signature-invalid`. Absent signature → `urn:...:signature-missing`.

2. **Certificate path validation.** Build a `CertPath` from `KeyInfo/X509Data` and validate it with
   `CertPathValidator` (PKIX) against a `PKIXParameters` set whose `TrustAnchor`s are loaded at
   startup from a **PEM bundle mounted into the container** at a configured path. Revocation
   checking is disabled explicitly and deliberately (see costs).
   Failure to build to an anchor → `urn:...:certificate-untrusted`.

3. **Validity window.** Checked at `now()` as part of PKIX validation, but surfaced separately.
   Expired or not-yet-valid → `urn:...:certificate-expired`.

The trust anchors are configuration, not code and not a build artefact: a PEM file supplied by
`.env`/volume mount, empty by default, so the service **refuses to start** rather than starting with
an empty trust set that would reject every message with a misleading `certificate-untrusted`. Test
anchors live in `src/test/resources/` and are labelled `TEST-ONLY-DO-NOT-USE-IN-PRODUCTION`.

## Consequences

### Positive

- The distinction that actually matters is visible in the API. An operator seeing
  `certificate-untrusted` in the logs knows to look at the truststore; seeing `signature-invalid`
  they know the document was tampered with or the client's signing is broken. Collapsing both into
  "401 unauthorized" would cost a support cycle every time.
- Trust is a deployment concern, so rotating or adding a counterparty is a file change and a
  restart, not a release. No certificate material is ever committed except explicitly-labelled test
  keys.
- Refusing to start with an empty truststore converts a silent misconfiguration — every message
  rejected, no obvious cause — into an immediate, unmissable boot failure.
- Using the JDK's own XMLDSig implementation rather than a third-party stack means secure validation
  mode, algorithm restrictions and reference limits come from `jdk.xml.dsig.secureValidationPolicy`,
  a security property that a platform team can audit and tighten without touching this code.

### Negative / accepted cost

- **No revocation checking.** A certificate revoked after issuance is still accepted until it
  expires. CRL and OCSP both require a runtime network call to a third party on the critical ingest
  path, which would put the 200 ms p99 target at the mercy of someone else's availability and would
  need its own caching, timeout and fail-open/fail-closed decision — a project in itself. This is
  the single largest accepted security gap and is recorded as residual risk in
  `docs/THREAT_MODEL.md`, not glossed as "future work".
- **Certificate validity is judged against the application clock**, the one deliberate exception to
  the database-time rule in `ARCHITECTURE.md` §6. A host with badly skewed time will accept an
  expired certificate or reject a valid one. Accepted because the alternative — passing a
  database-sourced timestamp into PKIX validation — buys accuracy measured in seconds against a
  validity window measured in years.
- **Trusting `KeyInfo` for the certificate at all.** The signer supplies their own certificate; we
  only decide whether to believe it. An alternative is to ignore `KeyInfo` entirely and look the
  signer's certificate up by a configured identifier. That is stricter, and it is not done here —
  see rejected alternatives.
- No support for signer-specific authorisation. Any certificate chaining to any configured anchor
  may submit any instruction. There is no mapping from certificate subject to permitted submitter,
  which is consistent with `ARCHITECTURE.md` §8 but is a real limitation.
- The signer's subject DN and serial are persisted on the instruction row for audit. That is
  personal data about a named individual or organisation and is subject to the same PII handling
  note as the payload.

## Rejected alternatives

| Alternative | Why rejected |
|---|---|
| **Signature validation only; treat a valid signature as authentication** | This is the vulnerability, not an alternative. Any attacker can generate a keypair and a self-signed certificate, sign a well-formed `pain.001`, and be authenticated. Named here because it is what a large fraction of published XMLDSig examples actually do, and because "the signature is valid" reads convincingly in a code review. |
| **A JKS/PKCS12 truststore instead of a PEM bundle** | Functionally equivalent and marginally more conventional in Java. Rejected on operability: a PEM bundle is diffable, `cat`-able, and appendable by an operator with no `keytool` incantation, and it is what every other component in a container stack already consumes. A binary keystore also invites a password, which invites a secret, which invites a secret in the repository. |
| **Pinning the signer's certificate directly (no chain, no CA)** | Stricter and simpler to reason about, and it removes the revocation gap entirely — an untrusted certificate is one not in the pin set. Rejected because it makes every counterparty certificate renewal a coordinated deployment on both sides, which does not survive contact with more than one client. The brief also specifies a trust *anchor* and chain validation, which is the deliberate choice for a system expecting multiple submitters. |
| **Ignore `KeyInfo`; resolve the certificate from a configured registry keyed by `InitgPty`** | Genuinely stronger: the attacker cannot influence which key is used at all, only whether their signature matches it. Rejected as out of proportion here — it requires a submitter registry, an identifier-to-certificate mapping, and a rotation protocol, none of which the brief asks for, and it would make the trust-anchor requirement moot. Recorded as the correct direction for a system with a fixed, small set of known submitters. |
| **Enable CRL/OCSP revocation checking** | The security-correct answer, rejected on the latency budget and on the fail-open/fail-closed problem: fail-open makes the check theatre, fail-closed makes a third party's outage into a payments outage. Doing it properly needs OCSP stapling or a cached CRL with its own refresh, monitoring and staleness policy. Out of scope, and stated as such rather than silently omitted. |
| **Verify the signature before XSD validation** | Would mean running signature verification over a document not yet known to be schema-valid. Rejected in ADR 0005: both run against one hardened parse, and schema validation runs first so that malformed structure is rejected by the cheaper check. |

## References

- `javax.xml.crypto.dsig` package summary (Java SE 21) — https://docs.oracle.com/en/java/javase/21/docs/api/java.xml.crypto/javax/xml/crypto/dsig/package-summary.html
- `DOMValidateContext` — secure validation mode, `org.jcp.xml.dsig.secureValidation`, and the `jdk.xml.dsig.secureValidationPolicy` security property (Java SE 21) — https://docs.oracle.com/en/java/javase/21/docs/api/java.xml.crypto/javax/xml/crypto/dsig/dom/DOMValidateContext.html
- JDK-8259801, "Enable XML Signature secure validation mode by default" — https://github.com/openjdk/jdk/commit/baf46bac41f11c01691c4d4c77b24f76fedb5926
- JDK-8301544, system property to toggle XML Signature secure validation mode — https://bugs.openjdk.org/browse/JDK-8301544
- W3C XML Signature Syntax and Processing 1.1 — https://www.w3.org/TR/xmldsig-core1/
- Exclusive XML Canonicalization 1.0 — https://www.w3.org/TR/xml-exc-c14n/
- RFC 5280, Internet X.509 PKI Certificate and CRL Profile — https://www.rfc-editor.org/rfc/rfc5280.html
- Mastercard `xmlsignverify-core-java`, signed ISO 20022 message example (exc-c14n, `rsa-sha256`, enveloped-signature transform) — https://github.com/Mastercard/xmlsignverify-core-java/blob/master/docs/ISO20022_Example_Signed_Unsigned_Message.md
- Project brief requirement 3 — `goals/01-iso20022-payment-processor.md`
