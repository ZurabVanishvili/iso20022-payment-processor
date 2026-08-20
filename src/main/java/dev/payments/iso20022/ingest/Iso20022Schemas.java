package dev.payments.iso20022.ingest;

import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import javax.xml.XMLConstants;
import javax.xml.transform.stream.StreamSource;
import javax.xml.validation.Schema;
import javax.xml.validation.SchemaFactory;
import javax.xml.validation.Validator;
import javax.xml.validation.ValidatorHandler;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import org.xml.sax.SAXException;

/**
 * The compiled ISO 20022 schemas, built once at startup.
 *
 * <p>{@link Schema} is immutable and thread-safe; {@link Validator} is neither. The split is enforced
 * by the shape of this class rather than by a comment: there is no way to obtain the {@code Schema},
 * only a fresh {@code Validator}. Compiling one per request costs two orders of magnitude.
 */
@Component
public final class Iso20022Schemas {

    public static final String PAIN_001_001_09_NAMESPACE = "urn:iso:std:iso:20022:tech:xsd:pain.001.001.09";
    public static final String PACS_008_001_09_NAMESPACE = "urn:iso:std:iso:20022:tech:xsd:pacs.008.001.09";

    private static final String PAIN_RESOURCE = "xsd/pain.001.001.09.xsd";
    private static final String PACS_RESOURCE = "xsd/pacs.008.001.09.xsd";

    private final Schema pain00100109;
    private final Schema pacs00800109;
    private final List<SchemaProvenance> provenance;

    public Iso20022Schemas() {
        SchemaFactory schemaFactory = hardenedSchemaFactory();
        this.pain00100109 = compile(schemaFactory, PAIN_RESOURCE);
        this.pacs00800109 = compile(schemaFactory, PACS_RESOURCE);
        this.provenance = List.of(
                new SchemaProvenance("pain.001.001.09", PAIN_RESOURCE, sha256Of(PAIN_RESOURCE)),
                new SchemaProvenance("pacs.008.001.09", PACS_RESOURCE, sha256Of(PACS_RESOURCE)));
    }

    /** A fresh validator for {@code pain.001.001.09}. Never share one across threads. */
    public Validator newPain00100109Validator() {
        return hardened(pain00100109.newValidator());
    }

    /**
     * A fresh SAX-style validator handler for {@code pain.001.001.09}. Used by
     * {@link Pain001Validator} to obtain XPaths: a {@code Validator} driven from a {@code DOMSource}
     * reports line {@code -1} and no path, because a DOM has no source positions.
     */
    public ValidatorHandler newPain00100109ValidatorHandler() {
        ValidatorHandler handler = pain00100109.newValidatorHandler();
        try {
            handler.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            handler.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        } catch (SAXException e) {
            throw new IllegalStateException("ValidatorHandler does not support a required security setting", e);
        }
        return handler;
    }

    public Validator newPacs00800109Validator() {
        return hardened(pacs00800109.newValidator());
    }

    public List<SchemaProvenance> provenance() {
        return provenance;
    }

    private static SchemaFactory hardenedSchemaFactory() {
        SchemaFactory factory = SchemaFactory.newInstance(XMLConstants.W3C_XML_SCHEMA_NS_URI);
        try {
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        } catch (SAXException e) {
            throw new IllegalStateException("Schema factory does not support a required security setting", e);
        }
        return factory;
    }

    private static Validator hardened(Validator validator) {
        try {
            validator.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            validator.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        } catch (SAXException e) {
            throw new IllegalStateException("Validator does not support a required security setting", e);
        }
        return validator;
    }

    private static Schema compile(SchemaFactory factory, String resource) {
        try (InputStream in = new ClassPathResource(resource).getInputStream()) {
            return factory.newSchema(new StreamSource(in));
        } catch (SAXException | IOException e) {
            // Without a schema the service cannot do its job at all. Fail at startup rather than
            // returning 500s once traffic arrives.
            throw new IllegalStateException("Could not compile schema " + resource, e);
        }
    }

    private static String sha256Of(String resource) {
        try (InputStream in = new ClassPathResource(resource).getInputStream()) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(in.readAllBytes()));
        } catch (IOException | NoSuchAlgorithmException e) {
            throw new IllegalStateException("Could not digest schema " + resource, e);
        }
    }

    /**
     * Which schema build an instance is validating against. Exposed on {@code /actuator/info}
     * because that question gets asked during an incident, and reading it off a running instance
     * beats inferring it from a deployment tag. Digests are asserted by the build against
     * {@code src/main/resources/xsd/NOTICE.md}.
     */
    public record SchemaProvenance(String messageIdentifier, String resource, String sha256) {}
}
