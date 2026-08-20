package dev.payments.iso20022.support;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.TransformerFactory;
import org.springframework.core.io.ClassPathResource;
import org.w3c.dom.Document;

/** Test-side XML helpers. Hardened the same way production is, so fixtures cannot be a soft spot. */
public final class TestXml {

    private TestXml() {}

    public static byte[] fixture(String resource) {
        try (InputStream in = new ClassPathResource(resource).getInputStream()) {
            return in.readAllBytes();
        } catch (java.io.IOException e) {
            throw new IllegalStateException("Missing test resource " + resource, e);
        }
    }

    /**
     * Returns the canonical fixture with a distinct MsgId.
     *
     * <p>Kafka retains records for the life of the container, and tests drain from the beginning, so
     * two tests posting the same MsgId see each other's events. Test isolation therefore has to come
     * from the key, not from cleaning the database.
     */
    public static byte[] fixtureWithMsgId(String msgId) {
        return new String(
                        fixture("fixtures/pain001/valid-two-payment-info.xml"), java.nio.charset.StandardCharsets.UTF_8)
                .replace("<MsgId>MSG-20260819-0001</MsgId>", "<MsgId>" + msgId + "</MsgId>")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    public static Document parse(byte[] xml) {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setNamespaceAware(true);
            return factory.newDocumentBuilder().parse(new ByteArrayInputStream(xml));
        } catch (Exception e) {
            throw new IllegalStateException("Could not parse test XML", e);
        }
    }

    static TransformerFactory hardenedTransformerFactory() {
        TransformerFactory factory = TransformerFactory.newInstance();
        try {
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_STYLESHEET, "");
        } catch (Exception e) {
            throw new IllegalStateException("Could not harden the transformer factory", e);
        }
        return factory;
    }
}
