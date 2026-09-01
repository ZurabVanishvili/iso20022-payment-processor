# PROGRESS

Append-only. Newest entries at the bottom.

## 2026-08-19 — planning

**Command:** `/plan-goal goals/01-iso20022-payment-processor.md`
**Gate result:** n/a — no code written, no build to run.

**Files created**

- `docs/ARCHITECTURE.md`
- `docs/adr/0001-transactional-outbox-for-publish-atomicity.md`
- `docs/adr/0002-msgid-and-payload-digest-as-idempotency-key.md`
- `docs/adr/0003-kafka-over-activemq-artemis.md`
- `docs/adr/0004-pkix-trust-anchors-from-a-mounted-pem-truststore.md`
- `docs/adr/0005-single-hardened-parse-for-validate-verify-bind.md`
- `docs/adr/0006-signature-carried-in-supplementarydata-not-the-bah.md`
- `TASKS.md` (T001–T017)
- `PROGRESS.md`
- `.git-commit-msg.txt`

**Facts verified against primary sources — do not re-derive**

- `pain.001.001.09` structure, read directly from the XSD:
  `Document → CstmrCdtTrfInitn (CustomerCreditTransferInitiationV09) → GrpHdr (GroupHeader85) +
  PmtInf (PaymentInstruction30, 1..n) + SplmtryData (0..n)`.
- `GroupHeader85` = `MsgId (Max35Text, 1..35 chars)`, `CreDtTm`, `Authstn?`, `NbOfTxs
  (Max15NumericText)`, `CtrlSum? (DecimalNumber)`, `InitgPty`, `FwdgAgt?`.
- `PaymentInstruction30` = `PmtInfId (Max35Text)`, `PmtMtd`, `BtchBookg?`, `NbOfTxs?`, `CtrlSum?`,
  `PmtTpInf?`, `ReqdExctnDt`, `PoolgAdjstmntDt?`, `Dbtr`, `DbtrAcct`, `DbtrAgt`, `DbtrAgtAcct?`,
  `InstrForDbtrAgt?`, `UltmtDbtr?`, `ChrgBr?`, `ChrgsAcct?`, `ChrgsAcctAgt?`,
  `CdtTrfTxInf (1..n)`.
- **`SupplementaryDataEnvelope1` is `<xs:any namespace="##any" processContents="lax"/>`** — this is
  the fact that makes an enveloped `ds:Signature` inside `SplmtryData/Envlp` valid against the
  unmodified official schema. Everything in ADR 0006 rests on it.
- JDK 21 `javax.xml.crypto.dsig` enables secure validation by default
  (`org.jcp.xml.dsig.secureValidation`), governed by the `jdk.xml.dsig.secureValidationPolicy`
  security property. A system property, if set, supersedes the `DOMValidateContext` property.
- Kafka 4.0.0 (2025-03-18) removed ZooKeeper entirely; KRaft is the only mode. One broker
  container, no ZooKeeper container.
- Testcontainers: `org.testcontainers.containers.KafkaContainer` is **deprecated**. Use
  `org.testcontainers.kafka.KafkaContainer` for `apache/kafka` images or
  `org.testcontainers.kafka.ConfluentKafkaContainer` for `confluentinc/cp-kafka`. Bootstrap-server
  strings from the new classes have **no protocol prefix**; the old ones did.
- JAXB codegen for Spring Boot 3 / Jakarta: `org.jvnet.jaxb:jaxb-maven-plugin` (4.x). Binding files
  must use the `https://jakarta.ee/xml/ns/jaxb` namespace, not `http://java.sun.com`.

**Decisions taken with the human this session** (both recorded as ADRs)

- Signature lives at `Document/CstmrCdtTrfInitn/SplmtryData/Envlp/ds:Signature`, `URI=""`. Request
  body stays a bare `pain.001` document. BAH `AppHdr/Sgntr` rejected — ADR 0006.
- Emission grain: one `pacs.008` per `PmtInf` block. Outbox unique key `(msg_id, pmt_inf_id)`,
  Kafka record key `msg_id`.

**Open blocker carried into T003**

`https://www.iso20022.org/terms-use` **could not be fetched from this environment** — repeated
`ECONNRESET`, both via WebFetch and curl. Search results quote the site as saying ISO 20022 material
"is intended to be used and reproduced freely by all interested users under the ISO 20022
Intellectual Property Right Policy", but that wording has **not** been read at source. T003 must
read it, record it verbatim with a retrieval date in `src/main/resources/xsd/NOTICE.md`, and fall
back to a pinned-digest fetch script if redistribution turns out to be restricted. Do not commit the
schemas before this is done.

**Traps for the next session**

- The `pain.001.001.09.xsd` currently referenced in ADR 0006 is a third-party published copy
  (`raw.githubusercontent.com/fortesp/xsd2xml`) used only to inspect the content model. T003 must
  replace it with the copy from the ISO 20022 archive and record both digests.
- `Schema` is thread-safe and must be built once at startup; `Validator` is not and must be
  per-request. Getting this backwards costs two orders of magnitude of throughput and will only show
  up in T013.
- Generated JAXB sources must be excluded from JaCoCo, Checkstyle and SpotBugs in T003, or T003's
  own gate fails for a coverage reason that looks like a test problem and is not.
- T016 cannot be an in-JVM `@SpringBootTest` — the application has to run in a container that the
  test can `docker kill`. Budget for a compose-based harness driven from the test JVM.
- **Do not compute terminal instruction status as "no non-`SENT` outbox rows remain".** This was in
  the first draft of the architecture and is wrong twice over: dead-lettering *deletes* the outbox
  row, so a partially dead-lettered instruction satisfies the predicate and is mis-reported as
  `PUBLISHED`; and two relay instances holding one row each for the same `msg_id` never see each
  other's uncommitted `SENT` under `READ COMMITTED`, so the instruction sticks at `ACCEPTED`
  forever. The design counts `SENT` outbox rows plus dead-letter rows against `nb_of_pmt_inf`, in a
  sweeper that runs in its own transaction independent of the claim — ARCHITECTURE.md §4.2b, T012.

**Next concrete action**

Run `/slice T001`.

## 2026-08-19 — T001 build scaffold and quality gate

**Status:** `[x]` DONE. Gate: `./mvnw -B clean verify` → **BUILD SUCCESS**, 3 tests passed,
0 Checkstyle violations, SpotBugs clean, total 44 s.

**Files created**

`pom.xml` · `.gitattributes` · `config/checkstyle/checkstyle.xml` ·
`config/checkstyle/suppressions.xml` · `config/spotbugs/exclude.xml` ·
`src/main/java/dev/payments/iso20022/PaymentProcessorApplication.java` ·
`src/main/resources/application.yml` ·
`src/test/java/dev/payments/iso20022/ApplicationBootstrapTest.java` ·
`docs/ci/github-actions-verify.yml` · `mvnw`, `mvnw.cmd`, `.mvn/` (generated)

**Pinned versions — resolved from Maven Central, not recalled**

Spring Boot 3.5.16 (latest 3.x; 4.1.0 exists but the brief mandates 3.x). Boot 3.5.16 manages:
Testcontainers **1.21.4** (so `org.testcontainers.kafka.KafkaContainer` /
`ConfluentKafkaContainer` are available as ADR 0003 assumes), Flyway 11.7.2,
postgresql 42.7.11, kafka-clients 3.9.2, micrometer 1.15.12, micrometer-tracing 1.5.12,
opentelemetry 1.49.0, jakarta.xml.bind 4.0.5, junit-jupiter 5.12.2, assertj 3.27.7.
Plugins pinned in properties: spotless 3.10.0 + palantir-java-format 2.97.0,
checkstyle-plugin 3.6.0 + checkstyle 14.0.0, spotbugs-maven-plugin 4.10.3.0, jacoco 0.8.15.
springdoc for Boot 3.x is the **2.x** line (2.9.0) — 3.x is for Boot 4. Do not take the
bare "latest" from Central for springdoc.

**Three gate failures and their root causes — all cost time, all now permanent**

1. Spotless failed on every file: working tree is CRLF, Spotless targeted LF. Fixed at the
   cause with `.gitattributes` (`* text=auto eol=lf`) plus `<lineEndings>UNIX</lineEndings>`
   in the Spotless config, so the gate result does not depend on which OS ran it.
   `.gitattributes` marks `*.xsd`, `*.xml`, `*.pem` as `-text`: the idempotency key is a
   SHA-256 over raw request bytes, so a normalised XML fixture would silently change its
   digest and break duplicate detection in a way that looks like a logic bug.
2. Checkstyle refused to start: `LineLength` has been a **Checker**-level module since
   Checkstyle 8.24 and is rejected under `TreeWalker`.
3. `HideUtilityClassConstructor` fired on `PaymentProcessorApplication`. It is not a utility
   class — `@SpringBootApplication` is also `@Configuration`, so Spring instantiates it and it
   must keep an accessible constructor. Suppressed for that one file in
   `config/checkstyle/suppressions.xml`, with the reason inline. The rule stays on everywhere else.

**Deviations from the plan, both recorded in TASKS.md**

- The JaCoCo threshold-enforcement proof moved T001 → T003. With only the excluded entry point
  present, `target/site/jacoco/jacoco.csv` is header-only: the bundle is empty, so a coverage
  rule cannot fail and the proof would be vacuous. Verified this is the actual state, not assumed.
- The CI workflow could not be written: `.claude/settings.json` denies `Edit(./.github/workflows/**)`.
  Delivered at `docs/ci/github-actions-verify.yml` for the human to install. **This AC is not met**
  and must not be reported as met until the file is in place and observed green.

**Traps for the next session**

- `spotless:check` runs at `verify`, so a formatting slip fails the gate *after* the tests pass.
  Run `./mvnw -B spotless:apply` before the gate rather than debugging a red build.
- SpotBugs logs `Skipping ... spotbugs report goal`; that is the *report*, not the analysis.
  `target/spotbugsXml.xml` confirms it analysed `target/classes`.

## 2026-08-19 — T002 compose stack and Flyway-owned schema

**Status:** `[x]` DONE. Gate: `./mvnw -B clean verify` → BUILD SUCCESS, 9 tests.
Cold start: **27 s** against a 30 s budget (`scripts/cold-start.sh`, images pre-pulled).

**Files:** `docker-compose.yml` · `Dockerfile` · `.env.example` · `.gitignore` ·
`scripts/cold-start.sh` · `src/main/resources/db/migration/V1__baseline.sql` ·
`src/main/resources/application.yml` · `src/test/.../support/PostgresIntegrationTest.java` ·
`src/test/.../SchemaBaselineTest.java` · pom (JPA, Flyway, postgresql, Testcontainers)

**The cold-start number was wrong the first time, and the fix matters**

The first script timed only the application's own boot and reported 24 s. The honest
measurement — the whole wall clock from `docker compose up`, which is what the brief asks for —
was **63 s**. Timing the easy part and reporting it as the target would have been the exact
kind of dishonesty this repo is meant to demonstrate the absence of. `scripts/cold-start.sh`
now runs `down`, pre-pulls images (a missing image once turned the measurement into 43 s, 36 s
of which was Docker fetching kafka-native), then times `up` → healthy.

Getting from 63 s to 27 s took three changes:

1. **`apache/kafka:4.0.0` → `apache/kafka-native:4.0.0`.** GraalVM native build of the same
   broker. JVM warm-up was the largest single contributor.
2. **The app no longer waits for Kafka** (`condition: service_started`, not `service_healthy`).
   This is a *design correction*, not a speed hack: the transactional outbox exists so that
   broker availability is not an ingest requirement (ADR 0001). Blocking startup on a healthy
   broker contradicts the property the architecture is built to provide, and would have been
   caught the first time anyone tested a broker outage.
