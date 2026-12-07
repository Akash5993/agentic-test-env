package com.example.bank.tdaas;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * Test Data as a Service. Only exists where tdaas.enabled=true (the local docker-compose);
 * everywhere else these URLs return 404.
 */
@RestController
@RequestMapping("/tdaas")
@ConditionalOnProperty(name = "tdaas.enabled", havingValue = "true")
public class TdaasController {

    private final TdaasService tdaas;

    public TdaasController(TdaasService tdaas) {
        this.tdaas = tdaas;
    }

    public record CloneRequest(@NotNull Long templateCustomerId) {}

    /** Either count (pick any free customers) or customerIds (reserve these exact ones). */
    public record ReserveRequest(@NotBlank String runId, @Min(1) @Max(50) Integer count, List<Long> customerIds) {}

    public record ReleaseRequest(@NotBlank String runId) {}

    @PostMapping("/reset")
    public Map<String, Long> reset() {
        return tdaas.reset();
    }

    @PostMapping("/clone")
    @ResponseStatus(HttpStatus.CREATED)
    public TdaasService.CloneResult cloneCustomer(@Valid @RequestBody CloneRequest request) {
        return tdaas.cloneCustomer(request.templateCustomerId());
    }

    @PostMapping("/reserve")
    @ResponseStatus(HttpStatus.CREATED)
    public TdaasService.Reservation reserve(@Valid @RequestBody ReserveRequest request) {
        return tdaas.reserve(request.runId(), request.count(), request.customerIds());
    }

    @PostMapping("/release")
    public Map<String, Object> release(@Valid @RequestBody ReleaseRequest request) {
        return Map.of("runId", request.runId(), "released", tdaas.release(request.runId()));
    }
}
