# Architecture decision records

Nine decisions, each one a place where a competent engineer could reasonably have chosen
otherwise. Every record states its Context, the Decision, the Consequences, and — the part that
makes an ADR worth reading — the **rejected alternatives and why they were rejected**.

Read them in this order if you are reading them all; ADR 0001 is the one the rest hang off.

| # | Decision | In one sentence |
|---|---|---|
| [0001](0001-transactional-outbox-for-publish-atomicity.md) | **Transactional outbox for publish atomicity** | The instruction row and its `pacs.008` events commit in one local transaction and nothing publishes inside it, so no code path expects a database commit and a broker publish to succeed or fail together — rejecting 2PC and the far more common after-commit listener. |
| [0002](0002-msgid-and-payload-digest-as-idempotency-key.md) | **`GrpHdr/MsgId` plus a payload digest as the idempotency key** | `MsgId` alone cannot tell "the client retried" from "the client reused a reference", so a SHA-256 of the raw request bytes is stored alongside it: equal digest replays with `202`, different digest is a loud `409`. |
| [0003](0003-kafka-over-activemq-artemis.md) | **Kafka over ActiveMQ Artemis** | Once the outbox has already paid for delivery semantics, the broker choice comes down to consumer replay, operational familiarity and a KRaft single-node cold start — not to delivery guarantees, which is where this comparison usually goes wrong. |
| [0004](0004-pkix-trust-anchors-from-a-mounted-pem-truststore.md) | **Trust anchored in a mounted PEM bundle, validated as two distinct checks** | "The signature matches the certificate in `KeyInfo`" and "that certificate is one we trust" are separate questions with separate HTTP problem types, because conflating them is the classic shipped XMLDSig bug; revocation checking is the largest accepted gap and is argued here. |
| [0005](0005-single-hardened-parse-for-validate-verify-bind.md) | **One hardened parse shared by validation, verification and binding** | Parsing untrusted bytes once instead of three times removes two hardening surfaces and closes the time-of-check/time-of-use gap that XML signature wrapping attacks exploit. |
| [0006](0006-signature-carried-in-supplementarydata-not-the-bah.md) | **The signature lives in `SplmtryData/Envlp`, not a Business Application Header** | `pain.001.001.09` has no `Sgntr` element and real interbank deployments wrap the document in a `head.001` envelope; this records why a bare document with the signature in supplementary data was chosen anyway, and what that costs in interoperability. |
| [0007](0007-synthesised-bank-side-fields-in-the-pacs008-mapping.md) | **Which `pacs.008` fields are synthesised, and what happens when they cannot be** | `pain.001` is customer-to-bank and `pacs.008` is bank-to-bank, so three fields become configuration and two `pain.001`-optional fields become mandatory here — with a `422` at the boundary rather than a dead letter days later. |
| [0008](0008-claim-transaction-held-across-the-kafka-publish.md) | **The relay holds its claim transaction across the Kafka publish** | The one place this design deliberately couples a database transaction to a network call, why the three bounds on it are enough in steady state, the measured first-poll case where they are **not** enough, and why this reference implementation documents that rather than refactoring around it. |
| [0009](0009-keeping-jpa-for-the-transaction-manager-with-no-entities.md) | **Keeping the JPA starter although there is no `@Entity`** | Hibernate is present to supply a transaction manager and a `ddl-auto=validate` tripwire that, with no entities, currently guards nothing — why that is stated rather than fixed cosmetically, and why swapping the transaction manager beneath every durability guarantee is the wrong way to reclaim about 60 ms per context. |

## A note on "the brief"

Several ADRs argue against a *brief* — "the brief mandates…", "the brief fixes the key…", "the brief
permits either Kafka or Artemis". That was a written requirements document used to scope this
exercise, and it is deliberately **not** published: it is scaffolding for the build, not part of the
system, and a reader should be able to judge these decisions on the arguments in them rather than on
an appeal to a document.

Where a decision was constrained rather than chosen, the ADR says so explicitly instead of claiming
credit for it. That is the only thing those references are doing.