3. **Class Data Sharing in the Dockerfile.** A training run (`-Djarmode=tools ... extract`,
   then `-XX:ArchiveClassesAtExit` with `-Dspring.context.exit=onRefresh`) cut application boot
   from **21.99 s to 5.70 s**. The training run excludes DataSource/JPA/Flyway autoconfiguration
   because there is no database at image-build time. Runtime uses `-Xshare:auto`, not
   `-Xshare:on`: a JVM or classpath change should make start-up slower, not impossible.

**Schema decision:** `V1__baseline.sql` creates `payment_instruction` and
`payment_instruction_status_history` in full. T007's planned `V2__instruction_idempotency.sql`
was dropped — splitting one table across two migrations with no deployed version in between is
churn dressed as additivity. TASKS.md updated to match.

`payment_instruction_status_history` deliberately has **no** unique constraint on
`(msg_id, to_status)`: append idempotency is behavioural (a row is written only when the guarded
status UPDATE reports one affected row). A constraint would turn a benign sweeper re-run into an
error the caller must catch and ignore, which would also hide a real double-transition.

## 2026-08-19 — T003 ISO 20022 schemas, JAXB codegen, hardened parser

**Status:** `[x]` DONE. Gate: BUILD SUCCESS, 32 tests, **85.3 % line coverage**.
Threshold enforcement proven: `-Djacoco.line.coverage=1.00` →
`Rule violated for bundle: lines covered ratio is 0.85, but expected minimum is 1.00` → BUILD FAILURE.

**Files:** `src/main/resources/xsd/{pain.001.001.09.xsd, pacs.008.001.09.xsd, NOTICE.md}` ·
`ingest/{HardenedXmlParser, Iso20022Schemas, IngestProperties, MalformedXmlException,
SchemaProvenanceInfoContributor}.java` · four test classes ·
`src/test/resources/fixtures/pain001/valid-two-payment-info.xml` · pom (jaxb-maven-plugin,
exclusions)

**pacs.008.001.08 could not be obtained — shipping `.09`**

`iso20022.org` is unreachable from this environment (five attempts, two clients, ECONNRESET or
timeout every time — **stop retrying it**). No published mirror of `.08` was found; a copy of
`.09` was. ADR 0007 records the decision and the consequence. Both schemas therefore come from
third-party mirrors, which `NOTICE.md` states outright along with the unverified licence.
**The NOTICE.md licence AC is NOT met** and must not be reported as met.

**The landmine this slice defused**

`pacs.008` requires elements `pain.001` does not carry: `GrpHdr/SttlmInf/SttlmMtd` (mandatory,
enum INDA/INGA/COVE/CLRG) and, per transaction, `IntrBkSttlmAmt`, `ChrgBr`, `CdtrAgt`, `Cdtr` —
the last two being `minOccurs="0"` in `pain.001`. A schema-valid `pain.001` can therefore be
**unmappable**. Discovering this inside T008 would have turned a mapping slice into a design
argument. ADR 0007 now fixes it: three configured values, and a `422`
`urn:...:unmappable-instruction` at ingest for what cannot be synthesised. `GeneratedBindingsTest`
pins the generated accessors so the T008 mapper cannot be written against a remembered API.

**Two SpotBugs findings, fixed at the cause**

`CT_CONSTRUCTOR_THROW` on `HardenedXmlParser` and `Iso20022Schemas`: both throw from their
constructors (a platform that cannot be hardened, a schema that will not compile). A subclass of
a class that throws mid-construction can observe the half-built object. Both are now `final`,
which is also just correct — "a more permissive parser" is precisely what must not exist.

**Traps for the next session**

- `Iso20022SchemasTest` reads the expected digests back out of `NOTICE.md` rather than
  re-typing them, so editing a schema without updating the notice fails the gate. Do not
  "fix" that test by hard-coding a digest.
- The generated root type is not `@XmlRootElement`. Bind with
  `unmarshaller.unmarshal(node, Document.class).getValue()`, never a re-parse from bytes.
- `SupplementaryDataEnvelope1.getAny()` returns `Object` (`@XmlAnyElement(lax = true)`), so a
  `ds:Signature` arrives as a DOM `Element`. That is what makes ADR 0006 work.

## 2026-08-19 — T004 ingest endpoint, XSD validation, XXE rejection, RFC 9457

**Status:** `[x]` DONE. Gate: BUILD SUCCESS, **47 tests**, 0 Checkstyle violations,
SpotBugs clean, **84.9 % line coverage**.

**Files:** `api/{ProblemType, ApiExceptionHandler}.java` ·
`ingest/{PaymentInstructionController, PaymentIngestService, Pain001Validator,
XsdValidationException, PayloadTooLargeException}.java` ·
`support/{Pain001Signer, TestXml}.java` + `Pain001SignerTest` ·
`ingest/PaymentInstructionIngestTest.java` · `scripts/generate-test-pki.sh` ·
`src/test/resources/pki/*` · pom (springdoc 2.9.0) · application.yml
(`spring.mvc.problemdetails.enabled`)

**Three things that would have shipped as false guarantees**

1. **The 413 was decorative.** `@RequestBody byte[]` makes Spring's converter buffer the entire
   body into heap *before* handler code runs, and Tomcat's `maxPostSize` applies only to
   form-encoded bodies — so `application/xml` had no limit at all. The cap would have been
   checked against an array that already existed, satisfying the AC's words and protecting
   nothing. The controller now reads from `HttpServletRequest.getInputStream()` with a bounded
   loop plus an early `Content-Length` rejection. `rejectsAnOversizedChunkedBodyWithoutBufferingItAll`
   streams **10 MB with no Content-Length** — the only shape that distinguishes a real limit from
   a decorative one. On a container sized by `MaxRAMPercentage` this was an OOM, not a 413.
2. **`Validator.validate(new DOMSource(dom))` cannot produce an XPath.** A DOM has no source
   positions, so `SAXParseException` reports line/column `-1` — and a line number is not an XPath
   anyway. The AC requires a non-empty `xpath` per violation, so this was a blocked AC, not a
   cosmetic one. `Pain001Validator` replays the DOM as SAX events into a `ValidatorHandler` with
   a path-tracking filter **upstream** of the validator (upstream matters: the filter must push
   the element before the validator can complain about it). Produces
   `/Document/CstmrCdtTrfInitn/PmtInf[2]/PmtMtd`, asserted by a test that breaks only the second
   `PmtInf`.
3. **The parser's throwing ErrorHandler is wrong for validation.** Reusing it yields the first
   violation only, and the AC demands one entry per violation. Validation uses a separate
   collecting handler that still throws on `fatalError`.

**ADR 0005 corrected.** It claimed hardening lives in exactly one factory. The XPath mechanism
adds a `TransformerFactory`, now hardened identically and recorded in the ADR's accepted costs.
It performs no parse — it walks the tree the first parse produced — so the TOCTOU property holds.

**The signer self-tests.** `Pain001SignerTest` signs and then validates its own output with
`XMLSignatureFactory`. Without it, a broken signer gives a green T004 (which does not verify
signatures) and then fails T005 on the *valid* fixture, where every instinct is to debug the
verifier. Two traps it encodes: serialise with `OutputKeys.INDENT="no"` (any whitespace the
serialiser invents was not in the signed tree), and sign into a `SplmtryData/Envlp` that already
exists — the envelope is momentarily empty and therefore not schema-valid standing alone, which
is fine because the digest input is never schema-validated.

**Two SpotBugs findings, both judged rather than reflexively suppressed**

- `CT_CONSTRUCTOR_THROW` on `PaymentIngestService` → made `final` (same fix as T003).
- `EI_EXPOSE_REP`/`EI_EXPOSE_REP2` on `AcceptedInstruction.instruction` → suppressed for that one
  class, with reasoning in the filter. A defensive copy would deep-clone an entire ISO 20022
  object graph twice per request against the 500 req/s budget, to guard an aliasing bug that
  cannot occur: the record is created by the pipeline, consumed once, never escapes the request.

**Checkstyle:** `ConstantName` now permits `log`/`logger` (SLF4J convention); `IllegalCatch`
suppressed in the *test support package only*, where helpers translate the JDK's checked-exception
zoo into `IllegalStateException` **with the cause** rather than swallowing anything.

**Trap for the next session:** `PaymentInstructionIngestTest` has an `@AfterEach` that scans every
error body the class produced for `java.`, `\tat `, `org.springframework`, `SELECT `, `Caused by`.
Any new error path added anywhere must keep that green — it is the leak check for the whole suite.

## 2026-08-19 — T005 XMLDSig core validation

**Status:** `[x]` DONE. Gate: BUILD SUCCESS, 57 tests, 83.7 % coverage.

**Files:** `signature/{XmlSignatureVerifier, SignatureRejectedException}.java` ·
`signature/SignatureVerificationTest.java` · `PaymentIngestService` (verify step) ·
`ApiExceptionHandler` (401 handler)

**Design notes worth keeping**

- The signature is located by **exact path**, never by searching the tree for a `ds:Signature`.
  Searching is the enabling condition for signature wrapping. A relocated signature is therefore
  reported `signature-missing`, not `signature-invalid`: from our side there is no signature where
  a signature is read from, and calling it invalid would imply we tried to verify it.
- `requireSingleWholeDocumentReference` rejects anything but one `URI=""` reference **before**
  validation runs. A fragment reference would let a signature cover a chosen subtree while the
  rest of the document went unsigned — the document verifies and still does not mean what it says.
- One `SignatureRejectedException` carrying a `ProblemType`, rather than four exception classes.
  The distinction the caller sees is preserved; three extra files and one more place for the
  mapping to drift are not.

**An AC that could not be met as written, and why the fix is better**

"A document carrying two `ds:Signature` elements returns 401" failed with **400**. Root cause:
`Envlp` is `<xs:any maxOccurs="1">`, so two signatures in one envelope is a *schema* violation
caught before the verifier runs. The test was building an unrealistic document. `SplmtryData` is
`maxOccurs="unbounded"`, so the case that actually matters — a schema-valid document where an
implementation could plausibly pick one signature and honour it — needs two blocks. Both shapes
now have their own test, so a future reordering of validate-before-verify has to change an
assertion deliberately rather than silently.

## 2026-08-19 — T006 PKIX trust anchoring

**Status:** `[x]` DONE. Gate: BUILD SUCCESS, **64 tests**, **85.5 % coverage**.

**Files:** `signature/{CertificateTrustValidator, SignatureProperties}.java` ·
`signature/CertificateTrustTest.java` · `PaymentIngestService` (trust step) ·
`application.yml` · `PostgresIntegrationTest` (test anchors) · `docker-compose.yml` (mount)

**The property the slice exists to prove:** a signature from `untrusted-signer.p12` is
cryptographically perfect and returns `certificate-untrusted`, **not** `signature-invalid`.
`expired-signer.p12` chains to the same root and returns `certificate-expired`. Three outcomes,
three URNs, one `401`.

**Details that cost time**

- PKIX validates a path *from* an anchor, so the anchor must not be in the path. Senders routinely
  include the root in `KeyInfo`, so trailing self-signed certificates are stripped — but only while
  more than one remains, otherwise a lone self-signed certificate would vanish instead of correctly
  failing to chain.
- `CertificateFactory.generateCertificates` **throws** on a PEM containing no certificate rather
  than returning an empty collection, so the "empty truststore" path and the "unreadable file" path
  both had to produce the same operator message. Two messages for one cause is how a five-minute
  fix becomes an hour at 3am.
- Validity is checked before PKIX and reported separately. PKIX would catch expiry too, but as a
  path failure — and "renew your certificate" is a different conversation from "who are you".

**Compose now mounts `src/test/resources/pki/trust-anchors.pem`** so `docker compose up` still
works with nothing else installed. The comment there says plainly that the matching private key is
committed to this repository, so anyone can sign a document that stack accepts. It is not a
production trust set and must not be mistaken for one.

