# 0009. Keeping the JPA starter although the repository has no `@Entity`

Status: Accepted
Date: 2026-08-31

## Context

`spring-boot-starter-data-jpa` is a dependency. There is no `@Entity` anywhere in this repository,
and there never has been.

Every statement in this system is hand-written SQL over `JdbcTemplate`, deliberately: the correctness
of the load-bearing ones *is* the exact statement issued. `INSERT … ON CONFLICT (msg_id) DO NOTHING`
is the idempotency guarantee (ADR 0002); `SELECT … FOR UPDATE SKIP LOCKED` is what makes N relay
instances safe (ADR 0001); the sweeper's guarded `UPDATE … WHERE status = 'ACCEPTED'` is what makes it
idempotent. An ORM that decided on its own to `SELECT` first and `INSERT` second would reintroduce the
check-then-act race the constraint exists to remove. None of that is going to change.

So the starter is carrying Hibernate for exactly two things:

1. **`JpaTransactionManager`**, which backs every `@Transactional` boundary in the service.
2. **`spring.jpa.hibernate.ddl-auto=validate`**, mandated by `CLAUDE.md` §3 as a guard against schema
   drift.

**The second of those currently guards nothing, and this ADR exists partly to stop pretending
otherwise.** With no entities, Hibernate validates an empty set against the database and reports
success. It cannot detect drift because it has nothing to compare. The `pom.xml` comment claiming
"JPA carries the entity/read model" was simply false and has been corrected; this record is where the
rest of the honesty goes.

What actually guards the schema is Flyway, which owns every DDL statement, and `SchemaBaselineTest`,
which asserts the real columns, the primary key that enforces idempotency, the foreign keys and the
partial indexes the sweeper and relay claims depend on. Those are the guard. `ddl-auto=validate` is a
tripwire for the day an entity appears.

## What it costs, measured

Timed from `Processing PersistenceUnitInfo` to `Initialized JPA EntityManagerFactory` for every
EntityManagerFactory the suite builds, read from the structured log timestamps in the Surefire reports
by `scripts/measure-jpa-bootstrap.sh` after one `./mvnw -B clean verify` on a developer workstation:

| | |
|---|---|
| EntityManagerFactory builds in the suite | 15 |
| Median per build | **0.061 s** |
| Maximum | 2.359 s — the first build, which pays Hibernate's class loading for the whole JVM |
| Total across the entire suite | **3.273 s** |

An earlier note in `TASKS.md` put this at "roughly 2 s off every context start". That was wrong: the
large figure is the *first* build, and it was read as a per-context cost. It is a one-time
class-loading cost plus a median of about 60 ms per context. The correction matters, because that
number was the main argument for removing the dependency.

For the running application the cost is one EMF build per process — the first-build case above —
against a cold start that `scripts/cold-start.sh` measured at 14 s to healthy for the whole stack.

## Decision

**Keep it.**

The alternative is not free, and what it costs is paid in the wrong currency. Dropping to
`spring-boot-starter-jdbc` replaces `JpaTransactionManager` with `DataSourceTransactionManager`
*beneath every transaction boundary in the system* — the ingest transaction whose atomicity
`DockerKillDurabilityIT` proves under `SIGKILL`, the relay's claim transaction that
`CrashBetweenPublishAndMarkTest` and `OutboxConcurrencyTest` exercise, and the sweeper's guarded
update. Those are not incidental tests; they are the entire correctness argument of this system.

Swapping the machinery underneath them to reclaim about 60 ms per context, plus a one-time
class-loading cost, is a bad trade. It would also
require editing `ApplicationBootstrapTest`, which asserts the resolved `ddl-auto` value — changing a
test so that a refactor passes is the clearest available signal that the refactor is not worth making.

Keeping it also leaves `CLAUDE.md` §3 and `ARCHITECTURE.md` §5 true as written. Removing it would make
both vacuous and require rewriting the constitution to accommodate a dependency change, which is a
larger edit than the one being avoided.

## Rejected alternatives

- **Swap to `spring-boot-starter-jdbc`.** Above. The saving is real but small and one-time; the risk
  sits under every durability and concurrency guarantee in the repository.
- **Add a token `@Entity` so `ddl-auto=validate` has something to validate.** This is the tempting
  cosmetic fix and it is worse than the gap. An entity that no code reads is dead weight that looks
  like a read model, it would need mapping to stay correct as migrations land, and it would convert an
  honest "this currently guards nothing" into a guard that checks one hand-maintained class. `CLAUDE.md`
  §1.6 forbids exactly this kind of speculative structure.
- **Keep JPA but delete the `ddl-auto` property.** Removes the tripwire silently. The property costs
  nothing while there are no entities and starts working the moment there is one; deleting it means
  whoever adds the first entity inherits Hibernate's default behaviour without noticing. It also
  violates §3 outright.
- **Keep it and say nothing.** What the repository did until now. A reviewer who greps for `@Entity`,
  finds none, and reads a pom comment claiming JPA "carries the entity/read model" learns something
  about the project that no other comment in it would have told them.

## Consequences

- Hibernate is on the classpath and in the startup path to supply a transaction manager. That is
  stated plainly here rather than implied to be something more.
- `spring.jpa.hibernate.ddl-auto=validate` is a **tripwire, not an active guard**. Schema drift is
  caught by Flyway owning DDL and by `SchemaBaselineTest` asserting the real schema. `ARCHITECTURE.md`
  §5 now says so instead of implying `validate` is doing the work.
- If cold start ever becomes the binding constraint, this is a known and measured lever — worth about
  3.3 s across an entire test suite and one first-build cost (2.4 s in the run above) to the
  application, so it is unlikely to
  be the right one.
- The decision is reversible and cheap to revisit. Nothing in the design depends on JPA being present;
  that is precisely why removing it is not urgent.
