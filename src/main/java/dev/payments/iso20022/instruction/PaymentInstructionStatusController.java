package dev.payments.iso20022.instruction;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v1/payments/instructions")
@Validated
@Tag(name = "Payment instructions", description = "Ingest and query ISO 20022 pain.001 payment initiations")
public class PaymentInstructionStatusController {

    private final PaymentInstructionRepository repository;

    public PaymentInstructionStatusController(PaymentInstructionRepository repository) {
        this.repository = repository;
    }

    @Operation(summary = "Current state of an instruction and its full transition history", description = """
                    The response deliberately carries no payload, no account identifier and no party
                    name. A customer's own MsgId is the only identifier echoed back.
                    """)
    @ApiResponses({
        @ApiResponse(responseCode = "200", description = "Current state and transition history"),
        @ApiResponse(responseCode = "400", description = "MsgId is longer than Max35Text permits"),
        @ApiResponse(responseCode = "404", description = "No instruction with that MsgId"),
    })
    @GetMapping("/{msgId}")
    public InstructionStatusResponse byMsgId(
            // Max35Text is the schema's own bound, so a longer value cannot correspond to anything
            // we ever stored. Rejected at the boundary rather than turned into a database round
            // trip an attacker can drive.
            @PathVariable @NotBlank @Size(max = 35) String msgId) {

        var stored = repository.find(msgId).orElseThrow(() -> new InstructionNotFoundException(msgId));
        return InstructionStatusResponse.of(stored, repository.findHistory(msgId));
    }
}
