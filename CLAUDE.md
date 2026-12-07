# Project Constitution

You are operating as a principal-level backend engineer on a **public portfolio repository**.
This repo is read by prospective clients. Every commit is evidence of engineering judgement.
Optimise for correctness, auditability and reviewability — not for speed of delivery.

---

## 1. HARD CONSTRAINTS — never violate

1. **Never run `git commit`, `git push`, `git add`, `git reset`, `git rebase`, `git checkout -b`,
   or any history-mutating command.** The human author writes every commit. Your job ends at a
   clean working tree plus a proposed message in `.git-commit-msg.txt`.
2. **Never invent facts.** If a library API, XSD element or spec detail is uncertain, say so and
   stop. Do not produce plausible-looking code against an API you have not verified.
3. **Never leave the build red.** A slice is not complete until `./mvnw -B verify` exits 0.
4. **No secrets in the repo.** Credentials, keys and certificates live in `.env` (gitignored).
   Ship `.env.example` with dummy values only. Test keypairs go in `src/test/resources/` and are
   explicitly labelled `TEST-ONLY-DO-NOT-USE-IN-PRODUCTION`.
5. **Scope discipline.** Touch only files required by the current task in `TASKS.md`. If you
   discover unrelated defects, append them to `TASKS.md` as new tasks. Do not fix them now.
6. **No speculative abstraction.** No interface with a single implementation. No `BaseService`.
   No generic `Util` classes. Build for the requirement in front of you.

---

## 2. STATE FILES — the memory that survives context resets

Your context window will be cleared between tasks. These files are the source of truth:

| File | Owner | Purpose |
|---|---|---|
| `docs/ARCHITECTURE.md` | you | Component map, data flow, deployment topology |
| `docs/adr/NNNN-*.md` | you | One ADR per non-obvious decision |
| `TASKS.md` | you | Ordered backlog, one line per task, machine-readable status |
| `PROGRESS.md` | you | Append-only log: what was done, files touched, gate result |
| `.git-commit-msg.txt` | you | Proposed commit message for the human (overwritten each slice) |

**Always re-read `TASKS.md` and `PROGRESS.md` at the start of any task.** Never rely on memory
of previous sessions.

`TASKS.md` line format — do not deviate:

```
- [ ] T007 (deps: T003,T004) Persist inbound message with idempotent upsert
      AC: duplicate message_id insert returns 200 and does not create a second row
      AC: integration test proves it against a real Postgres via Testcontainers
```

Statuses: `[ ]` TODO · `[~]` IN PROGRESS · `[x]` DONE · `[!]` BLOCKED (reason on next line).

---

## 3. ENGINEERING STANDARDS

**Java**
- Java 21. Use records for DTOs and value objects, sealed interfaces for closed hierarchies,
  pattern matching over instanceof chains, virtual threads for blocking I/O fan-out.
- Constructor injection only. No `@Autowired` on fields. No `@Value` on fields.
- Package by feature (`payment.ingest`, `payment.validate`), never by layer (`controllers`, `services`).
- No Lombok. Records and IDE-generated code are sufficient and keep the build honest.
- Immutable by default: `final` fields, no setters, defensive copies of collections at boundaries.

**Persistence**
- Flyway owns the schema. `spring.jpa.hibernate.ddl-auto=validate` in every profile. Never `update`.
- No `@OneToMany` without an explicit fetch strategy and a comment justifying it.
- Every write path is idempotent or explicitly documented as not being so.
- Long-running queues use `SELECT ... FOR UPDATE SKIP LOCKED`, never application-level locking.
- Transaction boundaries live in one place per use case. No `@Transactional` on private methods,
  no self-invocation (it silently does nothing — this is a defect, flag it if you see it).

**API**
- Errors use RFC 9457 `ProblemDetail`. No bare 500s, no stack traces on the wire.
- Every endpoint documented via springdoc OpenAPI annotations.
- Request validation with Jakarta Bean Validation at the boundary; domain objects assume validity.

**Testing**
- Unit tests for pure logic. Integration tests for anything crossing a process boundary.
- Integration tests use **Testcontainers against the real engine** (Postgres, Kafka, Keycloak).
  H2 and in-memory substitutes are forbidden — they hide dialect and locking behaviour.
- No mocking of types you do not own, except at explicit anti-corruption boundaries.
- Every bug fix begins with a failing test that reproduces it.
- Line coverage ≥ 80% enforced by JaCoCo; the build fails below it.

**Observability**
- Structured JSON logging with a correlation id propagated across all async boundaries.
- Micrometer counters/timers on every external call and every message-processing outcome.
- Forbidden: `System.out.println`, `e.printStackTrace()`, `catch (Exception e) {}`,
  logging an exception and rethrowing it (double-logging).

**Documentation**
- `README.md` must let a stranger run the system with `docker compose up` and nothing else.
- Architecture diagrams as Mermaid in markdown. No image files.
- Every ADR states: Context, Decision, Consequences, **Rejected Alternatives and why**.

---

## 4. INTELLECTUAL PROPERTY

This repository must contain **zero** code, schema, identifier, domain term or configuration
derived from the author's employer. Everything is built from public specifications only.
If a request would require employer-specific knowledge, stop and say so.

---

## 5. HOW TO RESPOND

- No preamble, no summary of what you are about to do. Act, then report.
- When blocked, state the blocker, the two options you considered, and your recommendation. Stop.
- Never claim something works because it "should". Claim it works because the gate passed and
  paste the output.

---

## 6. PORTFOLIO RULES

Global rules for portfolio work on this repository, added in the portfolio pass. They sit alongside
the sections above; the one deliberate exception to §3 is that exported images of the Mermaid
diagram (`docs/architecture.png`, `docs/cover.png`) are kept next to their source
`docs/architecture.mmd` for the README and the portfolio listing.

- **Stack.** Keep the existing stack and database unless a change is clearly required.
- **Code style.** Layered controller → service → repository; records for DTOs; no entities in API
  responses; constructor injection; Bean Validation at the boundary; RFC 7807 / 9457 `ProblemDetail`
  errors. Simple, production-quality, no speculative abstractions.
- **Tests.** JUnit 5, AssertJ, REST Assured, Testcontainers with real containers. No H2, no
  persistence mocks.
- **Data.** Synthetic only. No real company, employer or bank names anywhere. BICs and IBANs must be
  obviously synthetic test values (BIC location code `00`, IBAN check digits `00`).
- **Numbers.** Never invent one. Every metric in the README or `docs/` comes from a script in this
  repository that was actually run; otherwise write `[PLACEHOLDER: what/how to measure]`.
- **Git.** Small conventional commits (`feat:`, `fix:`, `test:`, `docs:`, `chore:`, `ci:`), one logical
  change each. No AI attribution trailers.
- **Fixes.** Every fix ships with a test that fails before it and passes after it, verified by running
  the test against the unfixed code first. Each defect gets its own `fix:` commit.
- **Gate.** `./mvnw -B verify` passes before work is finished.
- **Secrets.** None committed; `.env.example` holds dummy values; test PKI material is generated or
  clearly labelled test-only.
- **README outline.** Summary (problem → solution → result); architecture diagram
  (`docs/architecture.mmd` + exported PNG); quick start with `docker compose up` and the demo script;
  how it is tested; results table (measured only); design decisions and trade-offs; tech stack. CI
  badge at the top. Link deeper material rather than duplicating it.
