# GOAL: strangler-jakartaee-migration

## Mission

One business domain, implemented twice, with traffic migrating between the two implementations at
runtime and no downtime:

- `legacy/` — Jakarta EE 8 (`javax.*`), EJB 3.2 stateless session beans, JAX-RS, JPA/Hibernate,
  container-managed transactions, JMS, deployed as a WAR on WildFly.
- `modern/` — Spring Boot 3.x on Java 21, same domain, same external contract.
- `gateway/` — a routing facade that directs each endpoint to legacy or modern based on
  configuration that can be changed without redeploying either side.

The artefact being sold here is not the code. It is the **evidence that the author has done a
legacy Java migration and knows where the bodies are buried.** The playbook is the product.

## Domain

Deliberately small and boring: a document-approval workflow. Submit a document, route it through
approval steps, query its audit trail. Complex enough to exercise transactions, messaging and
scheduling; small enough to implement twice.

## Functional requirements

1. Identical external HTTP contract from both implementations — enforced by **one** shared suite
   of REST Assured contract tests that runs against each in turn. Not two copies of the tests.
2. Gateway routes per endpoint via config, with a canary mode that mirrors read traffic to the
   modern implementation and asserts response equivalence without serving it.
3. Both implementations share the same Postgres schema and the same Flyway migration history.
   Migrations must be backward compatible: the legacy WAR must keep working after every migration.
4. Session state, transaction boundaries and JMS message formats must be compatible in both
   directions during the cutover window.
5. Rollback path: flipping the routing config back to legacy must be safe at any point, including
   mid-flight. Demonstrate this in a test.

## The playbook — `MIGRATION_PLAYBOOK.md`

This is the highest-value file in the repository. It must be written from the actual migration,
citing real file diffs, not from general knowledge. Cover at minimum:

- `javax.*` → `jakarta.*` namespace migration: what tooling handles it, what it silently misses.
- EJB `@Stateless` → Spring `@Service`: what you lose (pooling, container-managed concurrency,
  automatic retry semantics) and what you must rebuild.
- **CMT → Spring `@Transactional`: the semantic differences that cause production incidents.**
  Default rollback rules (checked vs unchecked exceptions) differ. `REQUIRES_NEW` differs in cost.
  Self-invocation silently bypasses the proxy. Document each with a failing test that proves it.
- JNDI `DataSource` → HikariCP: pool sizing, the timeout defaults that differ, and why the naive
  translation causes connection starvation under the same load the legacy app handled.
- JAX-RS → Spring MVC: exception mapper translation, content negotiation differences.
- `@Schedule` → `@Scheduled`, and why the naive translation breaks in a multi-instance deployment.
- MDB → `@JmsListener`: acknowledgement mode and redelivery differences.
- WildFly `standalone.xml` → Spring `application.yml`: a concrete mapping table.
- Testing strategy for a migration where the safety net is characterisation tests, not unit tests.
- A pre-flight checklist and a rollback runbook.

## Non-functional requirements

- `docker compose up` starts WildFly + Spring Boot + Postgres + gateway + broker.
- One command runs the shared contract suite against both implementations and prints a
  side-by-side pass/fail matrix.
- A benchmark comparing throughput and p99 latency of both implementations on identical hardware,
  with the numbers in the README and the methodology documented. If modern is slower, say so and
  explain why — an honest negative result is more credible than a suspiciously flattering one.

## Explicitly out of scope

Kubernetes, service mesh, multi-region. The point is the migration mechanics, not the platform.
