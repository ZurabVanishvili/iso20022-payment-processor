# 0005. One hardened parse shared by validation, verification and binding

Status: Accepted
Date: 2026-08-19

## Context

Three things must happen to an inbound document before it is trusted: validate it against the
`pain.001.001.09` XSD, verify its enveloped XMLDSig, and bind it to JAXB objects. Each of these has
an obvious standalone implementation, and each of those implementations parses the XML itself:

- `Validator.validate(new StreamSource(bytes))` parses.
- `DocumentBuilder.parse(bytes)` to get a DOM for `XMLSignatureFactory` parses.
- `Unmarshaller.unmarshal(new StreamSource(bytes))` parses.

Wire those three together in the natural way and the same untrusted bytes are parsed three times, by
three factories, each of which must be independently hardened. That produces two distinct defects.

**The security defect.** JAXP's defaults are unsafe: `DocumentBuilderFactory`, `SAXParserFactory`,
`SchemaFactory`, `TransformerFactory` and `XMLInputFactory` each resolve DTDs and external entities
unless told not to, and each is configured differently. Three parsers means three chances to miss
one, and the one that is missed is the one an attacker uses. The brief mandates an explicit test for
billion-laughs and external-entity payloads; a test proving one parser is hardened says nothing
about the other two.

**The correctness defect, which is the more interesting one.** If the bytes are parsed once to
verify the signature and parsed again to bind, the object graph that reaches the domain is not
provably the object graph that was verified. This is a time-of-check/time-of-use gap. It is not
merely theoretical: XML signature wrapping attacks exploit exactly the assumption that "the document
I verified" and "the document I processed" are the same document, when in fact one component walked
the tree looking for a `ds:Signature` and another walked it looking for business content, and an
attacker arranged for those to be different subtrees.

## Decision

**Parse once. Validate, verify and bind against that single DOM.**

```
bytes ──► SHA-256 (raw, for idempotency — ADR 0002)
      └─► DocumentBuilder.parse(...)  ──► Document dom   [ONE parse, hardened]
                                            ├─► Validator.validate(new DOMSource(dom))
                                            ├─► XMLSignatureFactory.unmarshalXMLSignature(
                                            │       new DOMValidateContext(key, sigNodeOf(dom)))
                                            └─► Unmarshaller.unmarshal(dom, Document.class)
```

The one `DocumentBuilderFactory` is configured, at construction, with:

| Setting | Value |
|---|---|
| `XMLConstants.FEATURE_SECURE_PROCESSING` | `true` |
| `http://apache.org/xml/features/disallow-doctype-decl` | `true` |
| `http://xml.org/sax/features/external-general-entities` | `false` |
| `http://xml.org/sax/features/external-parameter-entities` | `false` |
| `http://apache.org/xml/features/nonvalidating/load-external-dtd` | `false` |
| `XMLConstants.ACCESS_EXTERNAL_DTD` | `""` |
| `XMLConstants.ACCESS_EXTERNAL_SCHEMA` | `""` |
| `setXIncludeAware` | `false` |
| `setExpandEntityReferences` | `false` |
| `setNamespaceAware` | `true` |
| `EntityResolver` | one that throws unconditionally — a belt-and-braces assertion that nothing external is ever fetched |

`disallow-doctype-decl=true` is the load-bearing one: with no DTD there is no entity declaration, so
billion-laughs is not bounded, it is unreachable. The remaining settings exist so that the hardening
does not depend on a single feature name being honoured by whichever JAXP implementation is on the
classpath.

Ordering is fixed: **validate, then verify, then bind.** Schema validation is the cheaper check and
it establishes structure, so an attacker cannot reach the cryptographic code with arbitrary
structure. Binding runs last, on a document that is by then both schema-valid and signed by a
trusted key.

The compiled `Schema` is built once at startup and shared (`Schema` is thread-safe); a `Validator`
is obtained per request (`Validator` is not). The `DocumentBuilderFactory` is shared and a
`DocumentBuilder` obtained per request, for the same reason.

## Consequences

### Positive

- The TOCTOU gap is closed structurally rather than by discipline. There is no second parse to
  disagree with the first, so "the document that was verified" and "the document that was bound" are
  the same object identity, not two objects believed to be equal.
- Hardening lives in exactly one place and is covered by one test suite. A reviewer checks one
  factory configuration, not three, and the XXE test genuinely covers the whole ingest path rather
  than one arm of it.
- Roughly a third of the parse cost. At the 500 req/s target, against the benchmark fixture of two
  `PmtInf` blocks of five transactions each (`ARCHITECTURE.md` §7), parsing is a measurable fraction
  of the CPU budget — and the CPU budget is what the p99 latency target is spent on.
- Validation errors carry XPath naturally, because the error handler is attached to a validation of
  a DOM whose nodes can be located.
- The `ds:Reference URI=""` requirement (ADR 0004) becomes checkable against the same tree, so
  "which subtree did the signature actually cover" has one answer.

### Negative / accepted cost

- **The whole document is materialised in memory as a DOM.** A DOM is roughly 5–10× the byte size of
  the source. This rules out streaming and makes the request body cap (`ARCHITECTURE.md` §7, 1 MiB)
  a hard requirement rather than a nicety: typical instructions are a few KB, but a caller may send
  anything up to the cap, and a handful of cap-sized concurrent requests against an unbounded thread
  count is an out-of-memory condition. The cap is enforced before the parse, and admission control
  bounds concurrency — the two together are what make the memory ceiling calculable.