**Two assertions read source files, deliberately.** `org.jcp.xml.dsig.secureValidation` and
`setRevocationEnabled(false)` are set on JDK objects with no getters, and behaviour cannot
distinguish them — a valid signature still validates with secure validation off. Asserting the
source is the only way to hold ADR 0004's claims to account, and it fails loudly if someone
deletes a line to make an exotic algorithm work.

## 2026-08-19 — T007 idempotent persistence and status history

**Status:** `[x]` DONE. Gate: BUILD SUCCESS, **71 tests**, 0 Checkstyle violations,
SpotBugs clean, **83.7 % coverage**.

**Files:** `instruction/{InstructionStatus, PaymentInstructionRepository}.java` ·
`ingest/{InstructionRecorder, DuplicateMessageIdException}.java` ·
`ingest/{PaymentIngestService, PaymentInstructionController}.java` (wiring) ·
`api/ApiExceptionHandler.java` (409) · `instruction/IdempotentPersistenceTest.java` ·
`support/Concurrently.java`

**The transaction boundary is a separate bean on purpose.** `@Transactional` on a method of
`PaymentIngestService` called through `this.` is silently *not transactional* — the proxy is
bypassed and the annotation does nothing. That failure mode is invisible in review and only
surfaces as a half-written record after a crash. `InstructionRecorder` is its own `@Component` so
the structure rules it out rather than relying on nobody making the mistake. Outbox rows join this
same transaction in T008.

**No `V2` migration.** `V1__baseline.sql` already creates every column. Splitting one table across
two migrations with no deployed version in between is churn dressed as additivity; TASKS.md was
amended rather than a pointless migration written.

**Behaviour proven, not asserted:** 20 concurrent identical submissions → 20×202 and exactly one
row and one history entry, resolved by `ON CONFLICT (msg_id) DO NOTHING` with no application
locking. A different payload under the same `MsgId` → 409 carrying **both** digests, so the client
can diff its own two payloads without opening a ticket. `received_at` is compared against
`SELECT now()` to prove it is database time.

**Two SpotBugs decisions**

- `EI_EXPOSE_REP2` now fires on every constructor-injected Spring collaborator (`JdbcTemplate`,
  `@Repository`). There is no sense in which those have an internal representation to defend and no
  defensive copy you could make; constructor injection is mandated by the constitution, so every
  class trips it. Excluded narrowly — **EI_EXPOSE_REP2 only, constructors only, our packages only**.
  `EI_EXPOSE_REP` (the *returning* half) stays enabled everywhere and is the compensating control:
  to actually leak a mutable array you must both store it and hand it back, and the second half is
  still checked. The `byte[]` components that matter copy explicitly.
- The `IllegalCatch` violation in the concurrency test was fixed at the cause, not suppressed:
  `Future.get()` throws two checked exceptions that force every caller into `catch (Exception)`
  boilerplate. `support/Concurrently.run` uses `CompletableFuture.join()` instead — failures still
  propagate with their cause, unchecked. T009's two-relay test will reuse it.

**Trap:** `InstructionRecorder` currently generates its own `correlationId` per ingest. T013 must
replace that with the id propagated from the request filter, or the value stored on the row will
not match the one returned in the `X-Correlation-Id` header — which is exactly what T013's
end-to-end assertion checks.

## 2026-08-19 — T008 outbox rows in the ingest transaction, pacs.008 mapping, 422

**Status:** `[x]` DONE. Gate: BUILD SUCCESS, **84 tests**, 0 Checkstyle violations,
SpotBugs clean, **83.9 % coverage**.

**Files:** `db/migration/V2__outbox.sql` · `outbox/{Pacs008Mapper, Pacs008Properties,
OutboxRepository, UnmappableInstructionException}.java` · `outbox/OutboxAndMappingTest.java` ·
`PaymentIngestService`, `InstructionRecorder`, `ApiExceptionHandler`, `PaymentProcessorApplication`
(Clock bean), `application.yml`, `docker-compose.yml` · `support/TestDatabase.java`

**Mapping runs once, not twice.** ADR 0007 originally accepted a dry run followed by a real run.
Mapping once before the transaction and carrying the result into it gives the same guarantee — an
unmappable instruction is refused while the client is still listening — with half the CPU and with
the check and the mapping being literally the same call, so they cannot drift. ADR 0007 corrected,
including a new accepted cost (the rendered documents are held until commit) and an explicit
statement that party `Id`/`CtctDtls` are not carried.

**The Dockerfile broke twice, and the second fix is the important one**

1. T006 made trust anchors mandatory, so the CDS training run could no longer refresh the context.
   Fixed with a throwaway keytool certificate generated in the CDS stage and left there.
2. T007 added a `@Repository` needing a `JdbcTemplate` — which the training run had *excluded* via
   `spring.autoconfigure.exclude`. That approach was a trap: **every new bean depending on excluded
   infrastructure breaks the image build, with an error that looks nothing like its cause.** The
   training run now refreshes the real context with no exclusions at all and simply never connects
   (Hikari `initialization-fail-timeout=-1`, Flyway off, Hibernate given its dialect explicitly).

   **Both failures were silent**: `docker compose build app` failed, the `&&` chain short-circuited,
   and the subsequent cold-start test measured a *stale image* and reported healthy. Always check
   the build's own exit status, not just the health result.

**Other notes**

- `V2__outbox.sql`, not `V3` — TASKS.md said V3 because it assumed a V2 that T007 correctly dropped.
- Emission idempotency is `UNIQUE (msg_id, pmt_inf_id)` plus `ON CONFLICT DO NOTHING`: a replayed
  ingest creates no second event. Without it a client retry racing the original emits a duplicate
  `pacs.008` — a duplicate payment instruction to the clearing side.
- `support/TestDatabase.clear` centralises delete order. Seven tests failed identically on the new
  foreign key in a `@BeforeEach` that had nothing to do with what they were testing; adding a table
  now means editing one list.
- Removed `OutboxRepository.countPending` — SpotBugs flagged an unboxing NPE path on it, and it had
  no caller. Deleting speculative API beats fixing it.
- A `Clock` bean now exists. It is used only for stamps (`pacs.008 GrpHdr/CreDtTm`, certificate
  validity), never for anything a decision depends on — those stay database time.

## 2026-08-19 — T009 relay publishes from the outbox with SELECT FOR UPDATE SKIP LOCKED

**Status:** `[x]` DONE. Gate: BUILD SUCCESS, **93 tests**, 0 Checkstyle violations, SpotBugs clean.
Suite wall time dropped to 1:46 (from 8-9 min while the flakes were being chased).

**Files:** `outbox/{OutboxPublisher, OutboxRelay, RelayProperties}.java` ·
`OutboxRepository` (claim/markSent/correlation_id) · `V2__outbox.sql` (correlation_id column) ·
`outbox/{OutboxRelayTest, OutboxConcurrencyTest}.java` · `support/KafkaIntegrationTest.java` ·
`src/test/resources/application.properties` · pom (spring-kafka, testcontainers-kafka, awaitility) ·
`application.yml` (producer + relay config) · `PaymentProcessorApplication` (@EnableScheduling)

**Design**

Publish-then-mark, in one transaction. A crash between the two rolls back the mark, releases the
row lock, and the row is claimed again — the event is published twice. That is the at-least-once
contract and it is the right way round: mark-then-publish loses the event entirely, and a payment
that silently never reached clearing is far worse than one that arrived twice with the keys to
deduplicate on. `RelayProperties` refuses to start unless `publish-timeout < transaction-timeout`,
because the held-transaction cost ADR 0001 accepts is only acceptable while it is bounded.

**Four test-infrastructure failures, and the third is the one worth remembering**

1. Java text blocks reject `\x`; bytea literals now use `decode('..','hex')`, which needs no
   backslash at all and cannot be mangled by a shell, a heredoc or a formatter. Two attempts were
   lost to escaping before switching approach.
2. Kafka retains records for the container's lifetime and the tests drain from the beginning, so
   clearing the database is not isolation. Every relay test now uses its own `MsgId`
   (`TestXml.fixtureWithMsgId`).
3. **A cached Spring context keeps its scheduler running after its test class finishes.** The relay
   from one context went on claiming rows from the shared database while another class was
   asserting counts — surfacing as "expected 200 but was 125" in a test that had nothing to do with
   the relay. Fixed structurally: `iso20022.relay.enabled=false` for the whole suite, exactly one
   class turns it on, and that class is `@DirtiesContext(AFTER_CLASS)` so its scheduler dies with
   it. This is not a test-only concern — it is the same reasoning as running N relays in
   production, which is safe only because `SKIP LOCKED` makes them non-interfering.
4. `awaitDrained()` asserted a **global** pending count against a database shared with every other
   test class. Now scoped by `msg_id`.

Concurrency is proven deterministically in `OutboxConcurrencyTest` with the scheduler off: 200 rows,
two publishers, every row published, no `(msg_id, pmt_inf_id)` pair twice, both instances doing
work — which is what distinguishes SKIP LOCKED from one relay serialising behind the other.

**Also:** the test connection pool is capped at 5. Every cached context holds its pool open for the
whole fork, and the production default of 20 exceeds PostgreSQL's `max_connections` once a handful
of contexts are alive — a failure whose symptom (a relay that stops draining) looks nothing like
its cause.

## 2026-08-19 — T010 status query · T011 retry, backoff and dead-letter

**Status:** both `[x]` DONE. Gate: BUILD SUCCESS, **109 tests**, 0 Checkstyle violations,
SpotBugs clean, **88.4 % coverage**.

**T010 files:** `instruction/{PaymentInstructionStatusController, InstructionStatusResponse,
InstructionNotFoundException}.java` · `instruction/InstructionStatusQueryTest.java` ·
`api/{ProblemType, ApiExceptionHandler}` (404, 400) · pom (validation starter)

PII is dropped *in the response type*, not at each call site, so no future endpoint can leak it by
reusing the record. The test scans the body for all eight party names and IBANs in the fixture.
`InitgPty/Nm` is stored but deliberately never returned — it is a party name like any other.

**T011 files:** `db/migration/V3__dead_letter.sql` · `outbox/{DeadLetterRepository,
DeadLetterController}.java` · `outbox/OutboxPublisher` (per-row failure handling, batch budget) ·
`RelayProperties` (max-attempts, backoff) · `outbox/DeadLetterTest.java`

**Three genuine production bugs, all found by tests that were trying to assert something else**

1. **The batch could not finish inside its own transaction.** `batch-size 100 x publish-timeout 8s`
   is 800 seconds of work in a 15-second transaction. During a broker outage the transaction times
   out and **everything rolls back — taking the attempt counts and the backoff with it**, so nothing
   ever reaches the dead-letter table and the relay hot-loops on a dead broker forever. Fixed with a
   batch budget derived from the transaction timeout (70 %); rows past it stay `PENDING` and their
   locks release at commit. `BatchOutcome.abandoned` reports them.
2. **`KafkaTemplate.send()` throws synchronously**, not through the future, for a record over
   `max.request.size`, a serialisation failure, or a fenced producer. Those escaped the
   `ExecutionException|TimeoutException` catch and aborted the whole batch — the exact failure this
   class exists to absorb, and a too-large record is the most ordinary poison message there is.
3. **`Duration.toSeconds()` truncated a sub-second backoff to zero**, so `next_attempt_at` became
   `now()` and the row was reclaimed immediately: a configured setting silently doing nothing.
   Backoff is computed in milliseconds now, and a test pins the sub-second case.

**A failure deliberately does not roll the batch back.** Rolling back is the obvious move and it
discards the attempt count and backoff along with it. Each row's failure is recorded and committed,
and the loop continues — which is also exactly what stops one poison message blocking the queue.

