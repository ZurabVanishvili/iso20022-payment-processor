package dev.payments.iso20022.support;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import javax.xml.crypto.dsig.CanonicalizationMethod;
import javax.xml.crypto.dsig.DigestMethod;
import javax.xml.crypto.dsig.Reference;
import javax.xml.crypto.dsig.SignedInfo;
import javax.xml.crypto.dsig.Transform;
import javax.xml.crypto.dsig.XMLSignature;
import javax.xml.crypto.dsig.XMLSignatureFactory;
import javax.xml.crypto.dsig.dom.DOMSignContext;
import javax.xml.crypto.dsig.keyinfo.KeyInfo;
import javax.xml.crypto.dsig.keyinfo.KeyInfoFactory;
import javax.xml.crypto.dsig.keyinfo.X509Data;
import javax.xml.crypto.dsig.spec.C14NMethodParameterSpec;
import javax.xml.crypto.dsig.spec.TransformParameterSpec;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import org.springframework.core.io.ClassPathResource;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/**
 * Signs pain.001 fixtures with the TEST-ONLY keys, exactly as ADR 0006 specifies: an enveloped
 * {@code ds:Signature} at {@code Document/CstmrCdtTrfInitn/SplmtryData/Envlp}, {@code URI=""},
 * exclusive canonicalisation, {@code rsa-sha256}.
 *
 * <p>Fixtures are signed at test time rather than committed pre-signed. A committed signed document
 * is broken by any whitespace change to the file, and the failure looks exactly like a verifier bug.
 */
public final class Pain001Signer {

    public static final String XMLDSIG_NS = "http://www.w3.org/2000/09/xmldsig#";
    public static final String PAIN_001_NS = "urn:iso:std:iso:20022:tech:xsd:pain.001.001.09";
    public static final String RSA_SHA256 = "http://www.w3.org/2001/04/xmldsig-more#rsa-sha256";

    private static final String KEYSTORE_PASSWORD = "test-only-password";

    private Pain001Signer() {}

    /** Signs with the valid, trusted key. */
    public static byte[] sign(byte[] pain001) {
        return sign(pain001, "pki/signer.p12", "signer");
    }

    /**
     * Loaded key material, cached per keystore-and-alias.
     *
     * <p>Not a micro-optimisation. PKCS12 key extraction runs PBE key derivation, which is
     * deliberately slow, and reloading it per signature made this the dominant cost in the load
     * test: pre-signing 21,000 documents took 6.5 minutes, about 18 ms each, almost all of it
     * unlocking the same keystore over and over.
     */
    private static final Map<String, SigningKey> KEY_CACHE = new ConcurrentHashMap<>();

    private record SigningKey(PrivateKey privateKey, List<X509Certificate> chain) {}

    public static byte[] sign(byte[] pain001, String keystoreResource, String alias) {
        try {
            SigningKey key = KEY_CACHE.computeIfAbsent(keystoreResource + "/" + alias, ignored -> {
                try {
                    KeyStore keyStore = loadKeyStore(keystoreResource);
                    return new SigningKey(
                            (PrivateKey) keyStore.getKey(alias, KEYSTORE_PASSWORD.toCharArray()),
                            chainOf(keyStore, alias));
                } catch (Exception e) {
                    throw new IllegalStateException("Could not load signing key " + keystoreResource, e);
                }
            });
            PrivateKey privateKey = key.privateKey();
            List<X509Certificate> chain = key.chain();

            Document document = TestXml.parse(pain001);
            Element envelope = ensureSupplementaryDataEnvelope(document);

            XMLSignatureFactory factory = XMLSignatureFactory.getInstance("DOM");

            // URI="" - the reference covers the whole Document. The enveloped transform then
            // removes the ds:Signature itself from the digest input, which is what makes an
            // in-document signature possible at all.
            Reference reference = factory.newReference(
                    "",
                    factory.newDigestMethod(DigestMethod.SHA256, null),
                    List.of(
                            factory.newTransform(Transform.ENVELOPED, (TransformParameterSpec) null),
                            factory.newCanonicalizationMethod(
                                    CanonicalizationMethod.EXCLUSIVE, (C14NMethodParameterSpec) null)),
                    null,
                    null);

            SignedInfo signedInfo = factory.newSignedInfo(
                    factory.newCanonicalizationMethod(CanonicalizationMethod.EXCLUSIVE, (C14NMethodParameterSpec) null),
                    factory.newSignatureMethod(RSA_SHA256, null),
                    List.of(reference));

            KeyInfoFactory keyInfoFactory = factory.getKeyInfoFactory();
            X509Data x509Data = keyInfoFactory.newX509Data(new ArrayList<>(chain));
            KeyInfo keyInfo = keyInfoFactory.newKeyInfo(List.of(x509Data));

            XMLSignature signature = factory.newXMLSignature(signedInfo, keyInfo);
            signature.sign(new DOMSignContext(privateKey, envelope));

            return serialise(document);
        } catch (Exception e) {
            throw new IllegalStateException("Could not sign the fixture", e);
        }
    }