- The gain is bounded by document size, so it does not scale to genuinely large batch files. A
  system ingesting 100 MB `pain.001` files would need a streaming design and would have to solve the
  TOCTOU problem differently — probably by verifying a detached signature over the raw bytes first
  and streaming afterwards.
- `Unmarshaller.unmarshal(Node)` binds without re-validating, which means the JAXB layer is trusting
  that step 1 ran. That trust is real and is enforced by the use case's ordering, not by the type
  system. It is the one place where a future refactor could reintroduce the gap, and it is called out
  in the slice acceptance criteria.
- Slightly unusual code shape. Most Spring examples take `@RequestBody Document` and let the message
  converter parse — which is exactly the path this ADR forbids, because that converter's parser is
  not ours to configure. Ingest therefore reads the body from `HttpServletRequest` with a bounded
  read, which a reviewer will notice and which this ADR exists to explain. (`@RequestBody byte[]`
  would not do either: Spring's converter buffers the entire body into heap before any handler code
  runs, and Tomcat's `maxPostSize` applies only to form-encoded bodies, so the size cap would be
  checked against an array that already exists — a limit that reads as protection and provides none.)
- **"One hardened factory" became two.** Producing an XPath for each schema violation requires
  replaying the DOM as SAX events into a `ValidatorHandler`, because a `Validator` driven from a
  `DOMSource` reports line `-1` and no path. That replay uses an identity `Transformer`, so a
  `TransformerFactory` now exists alongside the `DocumentBuilderFactory` and is hardened the same way
  (`FEATURE_SECURE_PROCESSING`, `ACCESS_EXTERNAL_DTD`, `ACCESS_EXTERNAL_STYLESHEET`). It performs no
  parse and reads no bytes — it walks the tree the first parse produced — so the TOCTOU property this
  ADR exists to protect is untouched. Recorded here rather than left for a reviewer to discover,
  because an ADR that overclaims is worse than one that admits an exception.

## Rejected alternatives

| Alternative | Why rejected |
|---|---|
| **Parse three times, harden each factory** | The status quo this ADR rejects. Leaves the TOCTOU gap open, triples the hardening surface, triples the parse cost, and makes the mandated XXE test misleading — it would pass while proving only that one of three parsers is safe. |
| **Let Spring's `Jaxb2RootElementHttpMessageConverter` bind the request body directly** | The idiomatic Spring answer, and unusable here. The converter parses before any code of ours runs, using a parser configured by the framework, so XXE hardening and signature verification would both happen *after* an unhardened parse of untrusted input. It also discards the raw bytes, which ADR 0002 needs for the idempotency digest and which the audit trail needs verbatim. |
| **Verify the signature first, then validate against the XSD** | Defensible — it refuses to spend schema-validation CPU on unauthenticated input. Rejected because it inverts the cost order: signature verification (RSA plus canonicalisation) is the more expensive operation, so an attacker sending garbage would consume more work per request, not less. Validating first also means the signature code only ever sees documents of known structure, which is a smaller attack surface for the more security-sensitive component. |
| **Streaming validation with StAX (`XMLStreamReader`), no DOM** | Lower memory, and the right answer for large files. Rejected because enveloped XMLDSig verification is inherently non-streaming: the signature covers the whole document minus itself, so the tree must be materialised to canonicalise it. A streaming validator followed by a DOM parse for verification is simply the three-parse design again, wearing a better memory profile. |
| **Bound entity expansion (`jdk.xml.entityExpansionLimit`) instead of disallowing DTDs** | Turns billion-laughs from impossible into merely expensive, and leaves external-entity resolution as a separate switch that must also be found. `disallow-doctype-decl=true` removes the entire class in one setting. There is no legitimate `pain.001` containing a DTD. |
| **Canonicalise once and hash the canonical form for idempotency** | Would reuse the parse for the digest too. Rejected in ADR 0002: the digest must be over raw bytes, computed *before* the parse, precisely so that the idempotency decision does not depend on parser behaviour over untrusted input. |

## References

- `javax.xml.XMLConstants` — `FEATURE_SECURE_PROCESSING`, `ACCESS_EXTERNAL_DTD`, `ACCESS_EXTERNAL_SCHEMA` (Java SE 21) — https://docs.oracle.com/en/java/javase/21/docs/api/java.xml/javax/xml/XMLConstants.html
- OWASP XML External Entity Prevention Cheat Sheet (JAXP factory-by-factory settings) — https://cheatsheetseries.owasp.org/cheatsheets/XML_External_Entity_Prevention_Cheat_Sheet.html
- W3C XML Signature Syntax and Processing 1.1, enveloped signature transform — https://www.w3.org/TR/xmldsig-core1/
- `javax.xml.validation.Validator` / `Schema` thread-safety (Java SE 21) — https://docs.oracle.com/en/java/javase/21/docs/api/java.xml/javax/xml/validation/Schema.html
- ADR 0002 (raw-byte digest), ADR 0004 (signature and trust checks)
- Project brief, technical constraints: "XXE protection is mandatory and must be covered by an explicit test"
