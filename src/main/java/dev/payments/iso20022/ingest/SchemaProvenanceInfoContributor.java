package dev.payments.iso20022.ingest;

import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.boot.actuate.info.Info;
import org.springframework.boot.actuate.info.InfoContributor;
import org.springframework.stereotype.Component;

/**
 * Publishes the schema provenance under {@code iso20022.schemas} on {@code /actuator/info}. Without
 * it, "which ISO 20022 schema build is this instance enforcing" needs the jar to answer.
 */
@Component
public class SchemaProvenanceInfoContributor implements InfoContributor {

    private final Iso20022Schemas schemas;

    public SchemaProvenanceInfoContributor(Iso20022Schemas schemas) {
        this.schemas = schemas;
    }

    @Override
    public void contribute(Info.Builder builder) {
        Map<String, Object> byMessageIdentifier = new LinkedHashMap<>();
        for (var entry : schemas.provenance()) {
            byMessageIdentifier.put(
                    entry.messageIdentifier(), Map.of("resource", entry.resource(), "sha256", entry.sha256()));
        }
        builder.withDetail("iso20022", Map.of("schemas", byMessageIdentifier));
    }
}
