package dev.payments.iso20022.ingest;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v1/payments/instructions")
@Tag(name = "Payment instructions", description = "Ingest and query ISO 20022 pain.001 payment initiations")
public class PaymentInstructionController {

    private static final int READ_BUFFER_BYTES = 8192;

    private final PaymentIngestService ingestService;
    private final AdmissionControl admissionControl;
    private final long maxPayloadBytes;

    public PaymentInstructionController(
            PaymentIngestService ingestService, AdmissionControl admissionControl, IngestProperties properties) {
        this.ingestService = ingestService;
        this.admissionControl = admissionControl;
        this.maxPayloadBytes = properties.maxPayloadSize().toBytes();
    }

    @Operation(summary = "Submit a signed pain.001.001.09 payment initiation", description = """
                    The body is a bare pain.001.001.09 Document carrying an enveloped XMLDSig at
                    Document/CstmrCdtTrfInitn/SplmtryData/Envlp with ds:Reference URI="" (ADR 0006).

                    GrpHdr/MsgId is the idempotency key. Resubmitting identical bytes returns 202 with
                    the original Location; resubmitting different bytes under the same MsgId returns 409.
                    """)
    @ApiResponses({
        @ApiResponse(responseCode = "202", description = "Accepted, or an identical resubmission replayed"),
        @ApiResponse(responseCode = "400", description = "Not well-formed XML, or not valid against the schema"),
        @ApiResponse(responseCode = "401", description = "Signature invalid, or certificate untrusted or expired"),
        @ApiResponse(responseCode = "409", description = "MsgId already used for a different payload"),
        @ApiResponse(responseCode = "413", description = "Body exceeds the configured limit"),
        @ApiResponse(responseCode = "415", description = "Content-Type is not application/xml"),
        @ApiResponse(responseCode = "422", description = "Schema-valid but not mappable to pacs.008"),
        @ApiResponse(responseCode = "429", description = "Ingest capacity saturated"),
    })
    @PostMapping(
            consumes = {MediaType.APPLICATION_XML_VALUE, MediaType.TEXT_XML_VALUE},
            produces = MediaType.APPLICATION_PROBLEM_JSON_VALUE)
    public ResponseEntity<Void> submit(HttpServletRequest request) {
        try (var permit = admissionControl.acquire()) {
            byte[] rawPayload = readBounded(request);

            var outcome = ingestService.ingest(rawPayload);

            // 202 for both a first acceptance and an identical replay, with the same Location. A
            // client that retried after a timeout converges on the same answer, which is the whole
            // point of the idempotency key.
            return ResponseEntity.accepted()
                    .location(URI.create("/v1/payments/instructions/" + outcome.msgId()))
                    .build();
        }
    }

    /**
     * Reads the body without ever holding more than the cap.
     *
     * <p>{@code @RequestBody byte[]} would look equivalent and is not: Spring's converter buffers
     * the whole body into heap before any handler code runs, and Tomcat's {@code maxPostSize}
     * applies only to form-encoded bodies. The cap would then be checked against an array that
     * already exists - which reads like a limit and protects nothing. A chunked request with no
     * {@code Content-Length} is the case that exposes the difference.
     */
    private byte[] readBounded(HttpServletRequest request) {
        long declared = request.getContentLengthLong();
        if (declared > maxPayloadBytes) {
            // Cheap rejection for the honest client, before a single byte is read.
            throw new PayloadTooLargeException(
                    "Content-Length %d exceeds the %d byte limit".formatted(declared, maxPayloadBytes));
        }

        var buffered = new ByteArrayOutputStream(declared > 0 ? (int) declared : READ_BUFFER_BYTES);
        byte[] chunk = new byte[READ_BUFFER_BYTES];
        long total = 0;

        try (InputStream in = request.getInputStream()) {
            int read;
            while ((read = in.read(chunk)) != -1) {
                total += read;
                if (total > maxPayloadBytes) {
                    // Stop reading. The connection is abandoned rather than drained: draining is
                    // exactly the work an attacker wants us to do.
                    throw new PayloadTooLargeException("Body exceeds the %d byte limit".formatted(maxPayloadBytes));
                }
                buffered.write(chunk, 0, read);
            }
        } catch (IOException e) {
            throw new MalformedXmlException("Request body could not be read", e);
        }

        return buffered.toByteArray();
    }
}
