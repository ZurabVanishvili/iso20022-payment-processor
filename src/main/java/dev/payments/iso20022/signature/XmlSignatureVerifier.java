package dev.payments.iso20022.signature;

import dev.payments.iso20022.api.ProblemType;
import java.security.Key;
import java.security.PublicKey;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import javax.xml.crypto.AlgorithmMethod;
import javax.xml.crypto.KeySelector;
import javax.xml.crypto.KeySelectorException;
import javax.xml.crypto.KeySelectorResult;
import javax.xml.crypto.MarshalException;
import javax.xml.crypto.XMLCryptoContext;
import javax.xml.crypto.XMLStructure;
import javax.xml.crypto.dsig.Reference;
import javax.xml.crypto.dsig.XMLSignature;
import javax.xml.crypto.dsig.XMLSignatureException;
import javax.xml.crypto.dsig.XMLSignatureFactory;
import javax.xml.crypto.dsig.dom.DOMValidateContext;
import javax.xml.crypto.dsig.keyinfo.KeyInfo;
import javax.xml.crypto.dsig.keyinfo.X509Data;
import org.springframework.stereotype.Component;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/**
 * Verifies the enveloped XMLDSig at
 * {@code Document/CstmrCdtTrfInitn/SplmtryData/Envlp/ds:Signature}.
 *
 * <p>Answers one question only: were these bytes signed by the key matching the certificate in
 * {@code KeyInfo}? Whether that certificate is trusted is a separate check (ADR 0004).
 *
 * <p>The signature is located by <strong>exact path</strong>, never by searching the tree. Searching
 * is what makes signature wrapping possible: an attacker relocates a validly-signed fragment so the
 * verifier and the business logic read different subtrees.
 */
@Component
public final class XmlSignatureVerifier {

    static final String XMLDSIG_NS = XMLSignature.XMLNS;
    static final String PAIN_001_NS = "urn:iso:std:iso:20022:tech:xsd:pain.001.001.09";

    private static final String SECURE_VALIDATION = "org.jcp.xml.dsig.secureValidation";

    private final XMLSignatureFactory signatureFactory = XMLSignatureFactory.getInstance("DOM");

    /**
     * @return the {@code KeyInfo} chain in sender order. Matching is established here; trust is not.
     */
    public List<X509Certificate> verify(Document dom) {
        Element signatureElement = locateSignature(dom);

        var keySelector = new ChainCapturingKeySelector();
        var context = new DOMValidateContext(keySelector, signatureElement);
        // Explicit, so the guarantee survives a change to jdk.xml.dsig.secureValidationPolicy.
        context.setProperty(SECURE_VALIDATION, Boolean.TRUE);

        XMLSignature signature;
        try {
            signature = signatureFactory.unmarshalXMLSignature(context);
        } catch (MarshalException e) {
            throw new SignatureRejectedException(
                    ProblemType.SIGNATURE_INVALID, "Signature element could not be read", e);
        }

        requireSingleWholeDocumentReference(signature);

        boolean valid;
        try {
            valid = signature.validate(context);
        } catch (XMLSignatureException e) {
            throw new SignatureRejectedException(ProblemType.SIGNATURE_INVALID, "Signature did not validate", e);
        }

        if (!valid) {
            throw new SignatureRejectedException(
                    ProblemType.SIGNATURE_INVALID, "Signature did not validate against the document");
        }
        if (keySelector.chain.isEmpty()) {
            throw new SignatureRejectedException(
                    ProblemType.SIGNATURE_INVALID, "Signature carries no X509 certificate");
        }

        return List.copyOf(keySelector.chain);
    }

