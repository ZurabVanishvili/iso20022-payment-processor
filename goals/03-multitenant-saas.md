# GOAL: multitenant-saas (name it something real — never "demo-app")

## Mission

A small but genuinely production-shaped multi-tenant SaaS: React 19 + TypeScript frontend,
Spring Boot 3 / Java 21 backend, OIDC authentication, per-tenant data isolation, full audit trail.
Deployed live at a public URL with seeded demo tenants a stranger can log into.

This is the breadth exhibit. Its job is to convert the client who wants "Java backend + React"
and will click the demo link but never open the repository. **The live demo is the deliverable;
the code is the proof.**

## Domain

Pick something with real authorisation complexity, not a CRUD list. Recommended: a compliance
evidence tracker — organisations, controls, evidence artefacts, reviewers, approval workflow,
and an immutable audit log. It naturally justifies RBAC, tenancy and auditing without inventing them.

## Functional requirements

1. **Tenancy** — schema-per-tenant on Postgres, resolved from the OIDC token claim, applied via a
   request-scoped routing `DataSource`. The isolation must be enforced at the data-access layer,
   not by remembering to add `WHERE tenant_id = ?`.
   **Required test:** authenticate as tenant A, request tenant B's record by its exact primary key,
   assert 404 (not 403 — a 403 confirms the record exists and is an information leak).
2. **AuthN/AuthZ** — Keycloak via OIDC. Roles: `OWNER`, `REVIEWER`, `CONTRIBUTOR`, `READ_ONLY`.
   Authorisation is enforced per record, not per endpoint. Method-level security with tests
   covering every role/operation pair — a matrix, not spot checks.
3. **Audit log** — every mutation writes an append-only entry: actor, tenant, entity, before/after,
   timestamp, correlation id. The table must be insert-only, enforced by a database grant or
   trigger, not by convention. Exposed as a filterable UI view.
4. **Tenant onboarding** — a self-service signup that provisions a schema, runs migrations and
   seeds defaults, idempotently and transactionally. Partial provisioning must be impossible or
   automatically reconciled.
5. **Frontend** — React 19 + TypeScript, typed API client generated from the OpenAPI spec (never
   hand-written), optimistic updates with rollback, real loading/empty/error states for every view.
   Keyboard accessible, WCAG AA contrast.
6. **Billing** — Stripe test mode, subscription tiers gating a feature. Webhook handling must be
   idempotent and signature-verified; an out-of-order webhook must not corrupt state.

## Non-functional requirements

- Deployed and publicly reachable. Seeded demo tenants with credentials printed in the README.
- `docker compose up` gives a complete local environment including Keycloak with a realm imported
  from a committed file — no manual clicking through an admin console.
- Backend coverage ≥ 80%. Frontend: component tests plus one Playwright end-to-end journey
  covering signup → invite → submit → approve, running in CI.
- p95 API latency < 150ms on the seeded dataset, measured and stated.
- Lighthouse ≥ 90 across all four categories, screenshot in the README.

## Explicitly out of scope

Mobile apps, i18n, SSO beyond OIDC, horizontal autoscaling. State it.

## Presentation requirement

The README opens with a 20-second GIF of the primary workflow, then the live URL and demo
credentials, then the architecture diagram. Nobody scrolls. Everything that sells is above the fold.
