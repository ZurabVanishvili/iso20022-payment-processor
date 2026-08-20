# Threat model

Scope: the ingest path, the outbox and relay, and the two read endpoints. The downstream clearing
consumer is out of scope (`ARCHITECTURE.md` §8) and so is the network the service is deployed on.

The interesting attacker here is **whoever controls the inbound XML**. They choose every byte of the
request, they can send as many as they like, and they may hold a private key. Everything below is
written from that position.

## Assets

| Asset | Why it matters | Where it lives |
|---|---|---|
| Payment instructions | Money moves because of them. A forged or altered one is fraud; a lost one is a payment that silently never happened | `payment_instruction`, `payment_outbox`, Kafka |
| The raw signed document | The only thing that can re-prove a signature at audit time | `payment_instruction.raw_payload` |
| Customer PII | Debtor and creditor names, addresses, IBANs | inside `raw_payload` and the rendered `pacs.008` |
| Trust anchors | Whoever controls these controls who may submit payments | PEM bundle mounted at runtime |
| Availability of ingest | A payments intake that is down is an outage for every customer | the running service |

## Trust boundaries

```mermaid
flowchart LR
    attacker["Attacker<br/>controls the inbound XML"]
    corp["Corporate customer"]

    subgraph untrusted["Untrusted"]
        attacker
        corp
    end

    subgraph edge["Boundary 1 - the request"]
        bounded["bounded read + 1 MiB cap"]
        parse["hardened parse"]
        xsd["XSD validation"]
        sig["signature verification"]
        trust["PKIX trust"]
        mappable["pacs.008 mappability"]
    end

    subgraph trusted["Trusted once past the boundary"]
        db[("PostgreSQL")]
        relay["relay"]
    end

    broker["Kafka"]

    attacker --> bounded
    corp --> bounded
    bounded --> parse --> xsd --> sig --> trust --> mappable --> db
    db --> relay --> broker
```

Everything before `db` treats its input as hostile. Everything after it assumes validity, which is
only safe because nothing reaches it without crossing all six checks in that order.

## What an attacker who controls the inbound XML can try

| Attempt | Control | Where |
|---|---|---|
| **Billion laughs** — nested entity expansion to exhaust memory | `disallow-doctype-decl=true`. With no DTD there is no entity declaration, so expansion is *unreachable* rather than bounded. Rejected `400` in milliseconds | `HardenedXmlParser`, ADR 0005 |
| **XXE — read a local file** (`file:///etc/passwd`) | External general and parameter entities disabled, `ACCESS_EXTERNAL_DTD=""`, plus an `EntityResolver` that throws unconditionally | `HardenedXmlParser` |
| **XXE — SSRF via an `http://` entity** | Same controls. Proven by a test that runs a real listener and asserts **zero** connections | `PaymentInstructionIngestTest` |
| **Signature wrapping** — relocate a validly-signed subtree so the verifier and the business logic read different trees | The signature is located by **exact path** (`Document/CstmrCdtTrfInitn/SplmtryData/Envlp/ds:Signature`), never by searching. A relocated signature is simply not found. A second `ds:Signature` anywhere makes the document ambiguous and it is refused rather than one being chosen | `XmlSignatureVerifier` |
| **Partial-coverage signature** — sign one fragment, leave the rest unsigned | Exactly one `ds:Reference`, and its URI must be `""`. Checked *before* validation runs | `XmlSignatureVerifier` |
| **Self-signed certificate** — a cryptographically perfect signature from a key made moments ago | PKIX path validation to a configured trust anchor, reported as `certificate-untrusted` and never as `signature-invalid`. This is the default-on vulnerability in most published XMLDSig examples | `CertificateTrustValidator`, ADR 0004 |
| **Expired certificate** | Validity checked and reported separately as `certificate-expired`, so the operator response ("renew") is distinguishable from ("who are you") | `CertificateTrustValidator` |
| **TOCTOU — validate one tree, act on another** | One parse. Validation, signature verification and JAXB binding all run against the same DOM object | ADR 0005 |
| **Replay a captured message** | `GrpHdr/MsgId` is the primary key and is inside the signed region. A replay returns `202` with the original `Location` and writes nothing — no second payment | ADR 0002 |
| **`MsgId` collision** — reuse a reference for different content | `409` with both payload digests. Loud, because silently accepting either one loses a real instruction | ADR 0002 |
| **Log injection** — forge log entries via a crafted correlation id | `X-Correlation-Id` is honoured only if it parses as a UUID; anything else is replaced. Logs are structured JSON, so a newline could not break the record format even if one arrived | `CorrelationId` |
| **Oversized body / slowloris-style memory pressure** | The body is read with a bounded loop that stops at the cap, plus an early `Content-Length` rejection. A chunked body with no `Content-Length` is the case that separates a real limit from a decorative one, and it has its own test | `PaymentInstructionController` |
| **CPU exhaustion** — flood the CPU-bound validate-and-verify path | Bounded admission control sheds with `429` + `Retry-After`. Virtual threads make blocking cheap and do nothing for RSA and XSD work, so without this the service degrades for everyone instead of refusing some | `AdmissionControl`, T014 |
| **Poison message to stall the queue** | A failing outbox row is retried with capped exponential backoff, then **moved out of the outbox** into the dead-letter table. The relay never sees it again, so nothing queues behind it | ADR 0001, T011 |
| **Force a partial write by killing the process** | Instruction, history and every outbox row commit in one local transaction; nothing publishes inside it. Proven under real `SIGKILL` mid-load, asserted per `MsgId` | ADR 0001, T016 |
| **Read another customer's payment data via the API** | The status response is a projection carrying no payload, no account identifier and no party name; the DLQ carries failure history and never the payload. Both are asserted by tests that scan responses for the fixture's own PII | T010, T011 |
| **SQL injection** | Every statement is parameterised. No string concatenation reaches a query | repositories |