**The poison test uses a healthy broker.** Failure comes from a payload larger than
`max.request.size`, not from stopping Kafka. That distinction is the point: a test that kills the
broker cannot tell "this row is broken" from "everything is broken", which is the distinction the
DLQ exists to make — and the container is shared with every other class in the fork.

## 2026-08-19 — T012 terminal status sweeper

**Status:** `[x]` DONE. Gate: BUILD SUCCESS **twice in a row**, **117 tests**, 88.1 % coverage.

**Files:** `instruction/{InstructionStatusSweeper, InstructionStatusSweepScheduler}.java` ·
`PaymentInstructionRepository` (claimInFlight, countOutcomes, transitionFromAccepted) ·
`instruction/InstructionStatusSweeperTest.java` · `application.yml` · test properties

This is the defect the planning review caught, now with a regression test that fails on the wrong
implementation: **one event sent and one dead-lettered must be `PARTIALLY_DEAD_LETTERED`, never
`PUBLISHED`.** Dead-lettering deletes the outbox row, so the natural predicate ("no non-SENT rows
remain") is satisfied by a row that failed permanently — telling a customer their payment went out
when half of it did not. The sweeper counts SENT outbox rows plus dead-letter rows against
`nb_of_pmt_inf` instead. `theSweepDoesNotUseANotExistsPredicateOverOutboxStatus` asserts the wrong
implementation is absent, because the wrong one passes every happy-path test and only fails once
something dead-letters in production.

Idempotency is the guarded `UPDATE ... WHERE status = 'ACCEPTED'`: history is appended only when it
changes one row. Two sweepers racing 20 instructions produce exactly 20 transitions.

**A flaky test was fixed by making it deterministic, not by widening a timeout.**
`aRowIsNotReclaimedBeforeItsBackoffElapses` failed a publish and immediately retried, but the
configured backoff is 50 ms and a real publish takes longer than that — the test was racing its own
setup and proving only that it was slower than the backoff. The property is now asserted in two
halves: a failure pushes `next_attempt_at` forward (one test), and the claim query respects it
(another, with an explicit future timestamp).

## 2026-08-19 — T013 observability · T014 admission control · T015 load · T016 durability · T017 docs

**Status:** all `[x]` DONE. Final gate: `./mvnw -B clean verify` → **BUILD SUCCESS**,
**139 tests**, 0 Checkstyle violations, SpotBugs clean, **89.5 % line coverage**, 2:18.

**T013 — three things were configured but not in effect until a test proved otherwise**

1. Two `application.yml` blocks were written by a script that used `str.replace()` without checking
   the anchor matched, so **structured logging and tracing were silently never configured**. The
   lesson is mechanical: never edit with `replace()` without asserting the anchor was found.
2. `/actuator/prometheus` returned 404. The condition report said
   `management.defaults.metrics.export.enabled is considered false` — now set explicitly. A 404 there
   reads like a routing problem and is a metrics-export one.
3. **`KafkaTemplate` emits no observation unless `spring.kafka.template.observation-enabled=true`**,
   so the trace stopped at the broker — the one boundary a trace most needs to cross. Found only
   because `TracingTest` asserts a Kafka span exists, against an in-memory exporter.

Also: Logback's `ConsoleAppender` resolves `System.out` once at initialisation, so `System.setOut`
captures nothing. `logsAreOneJsonObjectPerLine...` attaches an appender sharing the console
appender's own encoder instead, and asserts byte-for-byte what the console receives. ECS nests
`log.level`/`log.logger`; the AC was corrected to match reality rather than the reverse.

**T015 — the load test measured the load test, twice**

- v1 signed inside the request body callback. Gatling evaluates that on Netty event-loop threads, so
  RSA signing serialised the injector: **42 req/s and zero `429`s** — the signature of a saturated
  *generator*. Payloads are now pre-signed in parallel before the first request.
- `Pain001Signer` reloaded the PKCS12 keystore per call and PBE key derivation is deliberately slow:
  18 ms → 6.7 ms per document once cached. That helped every test, not just this one.
- Gatling 3.15 needs Netty 4.2 (`io.netty.channel.IoHandle`); Boot's BOM pins 4.1 and it failed at
  runtime with `NoClassDefFoundError`. Overriding `netty.version` is safe **here** because
  `dependency:tree -Dincludes=io.netty` shows Gatling is the only thing that pulls Netty in.

**Result, published as measured: 133 req/s at p99 176 ms, zero errors.** The **500 req/s target was
not met** and has NOT been restated. The host has **2 logical CPUs** shared between the app,
PostgreSQL, Kafka, Jaeger and the generator; the target assumes 4 dedicated vCPU. At 300 req/s the
service shed 517 requests with `429` and kept serving the rest, which is the designed behaviour and
a more useful result than a number that happened to hit a target.

**T016 — durability passes under real SIGKILL**

```
durability: 253 acknowledged, 378 unanswered, 254 stored, 0 lost, 0 partial
```

Every `202` survived complete. The one extra stored row is an unanswered request whose transaction
committed before the process died — the case the second assertion explicitly permits. The harness
asserts exit code **137** first, so it cannot accidentally measure a graceful shutdown.

**Two open items, both stated rather than quietly dropped**

- **T001's CI workflow AC is still PARTIAL.** `.claude/settings.json` denies writes to
  `.github/workflows/**`; the workflow is delivered at `docs/ci/github-actions-verify.yml` for the
  human to install, and cannot be observed green until it is.
- **T015's publish-lag AC is NOT MET** — the `payments.outbox.publish_lag` timer was never built.
  `payments.outbox.oldest_pending_seconds` exists and is the alerting signal, but the per-event
  percentile is not measured. Carried forward as **T018**.

**Trap for the next session:** the host's port 5432 is answered by something other than this stack's
PostgreSQL. Run the durability suite with `DB_PORT=55432` (and `APP_PORT=18080`, since 8080 is also
taken) or it fails with a password-authentication error that looks like a credentials bug.

**Next concrete action:** install `docs/ci/github-actions-verify.yml`, then `/slice T018`.

## 2026-08-19 — review pass before declaring done

Final gate: **BUILD SUCCESS, 139 tests, 0 Checkstyle violations, SpotBugs clean, 89.5 % coverage.**
Working tree clean of build output; `src/test/resources/pki/*.p12` confirmed NOT ignored, so a fresh
clone can run the signature, durability and load suites.

Three defects found by review and fixed:

1. **`PaymentIngestService.validateAndVerify` was public and had exactly one caller — itself.** A
   public method on a `@Service` that runs the whole security pipeline and then returns *without
   persisting* is a loaded gun: a future caller reaching for "just validate it" gets a document that
   was verified and then silently dropped. It also handed out `AcceptedInstruction`, whose SpotBugs
   suppression is justified on the grounds that the record never escapes the request — a public
   accessor is exactly how it would escape. Now private, with the reasoning in the Javadoc.
2. **`./mvnw -B verify -Pdurability` did not work as the README claimed.** The run that "passed"
   earlier had `-DskipTests`, which suppresses failsafe too: BUILD SUCCESS, zero tests executed. The
   profile now skips surefire (so only the durability suite runs) and skips JaCoCo (with the unit
   suite skipped there is nothing to measure, and the rule was failing the build immediately after
   the durability test had passed). The bare command now runs and passes: *256 acknowledged, 0 lost,
   0 partial*.
3. **`scripts/verify-readme.sh`** now extracts every fenced bash block and executes it. It
   immediately found two things: the README piped to `| jq` while claiming you need only Docker and
   `curl`, and the status-response example showed `PUBLISHED` with two history entries when the
   service returns `ACCEPTED` with one (it becomes `PUBLISHED` a second later). Both fixed; the
   README now shows the actual response and explains the gap.

The script itself needed two fixes worth remembering: it split backslash continuations into separate
commands and reported three failures for one multi-line `curl`; and matching a trailing backslash by
regex could not survive awk, the shell and the file writer at once, so it compares against
`sprintf("%c", 92)` instead.

## 2026-08-19 — T018 publish-lag timer

**Status:** `[x]` DONE. Gate: `./mvnw -B clean verify` → **BUILD SUCCESS**, **145 tests**,
0 Checkstyle violations, SpotBugs clean, **89.5 % coverage**.

**Files:** `outbox/OutboxRepository.java` (`markSent` returns the lag) ·
`observability/PaymentMetrics.java` (Timer) · `outbox/OutboxPublisher.java` (records it) ·
`outbox/PublishLagTest.java` (new) · `ReadmeExampleTest.java` (asserts the column) ·
`README.md` · `docs/ARCHITECTURE.md` · `TASKS.md`

**The lag is computed by the database**, via `UPDATE ... SET sent_at = now() ... RETURNING
extract(epoch FROM (sent_at - created_at))`. Both endpoints then come from one clock, so a host whose
time drifts cannot report a different lag for the same row and two relay instances cannot disagree
about the same event. `theLagIsDatabaseTimeNotApplicationTime` asserts the reported value equals what
the database itself computes, which is what would fail if someone rewrote this as `Instant.now()`
minus a carried timestamp.

**The measurement immediately falsified a target.** ARCHITECTURE.md §7 says p99 publish lag < 2 s.
Measured over run B's 19,906 events: **p50 103 s, p95 151 s, p99 153 s.** The arithmetic locates it
precisely — 9,953 accepted × 2 `PmtInf` = 19,906 events created in ~75 s (~265 events/s), and the
relay was still draining ~78 s after the run ended (~130 events/s). Ingest produces events about
twice as fast as the relay publishes them, so the backlog grows for the whole run and the lag is
almost entirely queue time. **Nothing was lost** — every event reached the broker, which is the
outbox doing its job — but the last of them waited two and a half minutes.

Cause: `OutboxPublisher.publish` awaits **each** `send()` before starting the next, so every record
pays a full `acks=all` round trip in series and the producer's own batching never gets anything to
batch. **Raised as T019, not fixed here** — issuing a batch's sends and joining the futures together
introduces a partial-batch failure mode (some futures succeed, others do not) that needs its own
tests. The §7 target is left at 2 s; restating it to match a measurement is how a number stops
meaning anything.

**Two runs at the same offered rate gave materially different ingest latencies** (run A: p99 176 ms,
zero errors; run B: p99 4,009 ms, 179 × `429`). Run A was on an otherwise-quiet host, B after a long
session with more containers competing for the same two cores. Both are in the README table, labelled,
rather than averaged — on a 2-core machine the measurement environment moves more than the code does.

**Known limitation, documented at the call site:** the sample is recorded inside the transaction, so a
rollback cannot un-record it and the row is republished and sampled again — the timer can over-count
on rollback. The alternative is a `TransactionSynchronization` afterCommit hook; a lag metric that is
slightly generous during a database failure beats one that is missing during a broker slowdown.

**Trap:** `PublishLagTest` sets `max.request.size=8192` so its oversized row is genuinely
undeliverable. Without it a 32 KB payload sails through the 1 MB default and
`aFailedPublishRecordsNoLag` asserts nothing — it failed exactly that way first time.

## 2026-08-19 — T019 publish a batch concurrently instead of one record at a time

**Status:** `[x]` DONE. Gate: **BUILD SUCCESS**, **149 tests**, 0 Checkstyle violations,
SpotBugs clean, **88.8 % coverage**.

**Files:** `outbox/OutboxPublisher.java` (two-phase publish) ·
`outbox/RelayThroughputTest.java` (new) · `support/TestDatabase.java` (atomic cleanup — see below) ·
`ReadmeExampleTest.java` (regex scoped) · `README.md` · `docs/ARCHITECTURE.md` · `TASKS.md`

**The fix.** Phase one issues every `send()` in the batch; phase two awaits the futures against the
**same** deadline the batch budget already derived from the transaction timeout. Measured in
`RelayThroughputTest`, against a sequential baseline timed in the same run on the same host:

| | Sequential | Pipelined |
|---|---:|---:|
| Throughput | 64 events/s | **488 events/s** (7.6x) |
| `records-per-request-avg` | **1.00** | **3.83** |

`records-per-request-avg = 1.00` is the whole diagnosis in one number: awaiting each send means the
producer never has a second record to put in a request, so `linger.ms` and `batch.size` are dead
letters no matter what they are set to.

**End to end (README run D): publish lag p99 153 s → 30.2 s, a 5x reduction over 18,900 events.**
The §7 target of 2 s is **still missed by ~15x and is left as written.** What changed is where the
constraint is: the relay in isolation now moves 488 events/s against ~252/s being created, so the
publish path is no longer the bottleneck — what remains is two cores shared between ingest and the
relay, and run D's own ingest numbers show it (p99 7.2 s, 682 shed, against 176 ms and zero on the
quiet host of run A). The lag profile is flat (p50 29.0 s, p99 30.2 s), which is a backlog draining
at a steady rate rather than individual slow publishes.

