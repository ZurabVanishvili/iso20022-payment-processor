# 0003. Kafka over ActiveMQ Artemis for `pacs.008` emission

Status: Accepted
Date: 2026-08-19

## Context

The brief permits either Kafka or ActiveMQ Artemis and requires the choice to be justified against
the alternative. Both are credible in payments and both are in production at real banks, so this is
a genuine trade rather than a formality.

What the broker actually has to do here is narrow, because ADR 0001 already moved the hard part out
of it:

- accept a `pacs.008` document with a `msg_id` key and a few headers;
- retain it long enough for a downstream clearing consumer to read it;
- survive a single-node `docker compose` deployment and cold-start inside the 30 s budget;
- start reliably under Testcontainers in CI, on every developer's machine.

Delivery semantics are **not** a differentiator: the outbox already guarantees at-least-once and
already forces consumers to deduplicate on `(msg_id, pmt_inf_id)`. A broker with per-message
acknowledgement buys nothing that the outbox has not already paid for.

Two constraints shaped the decision. First, the relay is the only producer and it must be safe to
run N instances — so the broker must not be the component that reintroduces coordination. Second,
this is a portfolio repository, and a reviewer's ability to reason about the failure modes matters
as much as raw capability.

## Decision

**Apache Kafka 4.x in KRaft mode**, single broker in `docker compose`, topic
`payments.pacs008.v1`, record key `msg_id`.

Kafka 4.0 removed ZooKeeper entirely; KRaft is the only mode. That is what makes a single-container
broker with a sub-30-second cold start realistic, and it is a material change from the two-container
Kafka setups that most reference repositories still carry.

Producer configuration: `acks=all`, `enable.idempotence=true`, bounded `delivery.timeout.ms` set
strictly below the relay's transaction timeout, and retries left to the producer within that budget.
No Kafka transactions — the outbox is the transaction.

`msg_id` as the record key gives per-instruction partition affinity, so all `PmtInf` events for one
instruction land on one partition. This does **not** give ordering guarantees, because `SKIP LOCKED`
across relay instances can claim rows out of order (ADR 0001). The key is for consumer-side
partitioning and log compaction potential, not order.

## Consequences

### Positive

- **Retention and replay.** A downstream consumer that loses its state, or a new consumer added
  later, can re-read the log from an offset. With a queue, an event consumed once is gone; the only
  recovery is a re-drive from the source system. For payment events that must be auditable, a
  durable ordered log is the better substrate.
- **Consumer scaling without producer coordination.** Consumer groups let the clearing side scale
  independently, which keeps the boundary in this project honestly one-directional.
- **Single container.** KRaft removes ZooKeeper, so the compose stack is app + Postgres + Kafka +
  Jaeger and nothing else — which is exactly what the brief demands.
- `enable.idempotence=true` collapses producer-internal retries so a transient network blip does not
  become a duplicate on top of the duplicates the outbox already permits. It bounds the duplicate
  rate; it does not change the contract.
- Realistic. A payments engineer reading this repo expects Kafka on this boundary, because that is
  what the industry actually deployed for this exact use case.

### Negative / accepted cost

- **The broker is heavier than the problem requires.** Nothing in this project needs partitions,
  consumer groups, or a replicated log. A single-node Kafka is roughly 400 MB of RAM to move a few
  hundred small XML documents per second. This is over-provisioning for the demonstrated workload
  and is accepted for the reasons above.
- **No native dead-letter or redelivery.** Kafka has no per-message acknowledgement, no delivery
  counter, and no DLQ. Artemis has all three built in. This project does not care, because
  dead-lettering happens on the **producer** side in `payment_dead_letter` before the broker is ever
  reached — but the asymmetry would matter immediately if the consumer were in scope, and a reader
  should not conclude from this repo that Kafka gives you dead-lettering.
- **Single-broker means `acks=all` is `acks=1` in practice.** With replication factor 1 there is no
  second copy; losing the broker's volume loses unconsumed events. The outbox is the real durability
  story and the broker is explicitly not the system of record. Stated so no one mistakes the compose
  file for a production topology.
- Testcontainers startup cost. The Kafka container adds seconds to every integration test class
  that needs it, so the relay tests must share one container per suite rather than one per class.
- Kafka's operational surface — partition rebalancing, consumer lag, log retention tuning — is real
  and is not exercised or demonstrated here.

## Rejected alternatives

| Alternative | Why rejected |
|---|---|
| **Apache ActiveMQ Artemis (JMS/AMQP)** | The strongest alternative, and better than Kafka on several axes that matter in payments: native dead-letter queues, delivery-count-based redelivery, per-message acknowledgement, message expiry, and a smaller and faster container. Rejected because its central advantage — broker-managed redelivery and DLQ — is redundant here: ADR 0001 puts retry, backoff, attempt counting and dead-lettering in the database, where they are queryable with SQL at 3am rather than hidden in broker state. Having paid for that, the remaining discriminator is retention and replay, where Kafka is decisively better. Artemis would be the right answer for a project whose consumers are in scope and whose poison handling should live in the broker. |
| **RabbitMQ** | Same shape of trade as Artemis (queue semantics, native DLX, lightweight) with the same redundancy against the outbox, plus a smaller Java-ecosystem footprint. No advantage over Artemis for this decision, so it does not survive a comparison Artemis already loses. |
| **PostgreSQL `LISTEN`/`NOTIFY` as the transport, no broker** | Tempting: the outbox is already in Postgres, so the whole broker container could disappear and the cold-start budget would be trivially met. Rejected because `NOTIFY` payloads are capped at 8000 bytes (too small for a `pacs.008` document), notifications are not durable — a consumer that is disconnected when the notify fires never learns of it — and it would make the "downstream unavailable" failure mode untestable, since there would be no downstream to make unavailable. It also collapses a real trust and process boundary into the database, which is the opposite of what this project is demonstrating. |
| **No broker: a synchronous HTTP call to the clearing side from the relay** | Would make the relay's held-transaction problem (ADR 0001) far worse, couples ingest availability to a third party's uptime through the retry queue, and removes the asynchronous boundary that the whole outbox exists to protect. |
| **Kafka with transactions (`transactional.id`, read-committed consumers)** | Would let the relay publish and mark-sent atomically *if* the marking also happened in Kafka. It does not — the mark lives in Postgres — so a Kafka transaction spans neither resource pair usefully and reintroduces the 2PC problem ADR 0001 rejected, at the cost of transaction-coordinator state and higher latency. Idempotent production without transactions is the correct subset. |

## References

- Apache Kafka 4.0.0 release announcement (ZooKeeper removed, KRaft only) — https://kafka.apache.org/blog/2025/03/18/apache-kafka-4.0.0-release-announcement/
- Confluent, "Apache Kafka 4.0 Release: Default KRaft, Queues, Faster Rebalances" — https://www.confluent.io/blog/latest-apache-kafka-release/
- Testcontainers Kafka module; `org.testcontainers.containers.KafkaContainer` is deprecated in favour of `org.testcontainers.kafka.KafkaContainer` (apache/kafka images) and `org.testcontainers.kafka.ConfluentKafkaContainer` (confluentinc/cp-kafka) — https://java.testcontainers.org/modules/kafka/
- ADR 0001 — transactional outbox, which removes delivery semantics from this decision
