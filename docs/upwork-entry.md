# Upwork portfolio entry

## Title

ISO 20022 Payment Processor: Spring Boot, Kafka Outbox, Exactly-Once Storage

## Case study

**Problem.** A payment service receiving signed ISO 20022 pain.001 files must reject bad input, store
each payment exactly once despite client retries, and still publish it when the broker or the service
fails.

**Solution.** A Java 21 Spring Boot service with hardened XML parsing, XSD and XMLDSig validation, an
idempotent PostgreSQL insert and a transactional outbox relaying pacs.008 events to Kafka.

**Results.** 170 automated tests at 89.5 % line coverage, run against real PostgreSQL and
Kafka. Failure-mode tests found and fixed a defect where a broker outage dead-lettered healthy payments.

**Stack.** Java 21, Spring Boot, PostgreSQL, Kafka, Testcontainers, Docker Compose.

Word count of the case study above (the four paragraphs, labels included): 100, counted with
`sed -n '/^## Case study/,/^Word count/p' docs/upwork-entry.md | sed '1d;$d' | wc -w`.

## Skill tags

1. Java
2. Spring Boot
3. Apache Kafka
4. PostgreSQL
5. ISO 20022

## Media

| File | What it shows | Dimensions (verified) |
|---|---|---|
| [`docs/cover.png`](cover.png) | Cover: title, one-line summary, architecture diagram, stack | 1600 × 1200 |
| [`docs/architecture.png`](architecture.png) | Architecture diagram exported from `docs/architecture.mmd` | 1568 × 588 |

Both are produced by `scripts/render-cover.sh`, which prints the cover's dimensions read from the PNG
header. The architecture PNG's dimensions were read the same way (bytes 16–23 of the file, the IHDR
width and height).

## Test count

170 tests, 0 failures, 0 errors, 0 skipped, in 31 test classes. Obtained by running
`./mvnw -B clean verify` and then `./scripts/test-summary.sh`, which sums the `tests`, `failures`,
`errors` and `skipped` attributes of every `TEST-*.xml` in `target/surefire-reports` and
`target/failsafe-reports` (the "Tests run" totals Surefire and Failsafe print).