**Assertion design worth keeping.** AC3 asked for "a recorded baseline rather than a wall-clock
constant", and that distinction earned itself twice over. The isolated run measured 7.6x; the same
test inside the full gate measured **3.3x**, because the suite loads the host. A constant like "200
rows in under a second" would have passed on one and failed on the other while telling you nothing
about the code. The first version of the AC1 test *was* timing-based and passed against the
sequential implementation — replaced with the producer-metric assertion, which is the mechanism
rather than a proxy for it.

**A pre-existing race that this slice exposed.** `TestDatabase.clear` did four sequential `DELETE`s.
`ObservabilityTest` is the only class running both the relay and the sweeper, and once the relay was
fast enough to actually publish during cleanup, the sweeper began inserting a
`payment_instruction_status_history` row **between** the history delete and the instruction delete —
so the instruction delete hit a foreign key that had not existed a millisecond earlier. Now one
`TRUNCATE` over all the tables: a single statement, foreign keys between them handled, and its
ACCESS EXCLUSIVE lock makes a concurrent sweeper wait rather than interleave. **This file was outside
the slice's committed list**; it was declared before being touched, because sequential deletes cannot
be made safe from the calling side.

**My own README-consistency test caught a false positive**, which is the point of it: the problem-type
scan matched any backticked token in any table cell and started failing on `records-per-request-avg`
in the new throughput table. Anchored to the error table's status-code column.

**Trap for the next session:** `RelayThroughputTest` needs `iso20022.relay.batch-size=200`. At the
default of 100 the claim takes half the rows and the comparison is against a different amount of work
— it would still pass, while measuring the wrong thing.

## 2026-08-20 — comment reduction, .gitignore, commit readiness

Not a slice. Housekeeping requested directly, plus one defect that had to be
fixed to keep the gate green.

**Comments.** Repo-wide 1,814 comment lines -> 1,525 (20.4% -> 17.6% of
non-blank lines); Java alone 1,415 -> 1,157 (18.8% -> 15.9%). Note the two
denominators: an early measurement pass counted only `*.java` and so missed 399
comment lines in `application.yml`, `docker-compose.yml`, the Flyway migrations,
`pom.xml`, the Dockerfile and the shell scripts. Those were trimmed afterwards,
lightly - migration comments are schema documentation (which column enforces
idempotency, why database time, why each partial index) and
`config/checkstyle/suppressions.xml` plus `config/spotbugs/exclude.xml` were
left entirely alone, because CLAUDE.md requires every suppression to state its
reason.

Cut: banner dividers, the `final:
half-built object` note repeated at three sites, javadoc that only restated the
identifier it sat on, `@param`/`@return` tags that only restated the parameter
name, log-level essays, and rationale duplicated across two or three files
(kept at the canonical site, dropped at the echoes). Kept, compressed: security
invariants (XXE, the single-parse TOCTOU argument, signature vs trust, PII
projection, log injection, metric cardinality), every "the obvious
implementation is wrong because X" note, ADR pointers, and the TEST-ONLY
labels. Historical narrative about bugs already fixed was removed on the
grounds that git history and this file already hold it.

**Two comments turned out to be load-bearing for the build, in two different
ways.** `UnusedImports` has `processJavadoc=true`, so an import referenced only
from a `{@link}` becomes unused when its javadoc goes. And `EmptyBlock` is
configured with `option=text` over `LITERAL_CATCH`, so four catch blocks whose
only content was a comment became genuine Checkstyle violations - the comment
*was* the block body. Those four are restored, terse. Worth knowing before the
next such pass: run `./mvnw -B spotless:apply` before `verify`, because removing
a comment changes wrap points and Spotless will rejoin lines that only wrapped
around it.

**Defect fixed: `TestDatabase.clear` raced a live scheduler, three ways.** Worth
reading in full, because two plausible fixes each traded one failure for
another and only the third attempt holds.

Three test classes deliberately run the relay and the sweeper against the same
tables a `@BeforeEach` is clearing, so cleanup genuinely competes with a
background writer. Measured, in order:

1. Four sequential DELETEs (pre-T019): the sweeper inserts a history row between
   the history delete and the instruction delete, and the instruction delete
   violates a foreign key.
2. `TRUNCATE` (T019): closes that window, but takes ACCESS EXCLUSIVE on all four
   tables and deadlocks against a scheduler holding ACCESS SHARE on them in a
   different order. Surfaced this session as `RelayThroughputTest.clear ->
   deadlock detected`.
3. One statement, data-modifying CTEs for the children and the parent as the
   final DELETE: takes only ROW EXCLUSIVE and ROW SHARE, so it *cannot*
   deadlock - lock modes confirmed via `pg_locks` against the running database.
   But it **reintroduced failure 1**, because the parent delete's `NO ACTION`
   foreign-key trigger fires at statement end against a *fresh* snapshot and so
   still sees a history row the sweeper committed mid-statement. Reproduced on
   1 of 3 runs of the four contending classes.

So the statement shape cannot fix this; only removing the concurrency could, and
these classes exist in order to run those schedulers. `clear` now keeps the
single-statement form and retries up to five times on
`DataIntegrityViolationException` or `PessimisticLockingFailureException` - the
only two conflicts a concurrent writer can cause - and rethrows anything else
immediately rather than retrying a real defect into a timeout. It terminates
because each pass removes the rows the sweeper needs to generate more work.
Verified 4 of 4 green on the contention command that previously failed 1 in 3.

The lesson worth keeping: one green gate was not evidence here. The T019
deadlock also passed its own green gate, and so did this session's first fix.

**Remaining fat, if another pass is wanted.** It is the same category already
cut, but across files rather than within them: the `@ConfigurationProperties`
record javadoc restates `application.yml`'s comments almost verbatim, the
exception-class javadoc restates `ProblemType`'s taxonomy paragraph, and
`PaymentIngestService`'s numbered pipeline restates ARCHITECTURE.md section 4.
Each of those pairs could keep one copy.

**.gitignore.** Added `.claude/`. `.mvn` is ignored
*except* `.mvn/wrapper/maven-wrapper.properties`, which is what makes `./mvnw`
work on a fresh clone - ignoring all of `.mvn` would break the README's "Docker
and curl, nothing else" promise and leave CI with no Maven. Dropped the
`!.mvn/wrapper/maven-wrapper.jar` negation; that file does not exist.

**Still outstanding for the human.** `.claude/` was committed in a920fc9, so the
new ignore rule is inert until `git rm -r --cached .claude`. `CLAUDE.md` and
`goals/` are tracked and are the same category of agent scaffolding - left alone
deliberately, since they may be wanted as portfolio evidence. No git remote is
configured.

**New tasks recorded:** T020 (413 is not delivered when the client sends
`Expect: 100-continue`), T021 (the Kafka healthcheck has never passed - it uses
a bash builtin under busybox, and nothing reads it because the app depends on
`service_started`), T022 (`RelayThroughputTest`'s wall-clock ratio inverts when
the class runs alongside other scheduler-enabled classes on two cores; it is
measuring the host as much as the code, and must not be fixed by lowering the
threshold).

`.git-commit-msg.txt` rewritten for what this actually is - the initial
application commit of 130 files - rather than the T019 message it still carried.
It is deliberately NOT gitignored: CLAUDE.md's state-file table lists it as a
deliverable the human consumes, so that is the human's call, not a silent one.

Gate: `./mvnw -B clean verify` -> BUILD SUCCESS, 149 tests, 0 Checkstyle,
0 SpotBugs, coverage checks met.

## 2026-08-20 — T021: the Kafka healthcheck that had never passed

**What was wrong.** The probe was `CMD-SHELL exec 3<>/dev/tcp/localhost/9092`. `/dev/tcp` is a bash
builtin and `/bin/sh` in `apache/kafka-native:4.0.0` is busybox, which has no such device, so every
probe failed from container start. Observed failing streak: **3,836** consecutive failures at a 2 s
interval, while the broker served every request correctly. Now `nc -z localhost 9092`, with `nc`
verified present at `/usr/bin/nc`. Preferred over invoking bash explicitly because it does not depend
on which shell the base image ships.

**Why nothing had caught it.** `app` depends on kafka with `condition: service_started`, never
`service_healthy` - correct, and required by ADR 0001, because the outbox exists so that broker
availability is not an ingest requirement. But it also means nothing ever reads that healthcheck, so
a probe that always fails is indistinguishable from one that always passes. A sound architectural
decision hid a broken instrument for the life of the project.

**The fix that matters is the assertion, not the probe.** `scripts/cold-start.sh` grew
`assert_healthchecks_pass`, which enumerates `docker compose config --services`, skips any container
with no probe, and requires every remaining one to reach `healthy`, printing each status with its
failing streak. Deliberately called *after* the cold-start budget check, so waiting on a slow
dependency probe can never inflate the number the script exists to report. Proven both ways on the
same command: exit 1 naming `kafka: starting (failing streak 25)` with the old probe, exit 0 with all
four healthy after the fix. Without this the probe fix would be unverifiable and could rot again.

**Honest limit on that guard:** nothing runs `cold-start.sh` automatically, so it only fires when a
human runs it. That is T024.

**A separate failure surfaced and is NOT fixed: the 30 s cold-start budget is missed.** The script
now reports 41-46 s. Recorded as T023 rather than smoothed over, and the budget was not relaxed to
make the run green. The evidence points at host degradation, not a regression - the numbers grew
monotonically across the session (22 s, 34 s, 40 s, 41 s, 46 s) on an unchanged compose file, with
`compose up` alone going from 11 s to 25 s, and a leaked host listener was found holding
`[::1]:18080` straight through `docker compose down`, which made `localhost` resolve to a dead socket
and every health poll time out until the port was abandoned. Two cores on Windows after a full day of
builds and Testcontainers runs. But that is inference, not proof, so T023 says to re-measure on a
clean host and states plainly that the budget is currently unmet. T021 cannot be the cause: kafka's
probe is not on the startup path, precisely because of `service_started`.

Files: `docker-compose.yml`, `scripts/cold-start.sh`, `TASKS.md`, `PROGRESS.md`,
`.git-commit-msg.txt`.

Gate: `./mvnw -B clean verify` -> BUILD SUCCESS, 149 tests, 0 Checkstyle, 0 SpotBugs, coverage met.

## 2026-08-27 — reviewer-facing pass: audit, CI, docs, and two gaps the docs had promised

**Command:** repository audit for review by recruiters, engineering managers and senior Java/Spring
engineers, then act on it.
**Gate result:** see the end of this entry.

### Baseline first

`./mvnw -B verify` was run **before** anything was touched: BUILD SUCCESS, 149 tests, Checkstyle 0,
SpotBugs 0, JaCoCo 89 % line coverage against the 80 % floor, 3:19 min. That matters because T022
records `RelayThroughputTest` inverting on 1 run in 4 under host contention, and without a baseline a
red build afterwards could not be attributed.

