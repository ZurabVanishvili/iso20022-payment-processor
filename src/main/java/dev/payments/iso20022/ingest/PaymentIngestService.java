package dev.payments.iso20022.ingest;

import dev.payments.iso20022.generated.pain001.Document;
import dev.payments.iso20022.outbox.Pacs008Mapper;
import dev.payments.iso20022.signature.CertificateTrustValidator;
import dev.payments.iso20022.signature.XmlSignatureVerifier;
import jakarta.xml.bind.JAXBContext;
import jakarta.xml.bind.JAXBException;
import jakarta.xml.bind.Unmarshaller;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.cert.X509Certificate;
import java.util.List;
import org.springframework.stereotype.Service;

/**
 * The ingest pipeline.
 *
 * <p>Order is fixed and each step consumes the output of the last, so a document reaches the
 * expensive checks only after the cheap ones have passed:
 *
 * <ol>
 *   <li>digest the raw bytes - <em>before</em> parsing, so the idempotency key is a property of what
 *       the client sent rather than of our parser (ADR 0002);
 *   <li>one hardened parse into a DOM (ADR 0005);
 *   <li>schema validation of that DOM;
 *   <li>signature verification of that same DOM (T005/T006);
 *   <li>binding of that same DOM.
 * </ol>
 *
 * <p>Steps 3-5 operate on one object. There is no re-parse, and therefore no window in which the
 * tree that was validated differs from the tree that was bound.
 */
@Service
public final class PaymentIngestService {

    private final HardenedXmlParser parser;
    private final Pain001Validator validator;
    private final XmlSignatureVerifier signatureVerifier;
    private final CertificateTrustValidator trustValidator;
    private final InstructionRecorder recorder;
    private final Pacs008Mapper mapper;
    private final JAXBContext jaxbContext;

    public PaymentIngestService(
            HardenedXmlParser parser,
            Pain001Validator validator,
            XmlSignatureVerifier signatureVerifier,
            CertificateTrustValidator trustValidator,
            InstructionRecorder recorder,
            Pacs008Mapper mapper) {
        this.mapper = mapper;
        this.parser = parser;
        this.validator = validator;
        this.signatureVerifier = signatureVerifier;
        this.trustValidator = trustValidator;
        this.recorder = recorder;
        try {
            this.jaxbContext = JAXBContext.newInstance(Document.class);
        } catch (JAXBException e) {
            throw new IllegalStateException("Could not build the pain.001.001.09 JAXB context", e);
        }
    }

    /**
     * Runs the whole pipeline and returns what the caller needs to answer the request.
     *
     * <p>The persistence step is delegated to {@link InstructionRecorder}, a separate bean, so the
     * {@code @Transactional} boundary is a real proxy call rather than a silent no-op.
     */
    public IngestOutcome ingest(byte[] rawPayload) {
        AcceptedInstruction accepted = validateAndVerify(rawPayload);
        InstructionRecorder.RecordOutcome outcome = recorder.record(accepted, rawPayload);
        return new IngestOutcome(accepted.msgId(), outcome == InstructionRecorder.RecordOutcome.REPLAYED);
    }

    /**
     * Everything that can reject the document without touching the database.
     *
     * <p><strong>Private on purpose.</strong> Made public it is a loaded gun: it runs the whole
     * security pipeline and returns without storing anything, so a caller reaching for "just
     * validate it" gets a document that was verified and then silently dropped. It also hands out
     * {@code AcceptedInstruction}, whose SpotBugs suppression rests on that record never escaping
     * the request.
     */
    private AcceptedInstruction validateAndVerify(byte[] rawPayload) {
        byte[] payloadSha256 = sha256(rawPayload);

        org.w3c.dom.Document dom = parser.parse(rawPayload);

        // Validate before verifying. Schema validation is the cheaper check and it establishes
        // structure, so an attacker cannot reach the cryptographic code with arbitrary shapes.
        validator.validate(dom);

        // The SAME tree that was just validated, and the same one bound below. No re-parse, so the
        // document that was verified cannot differ from the document that is acted upon.
        List<X509Certificate> signerChain = signatureVerifier.verify(dom);

        // Two checks, deliberately not one: matching a sender-supplied certificate is not trusting
        // it. ADR 0004.
        trustValidator.requireTrusted(signerChain);

        Document instruction = bind(dom);
        String msgId = instruction.getCstmrCdtTrfInitn().getGrpHdr().getMsgId();

        // Before the transaction, and carried forward rather than recomputed: an unmappable
        // instruction is refused while the client is still listening (422, ADR 0007) instead of
        // dead-lettering days later, and the mappability check cannot drift from the mapping
        // because it is the mapping.
        List<Pacs008Mapper.MappedEvent> events = mapper.map(msgId, instruction.getCstmrCdtTrfInitn());

        return new AcceptedInstruction(msgId, payloadSha256, instruction, signerChain, events);
    }

    private Document bind(org.w3c.dom.Document dom) {
        try {
            // unmarshal(Node, Class): binds the tree that was just validated. Never a re-parse.
            // The generated root type has no @XmlRootElement, hence the declaredType form.
            Unmarshaller unmarshaller = jaxbContext.createUnmarshaller();
            return unmarshaller.unmarshal(dom, Document.class).getValue();
        } catch (JAXBException e) {
            // Unreachable for a schema-valid document, but a silent null here would be a defect
            // that only shows up as a NullPointerException three layers away.
            throw new MalformedXmlException("Schema-valid document could not be bound", e);
        }
    }

    private static byte[] sha256(byte[] payload) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(payload);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    /**
     * @param payloadSha256 digest of the raw request bytes, used to tell a replay from a collision
     */
    public record AcceptedInstruction(
            String msgId,
            byte[] payloadSha256,
            Document instruction,
            List<X509Certificate> signerChain,
            List<Pacs008Mapper.MappedEvent> events) {

        public AcceptedInstruction {
            payloadSha256 = payloadSha256.clone();
            signerChain = List.copyOf(signerChain);
            events = List.copyOf(events);
        }

        @Override
        public byte[] payloadSha256() {
            return payloadSha256.clone();
        }
    }

    /**
     * @param replayed identical bytes were already accepted under this msgId, so nothing was written
     */
    public record IngestOutcome(String msgId, boolean replayed) {}
}
