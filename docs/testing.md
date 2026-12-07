# Testing strategy

`./mvnw -B verify` runs 170 tests in 31 classes; two `@Tag("timing")` tests are excluded
from it and explained under [Determinism](#determinism-and-what-it-cost), and `DockerKillDurabilityIT`
runs only under `-Pdurability`. The organising principle is that **a test exists to prove a decision,
not to cover a line**: the JaCoCo floor is 80 % of lines and the measured figure is 89.5 % (1066 of
1191 lines, generated JAXB bindings excluded), but the number is a by-product. Both figures come from
`./scripts/test-summary.sh` after `./mvnw -B clean verify`. What follows is the map from "this
repository claims X" to "here is the test that fails if X stops being true".

## Levels

| Level | Runs against | What it verifies | Where |
|---|---|---|---|
| **Unit** | nothing external | pure logic: backoff arithmetic, the `pain.001` → `pacs.008` mapping table, admission-control permit accounting, XSD violation collection | `ingest/`, `outbox/`, `signature/` |
| **Integration** | **real PostgreSQL, real Kafka** via Testcontainers | persistence, idempotency constraints, `jsonb` failure history, transaction boundaries, the full HTTP pipeline | `instruction/`, `outbox/`, `api/` |
| **Concurrency** | real PostgreSQL | `FOR UPDATE SKIP LOCKED` under two simultaneous publishers; two sweepers racing one instruction; 20 simultaneous identical submissions | `OutboxConcurrencyTest`, `InstructionStatusSweeperTest`, `IdempotentPersistenceTest` |
| **Security** | real HTTP endpoint | XXE, billion laughs, any DTD at all, tampered content, misplaced signature, two signatures, partial-document reference, untrusted issuer, expired certificate | `HardenedXmlParserTest`, `SignatureVerificationTest`, `CertificateTrustTest`, `PaymentInstructionIngestTest` |
| **Observability** | real Kafka + an in-memory OTel span exporter | correlation id survives the broker boundary, logs are one JSON object per line carrying it, every failure path has a counter, no metric tag carries payment data | `ObservabilityTest`, `TracingTest` |
| **Durability** | the `docker compose` stack | `SIGKILL` mid-load: nothing lost, nothing half-written, asserted per `MsgId` | `DockerKillDurabilityIT` (profile) |
| **Performance** | the `docker compose` stack | ingest latency and throughput, publish lag, relay batching | `IngestSimulation` (profile) |

**Testcontainers against the real engine, never H2.** This system depends on
`ON CONFLICT DO NOTHING`, `FOR UPDATE SKIP LOCKED`, `jsonb` concatenation, `bytea` and
`RETURNING extract(epoch FROM ...)`. An in-memory substitute reproduces none of them faithfully, so a
green suite against H2 would be evidence of nothing. Kafka is the real broker for the same reason: the
`records-per-request-avg` assertion in `RelayThroughputTest` reads a genuine producer metric.

The containers are deliberately leaked static singletons rather than `@Container` fields — a
`@Container` field is stopped when its declaring class finishes, so every test class would
pay the start-up cost again. Ryuk reaps them when the JVM exits.

## Claim → test

| The repository claims | It fails if this test fails |
|---|---|
| A DTD, an external entity or a billion-laughs body is rejected at parse time | `HardenedXmlParserTest.rejectsAnyDoctypeDeclarationEvenAHarmlessOne`, `.rejectsBillionLaughsWithoutExhaustingMemory`, `PaymentInstructionIngestTest.rejectsAnExternalEntityAndMakesNoOutboundConnection` |
| Every hardening feature listed in ADR 0005 is actually in effect | `HardenedXmlParserTest.everySecurityFeatureFromAdr0005IsInEffect` — asserted against the same constant the parser configures itself from, so a test that merely re-lists the settings cannot pass vacuously |
| Schema validation reports **every** violation with its XPath, not the first | `PaymentInstructionIngestTest.reportsEveryViolationWithAnXpath`, `.reportsThePositionalIndexOfARepeatedElement` |
| The document is parsed **once**, so what was verified is what was bound | `SignatureVerificationTest.theDocumentIsParsedExactlyOncePerIngest` |
| A signature is accepted at exactly one path, in exactly one copy, covering the whole document | `SignatureVerificationTest.rejectsASignatureOutsideSupplementaryDataAsMissing`, `.rejectsASchemaValidDocumentCarryingTwoSignatures`, `.rejectsAReferenceThatDoesNotCoverTheWholeDocument` |
| A *valid* signature from an unknown issuer is not an authenticated message | `CertificateTrustTest.rejectsAValidSignatureFromAnUntrustedIssuer` |
| Expired is a different answer from untrusted | `CertificateTrustTest.rejectsACertificateThatChainsCorrectlyButHasExpired` |
| The service refuses to start with an empty trust set rather than rejecting everything | `CertificateTrustTest.refusesToStartWhenTheTrustAnchorFileIsMissing`, `.refusesToStartWhenTheTrustAnchorFileCarriesNoCertificate` |
| Revocation checking is off **explicitly**, not by default | `CertificateTrustTest.revocationCheckingIsExplicitlyDisabledRatherThanLeftToTheDefault` |
| Resubmitting identical bytes writes nothing and returns the original `Location` | `IdempotentPersistenceTest.identicalResubmissionReplaysWithoutWritingAnything` |
| Same `MsgId`, different bytes is a loud `409` | `IdempotentPersistenceTest.differentPayloadUnderTheSameMsgIdIsRejectedLoudly` |
| 20 simultaneous identical submissions produce one row | `IdempotentPersistenceTest.twentyConcurrentIdenticalSubmissionsProduceOneRow` |
| Every decision timestamp comes from the database, not an application clock | `IdempotentPersistenceTest.timestampsComeFromTheDatabaseNotTheApplicationClock`, `PublishLagTest.theLagIsDatabaseTimeNotApplicationTime` |
| The instruction and all its outbox rows are one transaction | `OutboxAndMappingTest.instructionAndOutboxAreWrittenInOneTransaction`, and `DockerKillDurabilityIT` for the crash case |
| The claim query really uses `FOR UPDATE SKIP LOCKED` | `OutboxConcurrencyTest.theClaimQueryUsesSkipLocked` — asserted against the SQL constant, because dropping the clause in a refactor would leave every functional test green while serialising the relay |
| Two relay instances publish every row exactly once and neither blocks | `OutboxConcurrencyTest.twoRelayInstancesPublishEveryRowExactlyOnceAndNeitherBlocks` |
| A publish failure is retried with growing backoff and not reclaimed early | `DeadLetterTest.aFailedPublishRecordsAnAttemptAndSchedulesTheNextOne`, `.aRowIsNotReclaimedBeforeItsBackoffElapses`, `.backoffDoublesAndThenStopsAtTheCap` |
| An exhausted row leaves the outbox for the DLQ, and does so once | `DeadLetterTest.afterTheLastAttemptTheRowMovesToTheDeadLetterTableAndLeavesTheOutbox`, `.deadLetteringIsIdempotent` |
| One poison message never blocks the healthy rows in its batch | `DeadLetterTest.aPoisonRowNeverBlocksTheHealthyRowsBehindIt` |
| An oversized body is refused before the client sends it | `PaymentInstructionIngestTest.anOversizedBodyIsRefusedBeforeTheClientIsInvitedToSendIt` — driven over a raw socket, because the assertion is about the *first* bytes the server writes and every HTTP client hides the handshake |
| A batch stops before its transaction times out (ADR 0008) | `DeadLetterTest.aBatchStopsBeforeItsTransactionTimesOut`, `RelayThroughputTest.aBatchStillRespectsTheBudgetDerivedFromTheTransactionTimeout`, `OutboxConcurrencyTest.startupFailsIfPublishTimeoutCouldOutliveItsTransaction` |
| Sends are issued before any is awaited, so the producer actually batches | `RelayThroughputTest.theProducerActuallyBatchesBecauseSendsAreIssuedBeforeBeingAwaited` — reads the producer's own `records-per-request-avg` |
| **A crash between the broker acknowledgement and the marking commit republishes the event** | `CrashBetweenPublishAndMarkTest` — the window the whole at-least-once contract rests on |
| **Concurrent identical submissions store, outbox and publish exactly once; concurrent different payloads under one `MsgId` accept exactly one** | `scenario.ConcurrentDuplicateSubmissionTest` — 16 clients behind one `CountDownLatch`, asserted down to the Kafka records |
| **A schema-invalid document is an RFC 9457 problem document and nothing is stored** | `scenario.InvalidXsdRejectedWithProblemDetailTest` |
| **A broker outage never dead-letters an event; everything is published after recovery** | `scenario.BrokerOutageRecoveryTest` — pauses the broker past the retry budget. Failed before the D1 fix in `docs/audit.md` |
| **A crash after the ingest commit and before publish loses nothing and publishes once** | `scenario.CrashBetweenCommitAndPublishTest` — a second application context plays the restarted process |
| **The demo messages get the answers the demo script expects** | `DemoMessagesTest` |
| **A database outage is a `503` problem document and never a bare `500`, and nothing uncommitted is acknowledged** | `StorageUnavailableTest` |
| **Even an unforeseen failure is a problem document, and leaks nothing from the exception** | `InternalErrorTest` — which also pins the `415` and `405` that a catch-all most easily breaks |
| Terminal status is delete-safe, idempotent and race-safe | `InstructionStatusSweeperTest.oneSentAndOneDeadLetteredIsPartiallyDeadLettered`, `.reRunningTheSweepChangesNothingAndAppendsNoHistory`, `.twoSweepersRacingProduceExactlyOneTransition`, `.theSweepDoesNotUseANotExistsPredicateOverOutboxStatus` |
| No endpoint, log line or metric tag leaks payment data | `InstructionStatusQueryTest.theResponseCarriesNoPayloadAndNoPersonalData`, `ObservabilityTest.noMetricTagCarriesPaymentData`, `DeadLetterTest.theDlqEndpointShowsTheFailureHistoryAndNoPayload` |
| A caller-supplied correlation id is honoured, and a hostile one is not | `ObservabilityTest.aCallerSuppliedCorrelationIdIsHonoured`, `.aLogInjectingCorrelationIdIsNeverPassedThrough` |
| A trace follows the payment across the broker boundary | `TracingTest.oneSubmissionProducesLinkedSpansAcrossHttpAndTheBroker` |
| Overload sheds with `429` + `Retry-After`, and no permit is ever leaked | `AdmissionControlTest.aShedRequestIsAFourTwentyNineWithRetryAfterAndWritesNothing`, `.everyExitPathReleasesItsPermit` |
| The shipped XSDs are the ones `NOTICE.md` records | `Iso20022SchemasTest.shippedSchemaDigestsMatchTheOnesRecordedInNotice` |
| Every emitted document is valid `pacs.008.001.09` | `OutboxAndMappingTest.everyStoredPayloadValidatesAgainstThePacs008Schema` |
| The README's example works and its error table names real problem types | `ReadmeExampleTest`, plus `scripts/verify-readme.sh` which executes every fenced command in it |

## Determinism, and what it cost

Three findings worth more than the tests they produced:

- **Schedulers are off by default** (`src/test/resources/application.properties`). Spring keeps every
  cached context alive for the whole JVM fork, schedulers included, so one left running in a finished
  class's context goes on mutating the shared database while a later class asserts counts. Three
  classes turn them back on and mark their context dirty so the scheduler dies with it.
- **`TestDatabase.clear` retries, and its javadoc records three rejected alternatives with the failure
  each produced** — four sequential `DELETE`s (foreign-key violation against a concurrent sweeper),
  `TRUNCATE` (deadlock against a scheduler holding `ACCESS SHARE`), and one statement with
  data-modifying CTEs (still lost to a snapshot race, reproduced intermittently). The statement shape cannot fix it;
  only removing the concurrency could, and those classes exist to run it.
- **A wall-clock assertion measures the host as much as the code, and `RelayThroughputTest` has two
  of them.** `aBatchPublishesAtLeastThreeTimesFasterThanAwaitingEachSendInTurn` asserts the pipelined
  path beats a sequential baseline by 3×, and on a two-core host under full-suite load it was observed
  to *invert* when five scheduler-enabled classes competed for the cores [PLACEHOLDER: isolated and
  full-suite ratios — run `./mvnw -B test -Ptiming` on an idle host].
  `aBatchStillRespectsTheBudgetDerivedFromTheTransactionTimeout` asserts that a batch of 200 tiny
  records abandons none of them, and it **failed once during the 2026-08-27 pass** with part of
  the batch abandoned and the whole 10.5 s batch budget spent, on a two-core host with a warm producer. Both are
  the same defect in the test rather than in the code, and both are tracked as **T022**.
  Explicitly not to be fixed by lowering either threshold: that would make the tests unable to detect
  a regression to serialised sends. Both now carry `@Tag("timing")` and Surefire excludes that tag:
  run them deliberately with `./mvnw -B test -Ptiming` on a quiet machine, where they measured a
  **29.8x** speedup.

  **The regression they exist to catch is still caught by the default gate**, by the better
  assertion. `theProducerActuallyBatchesBecauseSendsAreIssuedBeforeBeingAwaited` reads the producer's
  own `records-per-request-avg`, which is a property of the mechanism and not of available CPU.
  Proven rather than asserted: reverting `OutboxPublisher` to await each send in turn makes it report
  `records-per-request-avg was 1.00` and fail, on the same host, in the same run.

  Tagging the two also exposed a hidden dependency worth recording — the excluded test was the only
  thing warming the Kafka producer, so removing it from the run made the *mechanism* test inherit the
  first-send cost that ADR 0008 documents and spend its batch budget. The warm-up now lives in
  `@BeforeEach`, and the mechanism test publishes 50 rows rather than 200, because 50 demonstrate
  batching exactly as well and 200 additionally require the batch to fit inside a 10.5 s budget —
  a wall-clock requirement smuggled into a mechanism assertion.

## Running it

```bash
./mvnw -B verify
```

Unit + integration + concurrency + security + observability, then Spotless, Checkstyle, SpotBugs and
the 80 % JaCoCo line-coverage gate. Requires a working Docker daemon; nothing else. This is what CI
runs on every push.

Two suites are excluded from the default gate because they need the compose stack up and take
minutes:

```bash
docker compose up -d --build --wait
./mvnw -B verify -Pdurability      # SIGKILLs the app container mid-load
./mvnw -B gatling:test -Ploadtest  # see docs/performance.md
```

Both are excluded by construction rather than by convention: `DockerKillDurabilityIT` is named `*IT`
so only Failsafe picks it up, and `IngestSimulation` is a Gatling `Simulation` rather than a `*Test`
so Surefire ignores it. It still compiles on every build, which is what stops a load test nobody ran
this month from rotting against an API it no longer matches.

## Known gaps

Stated rather than left to be discovered:

- **The relay throughput ratio test is host-sensitive** (**T022**, above).
- **Ordering across `pacs.008` events is not tested because it is not guaranteed.** `SKIP LOCKED`
  trades global order for concurrent relays; consumers must be order-independent.
- **Certificate revocation** is out of scope (ADR 0004), so there is nothing to test.
- **The `503` path is exercised by suspending the connection pool**, not by stopping PostgreSQL. The
  container is shared with every other class in the fork, so a test that stopped it would fail the
  suite rather than the assertion.