### The audit found two things the documentation promised and the code did not do

**1. `503 storage-unavailable` did not exist.** `ARCHITECTURE.md` §6 has always said a database
failure at ingest answers `503 urn:...:storage-unavailable`. `ProblemType.STORAGE_UNAVAILABLE` was
defined and **referenced by nothing**: a real outage fell through to Spring's default error handling
and the caller got a bare `500` with a different body shape. Not cosmetic — a `500` tells a client its
request may have been applied, so a careful client stops; a `503` with `Retry-After` tells it to retry,
which is free here because `MsgId` makes the retry idempotent.

Fixed narrowly. `TransientDataAccessException`, `RecoverableDataAccessException`,
`DataAccessResourceFailureException`, `CannotCreateTransactionException` and
`TransactionSystemException` map to `503`; a `DataIntegrityViolationException` or bad SQL deliberately
does **not**, because that is a defect in this service and dressing it up as "storage unavailable"
sends an operator to look at PostgreSQL and hides the bug for as long as that takes. New
`payments.ingest.storage_unavailable` counter, asserted by `ObservabilityTest`.

`StorageUnavailableTest` drives a real request through the entire pipeline against a genuinely
unavailable store. Two approaches were tried and rejected on the way: stopping the shared PostgreSQL
container takes every other class in the fork down with it, and `HikariPoolMXBean.suspendPool()`
**blocks** acquisition indefinitely rather than failing it — the request never returned and the run had
to be killed after 15 minutes. Closing the pool fails immediately and deterministically; the tests are
ordered and the post-outage assertions go through `DriverManager`, because the pool they would
otherwise use no longer exists.

**2. The publish-then-mark crash window was untested.** ADR 0001, `ARCHITECTURE.md` §4.3 and the README
all state that a crash between the broker acknowledging and the marking commit republishes the event,
and that this is why delivery is at-least-once and why consumers must deduplicate. It is the single
load-bearing claim in the reliability model and nothing checked it.

`CrashBetweenPublishAndMarkTest` drives `publishBatch()` inside an outer transaction that is then
rolled back. That is not an approximation of a SIGKILL — it is exactly what a SIGKILL costs the
publisher: its uncommitted work. The record has already reached a real broker by then and no rollback
can recall it, which is the asymmetry the whole argument rests on. It asserts the row is still
`PENDING` with `attempts` still 0 (a crash is not a delivery failure and must not spend the retry
budget), then that the next poll republishes and the consumer sees two records with the same
`(msg_id, pmt_inf_id)` and byte-identical payloads.

### A real defect found by running the README against a cold stack — documented, not fixed

The README claimed "ask again a second later and status is `PUBLISHED`". Against a freshly started
compose stack the first event took **46 seconds**:

```
14:12:07.447  outbox rows committed (created_at)
14:12:08.798  AdminClientConfig logged on thread scheduling-1   <- inside publishBatch()
14:12:37.097  "Instantiated an idempotent producer"
14:12:37.931  Hikari: "Apparent connection leak detected" ... at OutboxRelay.poll
14:12:53.475  rows marked SENT (sent_at)
```

Spring Kafka creates the producer lazily and, with `observation-enabled: true`, the first
`KafkaTemplate.send()` resolves the cluster id through an `AdminClient`. Both happen **inside the
relay's claim transaction**, so one database connection was held for 46 s — long enough to trip
Hikari's 30 s leak detector, whose stack trace is what identified it.

**None of the three documented bounds covers this**, for three different reasons: `batchBudget()` is
checked *between* sends, `delivery.timeout.ms` only starts once the record is in the accumulator, and a
JDBC transaction timeout is applied to *statements*, so 46 s spent not issuing one is never noticed.
`max.block.ms` — the property that would bound it — sits at its 60 s default and is the one
relationship in this design that is not asserted against the transaction timeout.

**Deliberately not fixed.** A start-up warm-up that blocks on broker metadata would add a minute to
every test context that has no Kafka container, and getting that wrong is worse than the bug. Recorded
with its measurement in ADR 0008 and `docs/performance.md`, and filed as T025 (warm the client) and
T026 (assert `max.block.ms`). The README no longer promises "a second later".

### ADR 0008 — the transaction held across the publish

The question asked was whether holding a database transaction across the Kafka acknowledgement is
intentional and sufficiently bounded. The answer is: intentional, bounded five ways in steady state,
and **not** bounded on the first poll. ADR 0008 sets out the current model, its advantages, its risks
with the measurement above, the in-flight-lease alternative, and why the alternative is not taken here
— it trades a row lock, released by the database at the exact moment the process stops existing, for a
lease timeout that becomes a correctness parameter, and it does not change the guarantee. It would also
invalidate every assertion in `OutboxConcurrencyTest`, `DeadLetterTest` and
`CrashBetweenPublishAndMarkTest`, so it would arrive with *new* tests rather than with proof the old
behaviour was preserved.

One point worth stating that was previously implicit: `@Scheduled` is single-threaded by default, so
the relay's maximum draw is **one** connection per instance against a pool of 20. "Batch of 100 held
across an ACK" reads like pool exhaustion until that is said.

### CI is now real