    /**
     * Finds the one signature at the one place it is allowed to be.
     *
     * <p>Counted across the <em>whole</em> document, not just the expected path: a second signature
     * elsewhere is rejected rather than having one of them silently chosen.
     */
    private Element locateSignature(Document dom) {
        NodeList allSignatures = dom.getElementsByTagNameNS(XMLDSIG_NS, "Signature");

        if (allSignatures.getLength() == 0) {
            throw new SignatureRejectedException(ProblemType.SIGNATURE_MISSING, "Document carries no ds:Signature");
        }
        if (allSignatures.getLength() > 1) {
            throw new SignatureRejectedException(
                    ProblemType.SIGNATURE_INVALID,
                    "Document carries %d ds:Signature elements; exactly one is permitted"
                            .formatted(allSignatures.getLength()));
        }

        Element signature = (Element) allSignatures.item(0);
        if (!isAtTheExpectedPath(signature)) {
            // Missing, not invalid: reporting it as invalid would imply we tried to verify it.
            throw new SignatureRejectedException(
                    ProblemType.SIGNATURE_MISSING,
                    "ds:Signature is not at Document/CstmrCdtTrfInitn/SplmtryData/Envlp");
        }
        return signature;
    }

    private static boolean isAtTheExpectedPath(Element signature) {
        Node envelope = signature.getParentNode();
        if (!isElement(envelope, PAIN_001_NS, "Envlp")) {
            return false;
        }
        Node supplementaryData = envelope.getParentNode();
        if (!isElement(supplementaryData, PAIN_001_NS, "SplmtryData")) {
            return false;
        }
        Node initiation = supplementaryData.getParentNode();
        if (!isElement(initiation, PAIN_001_NS, "CstmrCdtTrfInitn")) {
            return false;
        }
        return isElement(initiation.getParentNode(), PAIN_001_NS, "Document");
    }

    private static boolean isElement(Node node, String namespace, String localName) {
        return node != null
                && node.getNodeType() == Node.ELEMENT_NODE
                && namespace.equals(node.getNamespaceURI())
                && localName.equals(node.getLocalName());
    }

    /**
     * Rejects anything but a single {@code URI=""} reference, before validation runs. A fragment-id
     * reference would let a signature cover a chosen subtree while the rest went unsigned - the
     * document would verify and still not mean what it appears to.
     */
    private static void requireSingleWholeDocumentReference(XMLSignature signature) {
        List<Reference> references = signature.getSignedInfo().getReferences().stream()
                .map(Reference.class::cast)
                .toList();

        if (references.size() != 1) {
            throw new SignatureRejectedException(
                    ProblemType.SIGNATURE_INVALID,
                    "Signature must contain exactly one reference, found %d".formatted(references.size()));
        }
        String uri = references.getFirst().getURI();
        if (uri == null || !uri.isEmpty()) {
            throw new SignatureRejectedException(
                    ProblemType.SIGNATURE_INVALID, "Signature reference must cover the whole document (URI=\"\")");
        }
    }

    /**
     * Uses the key the sender supplied and remembers the chain that came with it. Trusting
     * {@code KeyInfo} for the <em>key</em> is correct only because the next step decides whether that
     * certificate chains to a configured anchor; without it, anyone with a keypair authenticates.
     */
    private static final class ChainCapturingKeySelector extends KeySelector {

        private final List<X509Certificate> chain = new ArrayList<>();

        @Override
        public KeySelectorResult select(
                KeyInfo keyInfo, Purpose purpose, AlgorithmMethod method, XMLCryptoContext context)
                throws KeySelectorException {
            if (keyInfo == null) {
                throw new KeySelectorException("Signature carries no KeyInfo");
            }

            for (XMLStructure structure : keyInfo.getContent()) {
                if (structure instanceof X509Data x509Data) {
                    x509Data.getContent().stream()
                            .filter(X509Certificate.class::isInstance)
                            .map(X509Certificate.class::cast)
                            .forEach(chain::add);
                }
            }

            if (chain.isEmpty()) {
                throw new KeySelectorException("KeyInfo carries no X509 certificate");
            }

            PublicKey publicKey = chain.getFirst().getPublicKey();
            if (!algorithmMatches(method, publicKey)) {
                throw new KeySelectorException("Signature algorithm does not match the certificate's key");
            }
            return () -> publicKey;
        }

        private static boolean algorithmMatches(AlgorithmMethod method, Key key) {
            String algorithm = method.getAlgorithm();
            String keyAlgorithm = key.getAlgorithm();
            return (algorithm.contains("rsa") && "RSA".equals(keyAlgorithm))
                    || (algorithm.contains("dsa") && "DSA".equals(keyAlgorithm))
                    || (algorithm.contains("ecdsa") && "EC".equals(keyAlgorithm));
        }
    }
}
