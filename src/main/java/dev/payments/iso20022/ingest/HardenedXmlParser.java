package dev.payments.iso20022.ingest;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Map;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.springframework.stereotype.Component;
import org.w3c.dom.Document;
import org.xml.sax.ErrorHandler;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;

/**
 * The one place untrusted XML becomes a document tree.
 *
 * <p>One parse per request; validation, signature verification and JAXB binding all run against the
 * resulting tree (ADR 0005). Parsing three times would triple the hardening surface and open a
 * time-of-check/time-of-use gap where the tree that was verified is not the tree that was bound -
 * the gap XML signature wrapping attacks exploit.
 *
 * <p>Every JAXP factory resolves DTDs and external entities unless told not to, and each is
 * configured differently, so that configuration is concentrated here.
 */
@Component
public final class HardenedXmlParser {

    /**
     * Boolean features, applied in order. Held as data rather than a run of setter calls so
     * {@code HardenedXmlParserTest} can assert the exact same list is in effect - a test that
     * re-lists the settings it is checking proves nothing.
     */
    static final Map<String, Boolean> SECURITY_FEATURES = Map.of(
            XMLConstants.FEATURE_SECURE_PROCESSING,
            true,
            // The load-bearing one. With no DTD there is no entity declaration, so billion-laughs
            // is unreachable rather than merely bounded. No legitimate pain.001 carries a DTD.
            "http://apache.org/xml/features/disallow-doctype-decl",
            true,
            "http://xml.org/sax/features/external-general-entities",
            false,
            "http://xml.org/sax/features/external-parameter-entities",
            false,
            "http://apache.org/xml/features/nonvalidating/load-external-dtd",
            false);

    /** Attributes that must resolve to "no protocol is permitted". */
    static final Map<String, String> SECURITY_ATTRIBUTES =
            Map.of(XMLConstants.ACCESS_EXTERNAL_DTD, "", XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");

    private final DocumentBuilderFactory factory;
    private final long maxPayloadBytes;

    public HardenedXmlParser(IngestProperties properties) {
        this.maxPayloadBytes = properties.maxPayloadSize().toBytes();
        this.factory = hardenedFactory();
    }

    private static DocumentBuilderFactory hardenedFactory() {
        DocumentBuilderFactory created = DocumentBuilderFactory.newInstance();
        try {
            for (var feature : SECURITY_FEATURES.entrySet()) {
                created.setFeature(feature.getKey(), feature.getValue());
            }
        } catch (ParserConfigurationException e) {
            // A parser that cannot be hardened must not be used. Failing at construction means
            // this surfaces at startup, not on the first hostile request.
            throw new IllegalStateException("XML parser does not support a required security feature", e);
        }
        for (var attribute : SECURITY_ATTRIBUTES.entrySet()) {
            created.setAttribute(attribute.getKey(), attribute.getValue());
        }
        created.setXIncludeAware(false);
        created.setExpandEntityReferences(false);
        created.setNamespaceAware(true);
        return created;
    }

    /**
     * Parses untrusted bytes into a namespace-aware DOM.
     *
     * @throws MalformedXmlException on any syntax error, any construct the hardening forbids, or a
     *     body over the configured cap
     */
    public Document parse(byte[] xml) {
        if (xml == null || xml.length == 0) {
            throw new MalformedXmlException("Request body is empty");
        }
        if (xml.length > maxPayloadBytes) {
            // Checked before the parse, not after: a DOM is roughly 5-10x the source size, so
            // parsing first is the out-of-memory condition this guard exists to prevent.
            throw new MalformedXmlException(
                    "Request body of %d bytes exceeds the %d byte limit".formatted(xml.length, maxPayloadBytes));
        }

        DocumentBuilder builder = newBuilder();
        try {
            return builder.parse(new InputSource(new ByteArrayInputStream(xml)));
        } catch (SAXException | IOException e) {
            throw new MalformedXmlException("Request body is not well-formed XML", e);
        }
    }

    private DocumentBuilder newBuilder() {
        DocumentBuilder builder;
        // DocumentBuilderFactory makes no thread-safety guarantee. A ThreadLocal would be worse:
        // virtual threads are short-lived, so each request would allocate a builder anyway.
        synchronized (factory) {
            try {
                builder = factory.newDocumentBuilder();
            } catch (ParserConfigurationException e) {
                throw new IllegalStateException("Hardened XML parser could not be created", e);
            }
        }
        // Without this, DocumentBuilder writes errors to stderr and carries on returning a
        // partially-built tree. Recoverable errors must be fatal for untrusted input.
        builder.setErrorHandler(ThrowingErrorHandler.INSTANCE);
        // Belt and braces: if some future JAXP implementation ignores a feature above, nothing
        // external is fetched anyway.
        builder.setEntityResolver((publicId, systemId) -> {
            throw new SAXException("External entity resolution is disabled: " + systemId);
        });
        return builder;
    }

    private static final class ThrowingErrorHandler implements ErrorHandler {

        private static final ErrorHandler INSTANCE = new ThrowingErrorHandler();

        @Override
        public void warning(SAXParseException exception) throws SAXException {
            throw exception;
        }

        @Override
        public void error(SAXParseException exception) throws SAXException {
            throw exception;
        }

        @Override
        public void fatalError(SAXParseException exception) throws SAXException {
            throw exception;
        }
    }
}