`.github/workflows/verify.yml`, written after the human author lifted the
`Edit(./.github/workflows/**)` deny rule in `.claude/settings.json` — asked first, because that rule
was the reason the workflow lived in `docs/ci/` at all. Three jobs: `verify`
(`./mvnw -B clean verify` plus the JaCoCo artefact), `readme` (`scripts/verify-readme.sh`, which brings
the compose stack up and executes every fenced command in `README.md`, and is therefore what runs
`cold-start.sh`'s healthcheck assertion in CI), and `durability` on `workflow_dispatch` only.
`docs/ci/github-actions-verify.yml` deleted; it is superseded, and two workflow files where only one
runs is exactly the confusion this replaces.

`HEALTH_BUDGET_SECONDS` is overridden in the `readme` job with the reason in a comment: a shared 2-vCPU
runner that has just built the image can neither confirm nor falsify a 30 s budget, so CI asserts the
machine-independent part — the stack comes up and every declared probe reaches healthy, which is T021's
regression guard — and leaves the number to the local measurement. **The script's own default is
untouched.**

### T023 — cold start re-measured

40 s, 31 s, 33 s. **Median 33 s against the 30 s budget: still missed, by ~10 %** rather than the
41–46 s previously recorded. All four healthchecks green with failing streak 0 on every run. Docker was
not freshly restarted and five unrelated containers were running, so this is not the clean-host
measurement T023 asked for, and that is said rather than glossed. The §7 entry now carries the
measurement and **keeps the 30 s number**: the spread across sessions on one unchanged compose file
(22 s to 46 s) says the machine is the variable, and restating a target to match the machine that
missed it is the move this repository has consistently refused.

### Documentation restructured for a reviewer, not for the author

The README opened with `docker compose up` and reached the architecture at line 111. It now leads with
the problem, an architecture diagram with the three transaction boundaries drawn as subgraphs, the
request lifecycle, the reliability model, the security model, concurrency, the test matrix and the
performance summary — and only then how to run it. The load-test forensics were not deleted, they moved
to `docs/performance.md` where they can be as long as they deserve to be.

New: `docs/adr/README.md` (every ADR in one sentence, plus a note on what "the brief" was, since five
ADRs argue against a document that is deliberately not published), `docs/testing.md` (a claim-to-test
map: every property the README asserts next to the test that fails if it stops being true, plus the
known gaps), and `docs/performance.md`.

`ARCHITECTURE.md` and `THREAT_MODEL.md` were **not** renamed to `architecture.md` / `security.md`.
Case-only renames are hostile on Windows, `git mv` is off-limits here, and README, ADRs and source
javadoc all cite the current paths. They are mapped by role in the README's repository map instead — a
filename that does not match a suggestion is a smaller problem than two documents claiming the same
subject.

The pom comment claiming "JPA carries the entity/read model" was false: there is no `@Entity` in this
repository. Corrected to say what is actually true, including that `ddl-auto=validate` with no entities
guards nothing. Whether to drop to `spring-boot-starter-jdbc` is T027 and not a commit, because
`CLAUDE.md` §3 mandates that setting and `ApplicationBootstrapTest` asserts it: changing a test in
order to make a refactor pass is the clearest possible signal to stop and ask.

### Not done, and why

- **T020** (`Expect: 100-continue`) and **T022** (host-sensitive throughput ratio) — pre-existing, out
  of scope for a documentation-and-verification pass, still open.
- **T028** — a catch-all problem document so "no bare 500s" holds for *unforeseen* exceptions too. Not
  bundled with the `503` work: a catch-all `@ExceptionHandler(Exception)` in this advice can reorder
  Spring MVC's own `415`/`405` handling, and turning three correct responses into one wrong one is a
  bigger regression than the defect.
- **The `if (metrics != null)` null-checks in `OutboxPublisher`** — test convenience leaking into
  production code, removable with a `SimpleMeterRegistry` in `DeadLetterTest`. Left alone; noted.

### T022 — closed, by the route its own acceptance criteria named

The gate went red twice while finishing this pass, both times in `RelayThroughputTest`, each time on a
*different* wall-clock assertion:

- run 1: `aBatchStillRespectsTheBudgetDerivedFromTheTransactionTimeout` abandoned 80 of 200 records;
- run 2: `aBatchPublishesAtLeastThreeTimesFasterThanAwaitingEachSendInTurn` measured a 1.8x ratio
  (26.6 ev/s sequential against 47.6 ev/s pipelined) against a 3x floor.

Nothing about the relay had changed. The five new tests added here put two more Spring contexts in the
same fork, and on two cores that was enough to tip an already-marginal class over — which is T022
exactly, extended to a second method.

Route (b) from T022's own acceptance criteria: both carry `@Tag("timing")`, Surefire excludes that tag,
and `./mvnw -B test -Ptiming` runs them deliberately. **Neither threshold was lowered** — route (a)'s
own text forbids it, and under `-Ptiming` on a quiet machine the same code measured **29.8x**
(14.1 ev/s sequential against 421.1 ev/s pipelined), which is what the assertion was written for.

**The regression they guard is still guarded, by the better assertion, and that was proven rather than
argued.** `theProducerActuallyBatchesBecauseSendsAreIssuedBeforeBeingAwaited` stays in the gate and
reads the producer's own `records-per-request-avg`. `OutboxPublisher` was reverted locally to
`send(...).join()` per row; the test reported `records-per-request-avg was 1.00` and failed. Restored
immediately — `git diff` on that file is empty.

Two things fell out of doing this that are worth more than the fix:

1. **The excluded test was the only thing warming the Kafka producer.** Removing it from the run made
   the mechanism test inherit the first-send cost from ADR 0008 and spend its batch budget: 102 of 200
   published. An inter-test dependency nobody had noticed, and a second sighting of T025 in the wild.
   The warm-up now lives in `@BeforeEach`.
2. **That mechanism test asserted `published == 200`**, which quietly requires the batch to finish
   inside a 10.5 s budget — a wall-clock requirement smuggled into a mechanism assertion. It now seeds
   50: enough to demonstrate batching, not enough to require a fast host. `records-per-request-avg > 1.5`
   is unchanged.

### The README was executed, but `verify-readme.sh` was not completed — and why

Every command in the new README was run by hand against a real stack on 2026-08-27 and produced what
the README says it produces: `docker compose up -d --build --wait` returned 0 with all four containers
healthy, the POST returned `202` with `Location: /v1/payments/instructions/DEMO-0001` and a correlation
id, the GET returned the documented body, and a resubmission of the same bytes returned `202` again
with one row in `payment_instruction`.

**`scripts/verify-readme.sh`, which chains all of them, then passed on the third attempt** — after
restarting Docker Desktop, and with no change to the repository. `README verification passed
(APP_PORT=18080, DB_PORT=55432)`, exit 0, all four containers healthy. That closes the last unproven
claim about the new `readme` CI job, which runs exactly this script.

The first two attempts had both failed at `docker compose up --wait` with
`container ...-app-1 is unhealthy`, and the difference between those runs and the passing one is the
host and nothing else.

The cause is the host, and the evidence is not ambiguous. By the end of the session the application
container had been up nine minutes having emitted **exactly one log line** — a CDS warning — and no
Spring output whatsoever, on a 2-CPU / 7 GB Docker VM running nine containers. At the same moment two
*unrelated* containers that had been healthy for three days, `healo-copy-db` and `tms-rabbitmq`, had
gone unhealthy. The Docker VM had degraded, which is precisely what T023 records happening across a
long session on this machine.

A 90 s `start-period` on the application's HEALTHCHECK was tried and **reverted**, and the reversion
turned out to be right for a reason better than caution: on the healthy host the app reached `healthy`
on the **unchanged 10 s** start-period. The health window was never the problem, so a Dockerfile
change justifying itself by that window would have been a plausible-sounding fiction shipped into a
portfolio repository. T032, now closed.

### Gate result — and it is not a clean "green"

| Run | Result |
|---|---|
| Baseline, before any change | **BUILD SUCCESS** — 149 tests, 0 failures, Checkstyle 0, SpotBugs 0, coverage met, 3:19 |
| After the `503` work and the two new test classes | **FAILURE** — 154 tests, 1 failure: `RelayThroughputTest.aBatchStillRespectsTheBudgetDerivedFromTheTransactionTimeout`, 80 of 200 abandoned |
| Re-run, unchanged | **FAILURE** — 154 tests, 1 failure: `RelayThroughputTest.aBatchPublishesAtLeastThreeTimesFasterThanAwaitingEachSendInTurn`, 1.8x against a 3x floor |
| After tagging both `timing` out of the gate | **FAILURE** — 152 tests, **0 test failures**; Spotless rejected a hand-formatted `log.info` |
| After `spotless:apply` | **BUILD SUCCESS** — **152 tests, 0 failures**, Spotless 73/73 clean, 0 Checkstyle, 0 SpotBugs, coverage met (89 % line, 998/1,123), 4:49 |
| Two further runs, after only prose edits | **FAILURE** — 152 tests, **0 failures, 126 errors**, every one a `NoClassDefFoundError` cascading from one root cause: `ContainerLaunchException: Timed out waiting for log output matching '.*database system is ready to accept connections.*'`. Testcontainers could not start `postgres:16-alpine` at all |
| **After restarting Docker Desktop and its WSL VM** | ✅ **BUILD SUCCESS — 152 tests, 0 failures, 0 errors**, Spotless 73/73, 0 Checkstyle, 0 SpotBugs, coverage met (89 % line, 998/1,123), **3:12** |

**The last two runs are the host, and the distinction matters.** Zero failures and 126 errors from a single
container that never started is not a test result; it is the absence of one. The identical Java, `pom.xml`
and configuration produced 152/152 green two runs earlier — everything changed in between was prose in
`TASKS.md`, `PROGRESS.md`, `.git-commit-msg.txt`, two sentences in `README.md` and `docs/testing.md`, and
a revert of `Dockerfile` back to `HEAD`. Nothing a test reads except `README.md`, which only
`ReadmeExampleTest` greps.

The same Docker VM had by then also failed to boot the application container (nine minutes, one log line)
and had flipped two unrelated three-day-old containers to unhealthy. 2 CPUs, 7 GB, nine containers.

Since `ReadmeExampleTest` could not run, its three text assertions were replicated outside the JVM and
all pass: the README references `src/test/resources/fixtures/pain001/signed-example.xml`, that file exists
and carries exactly one namespace-qualified `ds:Signature`; the README contains `Publish-lag p99` and
names `payments.outbox.publish_lag`; and all **13** rows of its error table name a problem type the code
actually defines, against 13 defined in `ProblemType`. That is evidence, not a substitute for the test.

**Confirmed by restarting Docker Desktop and its WSL VM.** The identical source tree went from 126
container-start errors to a clean pass in 3:12 — against 5:49 and 7:21 on the sick VM. Nothing in the
repository was changed to achieve that, which is what makes the host diagnosis conclusive rather than
merely plausible. The `tms-*` containers returned on their own (`unless-stopped`); `healo-copy-db-1`
has a `no` policy and was restarted by hand.

**The gate is green on this tree: `./mvnw -B verify` → BUILD SUCCESS, 152 tests, 0 failures.**

### Proposed commit sequence

`.git-commit-msg.txt` holds the first message. The rest follow in this order, because the README badge
must not point at a workflow that does not yet exist:

1. `ci: activate the Maven verification workflow`
   — `.github/workflows/verify.yml`, delete `docs/ci/github-actions-verify.yml`
1b. `test(outbox): tag the two wall-clock relay assertions out of the default gate`
   — `RelayThroughputTest`, `pom.xml` (`excludedGroups` + `-Ptiming`). Best committed early: the gate
   is red without it on a contended host, and every later commit is verified against it.
2. `fix(api): answer a database outage with 503, not a bare 500`
   — `ApiExceptionHandler`, `PaymentMetrics`, `StorageUnavailableTest`, `ObservabilityTest`,
   `ARCHITECTURE.md` §6
3. `test(outbox): cover the crash between the broker ack and the marking commit`
   — `CrashBetweenPublishAndMarkTest`
4. `docs(adr): record why the relay holds its transaction across the publish`
   — `docs/adr/0008-*.md`, `ARCHITECTURE.md` §4.2, `pom.xml` comment
5. `docs: restructure the README around the system and its guarantees`
   — `README.md`, `docs/adr/README.md`, `docs/testing.md`, `docs/performance.md`, `ARCHITECTURE.md` §7
6. `chore: record the audit outcomes in TASKS.md and PROGRESS.md`
   — `TASKS.md`, `PROGRESS.md`

### Files

`.github/workflows/verify.yml` (new), `docs/ci/github-actions-verify.yml` (deleted),
`docs/adr/README.md` (new), `docs/adr/0008-claim-transaction-held-across-the-kafka-publish.md` (new),
`docs/testing.md` (new), `docs/performance.md` (new), `README.md`, `docs/ARCHITECTURE.md`, `pom.xml`,
`src/main/java/dev/payments/iso20022/api/ApiExceptionHandler.java`,
`src/main/java/dev/payments/iso20022/observability/PaymentMetrics.java`,
`src/test/java/dev/payments/iso20022/api/StorageUnavailableTest.java` (new),
`src/test/java/dev/payments/iso20022/outbox/CrashBetweenPublishAndMarkTest.java` (new),
`src/test/java/dev/payments/iso20022/observability/ObservabilityTest.java`, `TASKS.md`, `PROGRESS.md`,
`.git-commit-msg.txt`.

## 2026-08-27 (later) - pushed, and CI's first run earned its keep immediately

Seven commits pushed to `origin/main` after rebasing onto `8606a56 Create LICENSE`, which had been
added on GitHub in the meantime. Linear history, no merge commit, no force push.

**The first CI run this repository has ever had failed in 13 seconds - both jobs, at the first line
that invokes a script.** `mvnw` and all four `scripts/*.sh` were recorded in the index as `100644`,
so `./mvnw` is not executable on a Linux runner and the step dies before Maven is reached.

It has been that way since the initial commit, and no amount of local verification could have found
it: `core.fileMode` is false on this Windows checkout, so git ignores the working tree's mode
entirely. `ls -la` shows `-rwxr-xr-x`, `git ls-files -s` shows `100644`, and bash on Windows never
consults the bit. Everything passed locally, every time, for the whole project.

A reviewer cloning this repository on Linux or macOS would have hit it on the **first command
`README.md` tells them to type**. That is worth recording plainly, because it is the honest answer to
"why bother activating CI when the gate already passes locally": *the gate passing locally was never
evidence that a stranger could run it.*

Fixed with `git update-index --chmod=+x mvnw scripts/*.sh` (`d70488d`). `mvnw.cmd` stays `100644` -
it is a Windows batch file with no use for the bit. Nothing guards this with a test and nothing
should; the guard is the workflow, which is exactly how it surfaced.

Re-run green: **run 33104550292 on `d70488d`** - `mvnw verify` 176 s success, `README commands` 175 s
success with the on-failure log step correctly skipped, `docker kill durability` skipped as its
`workflow_dispatch` condition intends. T024 closed.

One flake seen on the way, recorded rather than smoothed over:
`AdmissionControlTest.theConfiguredCapacityAdmitsNormalConcurrency` errored once locally with
`ResourceAccessException: I/O error on POST` - 200 concurrent POSTs against embedded Tomcat on a
two-core host, a connection-level failure rather than an assertion. Green on re-run and in CI. It is
the same family as T022 and is noted there rather than filed separately, since one sighting is not
yet a pattern.

## 2026-08-27 (later still) - T025: the Kafka client is built somewhere that holds nothing

The 46-second connection hold recorded in ADR 0008 is fixed, and the fix is smaller than the
investigation was.

`KafkaClientWarmUp` builds the producer, fetches the relay topic's metadata and resolves the cluster
id on `ApplicationReadyEvent`, on a virtual thread. Three deliberate constraints shaped it:

- **Off the start-up thread.** Resolving a cluster id contacts the broker. Doing it inline would make
  the application's readiness depend on the broker being up - the exact coupling ADR 0001 exists to
  remove, and it would gate `docker compose up` on a service the outbox is built to tolerate being
  absent.
- **Best effort.** A failure is logged and dropped; the relay then pays the cost on its first poll
  precisely as before. Nothing is worse for having tried.
- **Gated on `iso20022.relay.enabled`.** Most test contexts in this suite have no Kafka container at
  all, so an unconditional warm-up would add its operation timeout to each. Asserted by
  `OutboxConcurrencyTest.theKafkaWarmUpIsNotRegisteredWhenTheRelayIsOff`.

Re-measured on the same host with the same cold-stack procedure - `compose down`, then
`up -d --build --wait`, then a single POST:

| cold-stack first event | before | after |
|---|---:|---:|
| `created_at` -> `sent_at` | 46 s | **0.146 s** |
| Hikari "apparent connection leak" warnings | 1 | **0** |
| thread that built the Kafka client | `scheduling-1`, inside `publishBatch()` | `kafka-client-warmup` |

The client still takes about 2.2 s to build, and that number is worth keeping in view: **the 46 s was
never the client being slow, it was the client being built in the wrong place.** A timeout would have
capped the symptom; moving the work removed it.

Two things the project's own rules caught during the work, both improvements:

- Checkstyle's `IllegalCatch` rejected `catch (RuntimeException)`. It now catches the same
  Spring/Kafka exception pair `OutboxPublisher` catches, and the warm-up thread carries an uncaught
  handler - otherwise an unexpected failure on a thread nobody joins would be printed to stderr by
  the JVM's default handler, unstructured and outside the log pipeline.
- The assertion is on the mechanism, not the clock: the test resets `KafkaAdmin`'s cached cluster id
  to null, calls `warmUp()`, and asserts it is resolved. T022's lesson, applied without being asked.

**T026 stays open, and warming does not close it.** `max.block.ms` is still unasserted against the
relay transaction timeout. A warm client makes it far less likely to bite, since metadata is resolved
before the relay ever sends - but "less likely" is not a bound, and it remains the one relationship in
this design not enforced at startup.

Gate: `./mvnw -B clean verify` -> BUILD SUCCESS, 154 tests, 0 failures, 0 Checkstyle, 0 SpotBugs,
coverage met.

## 2026-08-29 - T026: the last unasserted way a batch could outlive its transaction

The task said "assert `max.block.ms` below the relay transaction timeout". Working it through, that is
not the rule - it is a looser rule that happens to look right.

`OutboxPublisher` checks its deadline **between** sends. A send issued one nanosecond inside the budget
still runs to completion, so a batch can last `batchBudget` plus one blocking call:

    batchBudget 10.5s  +  max.block.ms  <  transaction-timeout 15s   =>   max.block.ms < 4.5s

Not 15 s. Overrunning is not a slow batch, it is a lost one: the transaction times out on its next
statement and the whole batch rolls back, discarding every attempt count and backoff it recorded -
exactly the pathology `batchBudget()` exists to prevent. Leaving this gap open made the other two
bounds read stronger than they were.

`RelayProperties` now owns both halves, `batchBudget()` and `blockingHeadroom()`, so the 70 %
multiplier exists in one place instead of being duplicated in `OutboxPublisher`, and the two startup
invariants read as one rule rather than two coincidences.

**The value was measured, not guessed** - which is what the AC asked for and what made it a decision.
`KafkaClientWarmUp`'s log line was split by phase to get the number:

    producer 523 ms  |  metadata 2,348 ms  |  cluster id 357 ms

against a topic being auto-created on a just-started broker. Metadata is exactly what `max.block.ms`
bounds, so **4 s** - 1.7x the measured worst case, inside the 4.5 s ceiling. In production the warm-up
from T025 pays that cost before the relay ever sends; the bound is there for the case where it did not.

An **absent** `max.block.ms` fails the check too. Kafka's default is 60 s, four times the entire
transaction, so "unconfigured" is the worst case rather than a neutral one, and failing on absence is
what forces the value to be chosen rather than inherited.

Two things the project's own gates caught, both improvements:

- SpotBugs' `CT_CONSTRUCTOR_THROW`: a constructor that throws on a non-final class leaves a partially
  constructed object reachable through a subclass finalizer. `CertificateTrustValidator` had already
  answered this by being final; so is this. No suppression.
- Three consecutive full runs were required by the AC, and they are what proved the value safe: 157
  tests, 0 failures, 0 errors each, and no send hit the 4 s bound in any of them.

One failure seen along the way and **not** caused by this change, recorded rather than quietly re-run:
a context failed to load with `pki/trust-anchors.pem does not exist` - a `clean` racing a
not-yet-exited surefire JVM on Windows. `ProducerBlockingHeadroomCheck` never rejected anything in that
run; it was checked before drawing the conclusion.

With this, every way a batch can outlive its transaction is bounded at startup rather than in a
comment. ADR 0008's risk section is updated to say so.

## 2026-08-30 - T028: "no bare 500s" is now true for failures nobody foresaw

`CLAUDE.md` section 3 says "No bare 500s, no stack traces on the wire". The second half always held.
The first held only for failures somebody had anticipated: `ApiExceptionHandler` named eleven of them,
and anything else fell through to Spring's default error handling and came back as
`{"timestamp","status","error","path"}` - a second error shape for a client to parse, in the one case
where it has least to go on.

`ProblemType.INTERNAL_ERROR` and a catch-all close it. Two decisions worth recording:

**The detail is fixed text, not the exception's message.** An unhandled failure is precisely when
internals are most interesting and least safe to publish - a SQL fragment, a JDBC URL, a file path.
The test throws a message containing `jdbc:postgresql://secret-host/payments` and asserts the response
carries neither it, nor the class name, nor a stack frame, nor `dev.payments`.

**The ordering risk is handled by scoping, not by luck.** This task was deliberately not bundled with
the 503 work because a catch-all in this advice can reorder Spring MVC's own 415 and 405 handling, and
turning three correct responses into one wrong one is a worse regression than the defect being fixed.
Two things prevent it: the advice is now scoped to `dev.payments.iso20022`, so it cannot claim an
actuator or springdoc failure and relabel it in this API's vocabulary; and Boot's
`ProblemDetailsExceptionHandler` is registered at `@Order(0)` while this advice is unordered and
therefore `LOWEST_PRECEDENCE`. The second is a claim about resolution order, so it is asserted rather
than reasoned about - `InternalErrorTest` pins 415, 405 and actuator in the same context as the
catch-all. **405 had no coverage at all before this.**

The controller that throws is `@Import`ed into that one context rather than component-scanned, so no
other test in the suite gains a route that explodes.

Gate: `./mvnw -B clean verify` -> BUILD SUCCESS, 162 tests, 0 failures, 0 Checkstyle, 0 SpotBugs,
coverage met.

## 2026-08-31 - T020: the 413 was right all along; Tomcat answered first

`PaymentInstructionController` checks `Content-Length` against the cap before reading a byte, and that
check was correct. It simply never got the chance.

Tomcat defaults to `continueResponseTiming=IMMEDIATELY` - it answers `100 Continue` as soon as it has
parsed the request headers, **before any application code runs**. `curl` sets `Expect: 100-continue`
by default for bodies over 1 KiB, so the ordinary case was: server sees a 2 MiB `Content-Length` it has
already decided to reject, says "go ahead", the client streams two megabytes, and the exchange stalls.
That is also why `curl -H 'Expect:'` had returned the right answer all along and plain `curl` had not -
the evidence in the original task pointed at the handshake, and the handshake is where it was.

**Reproduced before fixing**, over a raw socket, sending headers and no body at all:

    HTTP/1.1 100

One line, the whole bug. It is now the regression test. A raw socket rather than an HTTP client
because the assertion is about the *first* bytes the server writes, and every client library hides the
handshake behind its own timeout and retry behaviour - `java.net.http` included.

`ExpectContinueTiming` sets `ON_REQUEST_BODY_READ`, deferring the acknowledgement until
`getInputStream().read()` is first called. The oversized path throws before that, so the client's
first answer is the `413` itself. Spring Boot does not expose the setting as a `server.tomcat.*`
property, hence a connector customizer; the protocol cast is guarded so an unexpected handler type
leaves the server booting rather than failing over a 100-continue nicety.

Verified end to end with the tool that found it, against the compose stack:

| 2 MiB body via `curl` | before | after |
|---|---|---|
| bytes uploaded | 2,097,152 | **0** |
| outcome | deadlock until client timeout | **413 + problem document in 0.2 s** |

And the regression that mattered more than the fix: deferring the acknowledgement is exactly what a
*valid* request depends on. The 7.4 KB signed example - over curl's 1 KiB Expect threshold, so it uses
the same handshake - returns `202` with all 7,452 bytes uploaded in 0.31 s. The chunked test is
unchanged and still passes.

**The backlog is now down to T027 alone**, which is a decision rather than a defect: whether
`spring-boot-starter-data-jpa` earns its place with no `@Entity` in the repository. That one is the
author's to make, because either answer changes what `CLAUDE.md` section 3 should say.

Gate: `./mvnw -B clean verify` -> BUILD SUCCESS, 163 tests, 0 failures, 0 Checkstyle, 0 SpotBugs,
coverage met.

## 2026-08-31 - T027: keep the JPA starter, and stop implying it does more than it does

The author's decision: keep it. Recorded as ADR 0009, which is what T027's first acceptance criterion
asked for - an ADR justifying keeping Hibernate for the transaction manager alone.

**A number in this file's own backlog was wrong and is corrected.** T027 claimed dropping to
`spring-boot-starter-jdbc` would "take roughly 2 s off every context start". Re-timed on an idle host
across the 11 Spring contexts a full `verify` builds:

| | |
|---|---|
| median per context | **0.07 s** |
| maximum | 1.51 s - the first build, paying Hibernate's class loading for the whole JVM |
| total across the entire suite | **2.3 s** |

The original 2 s was that first build, on a degraded host, misread as a per-context cost. It mattered
because it was the main argument for removing the dependency; corrected, the argument mostly
evaporates.

**The ADR does not defend the setting, it declassifies it.** With no `@Entity`,
`spring.jpa.hibernate.ddl-auto=validate` validates an empty set and catches nothing. What actually
guards the schema is Flyway owning every DDL statement and `SchemaBaselineTest` asserting the real
columns, constraints and partial indexes. `ARCHITECTURE.md` §5 and the `pom.xml` comment now say that
outright rather than leaving `validate` to look like the guard.

The reason to keep is risk, not cost. Swapping to `spring-boot-starter-jdbc` replaces
`JpaTransactionManager` beneath *every* transaction boundary in the system - the ingest transaction
`DockerKillDurabilityIT` proves under SIGKILL, the relay claim `CrashBetweenPublishAndMarkTest` and
`OutboxConcurrencyTest` exercise, the sweeper's guarded update. Those are the correctness argument of
this repository. Trading that for 70 ms per context is a bad deal, and getting there would mean
editing `ApplicationBootstrapTest` so that a refactor passes - the clearest available signal not to.

Three alternatives are rejected in the ADR, including the tempting cosmetic one: adding a token
`@Entity` so `validate` has something to validate. An entity no code reads is dead weight that looks
like a read model, needs maintaining as migrations land, and converts an honest "this guards nothing"
into a guard that checks one hand-written class. `CLAUDE.md` §1.6 forbids precisely that.

**The backlog is now empty.** Every task T001-T032 is done.

## 2026-09-01 - re-running the load test found something better than a new number

The point of the re-run was to refresh a stale figure: run D's publish-lag p99 of 30.2 s predates both
T025 and T026, so `docs/performance.md` was quoting a measurement of code that no longer exists.

**No new number was obtained, and that is the honest outcome.** At the same 150 req/s run D used, the
service did not shed load - it wedged, and never recovered. 634 of 11,265 requests succeeded, 7,237
timed out at the client's 60 s limit, and 998 of 1,276 outbox rows were still `PENDING` at the end. A
publish-lag percentile over that would be a number about nothing.

The failure signature is precise, which is the useful part:

```
state                | wait_event | count | longest
idle in transaction  | ClientRead |    16 | 00:16:43

payments-pool - Connection is not available, request timed out
(total=20, active=20, idle=0, waiting=236)
```

`idle in transaction / ClientRead` means PostgreSQL had finished the previous statement and was
waiting for the *application* to send the next one - for sixteen minutes. Those threads were inside
the ingest transaction, holding a connection, between `INSERT INTO payment_instruction` and their
commit. Forty Hikari leak warnings, all rooted at
`PaymentInstructionController.submit -> InstructionRecorder`.

**The first thing checked was whether I had caused it.** Every outbox row from the run ended with
`attempts = 0` and an empty failure history, so T026's `max.block.ms = 4000` never fired once - the
bound most likely to misbehave under load is exonerated by the data rather than by argument. T025,
T028 and T020 touch start-up and error paths only, and the configuration involved has been unchanged
since T014.

**The leading explanation is untested and is labelled that way.** `max-concurrent-ingests` is 256; on
two cores that is ~128x the virtual-thread carriers and 13x the connection pool, on a path this
repository itself calls CPU-bound. The experiment that would settle it - the same load with permits
below the pool size - could not be completed: the wedged container reached a state where Docker
reported `PID is zombie and can not be killed`. `docker-compose.yml` now passes
`INGEST_MAX_CONCURRENT` through so the experiment can be run without a rebuild. T033.

**A claim has been withdrawn.** `README.md` listed "graceful degradation under overload" among the
targets met, and `docs/performance.md` said the service "degrades exactly as designed". Run C's clean
shed at 300 req/s stands as a measurement, but it does not generalise and this run disproved the
general form. Both documents now carry the counter-evidence, and the README's met-targets list no
longer includes it.

Environment, stated because it moved mid-run: three containers from an unrelated project started on
this host partway through, taking it from five competing containers to eight. That makes the *rate* at
which this appeared not worth quoting - but it does not explain a process that never recovers. A busy
host produces slow responses, not a permanent wedge.
