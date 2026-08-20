package dev.payments.iso20022.outbox;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.time.Instant;
import java.util.List;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v1/dlq")
@Validated
@Tag(name = "Dead letters", description = "Events that exhausted their delivery attempts")
public class DeadLetterController {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final DeadLetterRepository repository;

    public DeadLetterController(DeadLetterRepository repository) {
        this.repository = repository;
    }

    @Operation(summary = "Events that exhausted their delivery attempts, newest first", description = """
                    Carries the full per-attempt failure history and deliberately NOT the payload:
                    the history is what diagnoses the failure, and the payload is customer payment
                    data that has no business on this endpoint.

                    Replay is out of scope. The DLQ is observable and diagnosable, not re-drivable.
                    """)
    @ApiResponses({
        @ApiResponse(responseCode = "200", description = "A page of dead-lettered events"),
        @ApiResponse(responseCode = "400", description = "limit or offset out of range"),
    })
    @GetMapping
    public DeadLetterPage list(
            @RequestParam(defaultValue = "50") @Min(1) @Max(500) int limit,
            @RequestParam(defaultValue = "0") @Min(0) int offset) {

        List<DeadLetterView> entries = repository.findRecent(limit, offset).stream()
                .map(DeadLetterView::of)
                .toList();

        return new DeadLetterPage(repository.count(), limit, offset, entries);
    }

    public record DeadLetterPage(long total, int limit, int offset, List<DeadLetterView> entries) {

        public DeadLetterPage {
            entries = List.copyOf(entries);
        }
    }

    /**
     * @param failureHistory every attempt with its error, as structured JSON rather than a string,
     *     so an operator can read it and a tool can parse it
     */
    public record DeadLetterView(
            long outboxId,
            String msgId,
            String pmtInfId,
            String eventType,
            String correlationId,
            int attempts,
            Instant deadLetteredAt,
            JsonNode failureHistory) {

        static DeadLetterView of(DeadLetterRepository.DeadLetter row) {
            return new DeadLetterView(
                    row.outboxId(),
                    row.msgId(),
                    row.pmtInfId(),
                    row.eventType(),
                    row.correlationId(),
                    row.attempts(),
                    row.deadLetteredAt(),
                    readHistory(row.failureHistoryJson()));
        }

        private static JsonNode readHistory(String json) {
            try {
                return JSON.readTree(json);
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                // The column is jsonb, so Postgres has already validated it. Failing the whole DLQ
                // listing because one row's history will not re-parse would hide every other
                // failure at exactly the moment someone needs to see them.
                return JSON.createArrayNode();
            }
        }
    }
}