## Accepted residual risks

These are decisions, not oversights. Each is recorded where the decision was made.

| Risk | Why it is accepted | Consequence if exploited |
|---|---|---|
| **No certificate revocation checking** (CRL/OCSP) | Revocation requires a runtime call to a third party on the ingest path. Fail-open makes the check theatre; fail-closed turns someone else's outage into a payments outage. Doing it properly needs stapling or a cached CRL with its own refresh, monitoring and staleness policy — a project in itself (ADR 0004) | A certificate revoked after issuance is accepted until it expires. **This is the largest single gap in the design** |
| **No authorisation on the read endpoints** | There is no identity model here at all; trust is established by the message signature on the write path only (`ARCHITECTURE.md` §8) | Anyone who can reach the service and guess a `MsgId` can see that instruction's status and history — though not its payload, amounts, parties or accounts |
| **`MsgId` squatting** | The idempotency key is chosen by the submitter and there is no per-submitter namespace | A hostile submitter can occupy a `MsgId` and cause a legitimate later submission to `409`. Denial of service against one reference, not disclosure |
| **No encryption at rest** | Out of scope; a deployment concern satisfied by disk or database encryption below this service | `raw_payload` holds names, addresses and IBANs in the clear to anyone with database access |
| **No retention or erasure** | Nothing is ever deleted (`ARCHITECTURE.md` §8) | PII accumulates indefinitely. A GDPR erasure request has no mechanism behind it |
| **At-least-once delivery** | The alternative is losing payments (ADR 0001) | A duplicate `pacs.008` reaches the clearing side if a crash lands between the broker ack and the marking commit. Consumers **must** deduplicate on `(msg_id, pmt_inf_id)` |
| **No event ordering** | `SKIP LOCKED` trades global order for concurrent relays | Consumers must be order-independent, or the relay must run as a single instance |
| **The compose stack ships TEST-ONLY trust anchors** | So `docker compose up` works with nothing else installed, which is a stated requirement | The matching private key is committed to this repository. **Anyone can sign a document the demo stack accepts.** A real deployment mounts its own bundle; the service refuses to start without one |
| **Schema provenance unverified** | `iso20022.org` was unreachable from the build environment (`src/main/resources/xsd/NOTICE.md`) | The shipped XSDs came from third-party mirrors. If they differ from the official ones, every validation decision is against the wrong grammar |

## What would change first

If this were going to production, in order: certificate revocation, then authentication and
per-record authorisation on the read endpoints, then encryption at rest with a retention policy.
The first is a correctness gap in the trust model; the other two are the difference between a
reference implementation and a system that holds real customer data.