    /**
     * Adds {@code SplmtryData/Envlp} if absent and returns the envelope element.
     *
     * <p>The envelope is empty at signing time, which would not be schema-valid on its own -
     * {@code xs:any} is {@code minOccurs="1"}. That is fine and worth knowing before it looks like a
     * bug: the digest input is never schema-validated, and once the signature is inserted the
     * envelope has its one child and the finished document is valid.
     */
    private static Element ensureSupplementaryDataEnvelope(Document document) {
        NodeList envelopes = document.getElementsByTagNameNS(PAIN_001_NS, "Envlp");
        if (envelopes.getLength() > 0) {
            return (Element) envelopes.item(0);
        }

        Element initiation = (Element)
                document.getElementsByTagNameNS(PAIN_001_NS, "CstmrCdtTrfInitn").item(0);
        Element supplementaryData = document.createElementNS(PAIN_001_NS, "SplmtryData");
        Element envelope = document.createElementNS(PAIN_001_NS, "Envlp");
        supplementaryData.appendChild(envelope);
        // SplmtryData is last in the CustomerCreditTransferInitiationV09 sequence.
        initiation.appendChild(supplementaryData);
        return envelope;
    }

    /** Serialises without adding whitespace. Any node the serialiser invents was not signed. */
    static byte[] serialise(Document document) {
        try {
            TransformerFactory factory = TestXml.hardenedTransformerFactory();
            var transformer = factory.newTransformer();
            transformer.setOutputProperty(OutputKeys.INDENT, "no");
            transformer.setOutputProperty(OutputKeys.ENCODING, StandardCharsets.UTF_8.name());

            var out = new ByteArrayOutputStream();
            transformer.transform(new DOMSource(document), new StreamResult(out));
            return out.toByteArray();
        } catch (Exception e) {
            throw new IllegalStateException("Could not serialise the signed document", e);
        }
    }

    /** Changes one element's text after signing, so the digest no longer matches. */
    public static byte[] tamperWith(byte[] signedPain001, String localName, String replacement) {
        Document document = TestXml.parse(signedPain001);
        Node target = document.getElementsByTagNameNS(PAIN_001_NS, localName).item(0);
        if (target == null) {
            throw new IllegalArgumentException("No element named " + localName + " to tamper with");
        }
        target.setTextContent(replacement);
        return serialise(document);
    }

    private static KeyStore loadKeyStore(String resource) throws Exception {
        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        try (InputStream in = new ClassPathResource(resource).getInputStream()) {
            keyStore.load(in, KEYSTORE_PASSWORD.toCharArray());
        }
        return keyStore;
    }

    private static List<X509Certificate> chainOf(KeyStore keyStore, String alias) throws Exception {
        var chain = keyStore.getCertificateChain(alias);
        if (chain != null && chain.length > 0) {
            return java.util.Arrays.stream(chain)
                    .map(X509Certificate.class::cast)
                    .toList();
        }
        return List.of((X509Certificate) keyStore.getCertificate(alias));
    }
}
