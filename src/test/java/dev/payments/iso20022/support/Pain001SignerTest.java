package dev.payments.iso20022.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.security.KeyStore;
import java.security.cert.X509Certificate;
import javax.xml.crypto.dsig.XMLSignature;
import javax.xml.crypto.dsig.XMLSignatureFactory;
import javax.xml.crypto.dsig.dom.DOMValidateContext;
import javax.xml.crypto.dsig.keyinfo.X509Data;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/**
 * The signer signs its own output and checks it.
 *
 * <p>Without this, a broken signer produces a green T004 - which does not verify signatures - and
 * then fails T005 on the <em>valid</em> fixture, where every instinct says to debug the verifier.
 * This localises the fault to whichever half actually has it.
 */
class Pain001SignerTest {

    private final byte[] unsigned = TestXml.fixture("fixtures/pain001/valid-two-payment-info.xml");

    @Test
    void signsIntoSupplementaryDataEnvelopeWithTheAlgorithmsAdr0006Specifies() {
        var document = TestXml.parse(Pain001Signer.sign(unsigned));

        NodeList signatures = document.getElementsByTagNameNS(Pain001Signer.XMLDSIG_NS, "Signature");
        assertThat(signatures.getLength()).isEqualTo(1);

        Element signature = (Element) signatures.item(0);
        assertThat(signature.getParentNode().getLocalName())
                .as("the signature must sit inside SplmtryData/Envlp, nowhere else")
                .isEqualTo("Envlp");

        Element reference = (Element) document.getElementsByTagNameNS(Pain001Signer.XMLDSIG_NS, "Reference")
                .item(0);
        assertThat(reference.getAttribute("URI"))
                .as("URI=\"\" means the reference covers the whole Document")
                .isEmpty();

        Element signatureMethod = (Element) document.getElementsByTagNameNS(Pain001Signer.XMLDSIG_NS, "SignatureMethod")
                .item(0);
        assertThat(signatureMethod.getAttribute("Algorithm")).isEqualTo(Pain001Signer.RSA_SHA256);

        Element canonicalization =
                (Element) document.getElementsByTagNameNS(Pain001Signer.XMLDSIG_NS, "CanonicalizationMethod")
                        .item(0);
        assertThat(canonicalization.getAttribute("Algorithm")).isEqualTo("http://www.w3.org/2001/10/xml-exc-c14n#");
    }

    @Test
    void producesASignatureThatActuallyValidates() throws Exception {
        byte[] signed = Pain001Signer.sign(unsigned);

        assertThat(validate(signed))
                .as("if this fails, the signer is wrong - do not go looking at the verifier")
                .isTrue();
    }

    @Test
    void tamperingAfterSigningBreaksTheSignature() throws Exception {
        byte[] signed = Pain001Signer.sign(unsigned);
        byte[] tampered = Pain001Signer.tamperWith(signed, "MsgId", "MSG-TAMPERED-0001");

        assertThat(validate(tampered))
                .as("this is the fixture T005 uses to prove signature-invalid; it must really be invalid")
                .isFalse();
    }

    @Test
    void embedsTheFullCertificateChainSoTrustCanBeEvaluated() throws Exception {
        var document = TestXml.parse(Pain001Signer.sign(unsigned));

        XMLSignatureFactory factory = XMLSignatureFactory.getInstance("DOM");
        Element signatureElement = (Element) document.getElementsByTagNameNS(Pain001Signer.XMLDSIG_NS, "Signature")
                .item(0);
        XMLSignature signature = factory.unmarshalXMLSignature(
                new DOMValidateContext(certificateOf("pki/signer.p12", "signer").getPublicKey(), signatureElement));

        X509Data x509Data = (X509Data) signature.getKeyInfo().getContent().getFirst();
        long certificates = x509Data.getContent().stream()
                .filter(X509Certificate.class::isInstance)
                .count();

        assertThat(certificates)
                .as("PKIX needs the chain, not just the end-entity certificate")
                .isGreaterThanOrEqualTo(2);
    }

    private static boolean validate(byte[] signedXml) throws Exception {
        var document = TestXml.parse(signedXml);
        Element signatureElement = (Element) document.getElementsByTagNameNS(Pain001Signer.XMLDSIG_NS, "Signature")
                .item(0);

        var context =
                new DOMValidateContext(certificateOf("pki/signer.p12", "signer").getPublicKey(), signatureElement);
        context.setProperty("org.jcp.xml.dsig.secureValidation", Boolean.TRUE);

        XMLSignature signature = XMLSignatureFactory.getInstance("DOM").unmarshalXMLSignature(context);
        return signature.validate(context);
    }

    private static X509Certificate certificateOf(String keystoreResource, String alias) throws Exception {
        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        try (var in = new ClassPathResource(keystoreResource).getInputStream()) {
            keyStore.load(in, "test-only-password".toCharArray());
        }
        var chain = keyStore.getCertificateChain(alias);
        return (X509Certificate) (chain != null && chain.length > 0 ? chain[0] : keyStore.getCertificate(alias));
    }
}
