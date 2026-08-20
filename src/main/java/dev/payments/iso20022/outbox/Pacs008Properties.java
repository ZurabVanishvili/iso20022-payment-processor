package dev.payments.iso20022.outbox;

import dev.payments.iso20022.generated.pacs008.ChargeBearerType1Code;
import dev.payments.iso20022.generated.pacs008.SettlementMethod1Code;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The bank-side values a {@code pain.001} cannot supply. Configuration with a stated rationale
 * (ADR 0007), never literals buried in a mapper - a settlement method nobody chose is how money
 * moves the wrong way.
 *
 * @param instructingAgentBic this service, as the debtor's agent. No default: there is no defensible
 *     guess, so startup fails rather than emitting events attributed to nobody.
 * @param settlementMethod {@code CLRG} is the only member of {INDA, INGA, COVE, CLRG} that does not
 *     imply an account relationship this service knows nothing about.
 * @param defaultChargeBearer used only when the {@code pain.001} supplies no {@code ChrgBr} at either
 *     level
 */
@ConfigurationProperties(prefix = "iso20022.pacs008")
public record Pacs008Properties(
        String instructingAgentBic, SettlementMethod1Code settlementMethod, ChargeBearerType1Code defaultChargeBearer) {

    public Pacs008Properties {
        if (instructingAgentBic == null || instructingAgentBic.isBlank()) {
            throw new IllegalArgumentException(
                    "iso20022.pacs008.instructing-agent-bic must be set. This service signs pacs.008 events as the"
                            + " debtor's agent and there is no defensible default for its own identifier.");
        }
        if (settlementMethod == null) {
            throw new IllegalArgumentException("iso20022.pacs008.settlement-method must be set");
        }
        if (defaultChargeBearer == null) {
            throw new IllegalArgumentException("iso20022.pacs008.default-charge-bearer must be set");
        }
    }
}
