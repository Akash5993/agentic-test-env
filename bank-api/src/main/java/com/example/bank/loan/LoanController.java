package com.example.bank.loan;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;

@RestController
@RequestMapping("/loans")
public class LoanController {

    private final LoanService loans;

    public LoanController(LoanService loans) {
        this.loans = loans;
    }

    public record LoanRequest(@NotNull Long accountId,
                              @NotNull @Positive @Digits(integer = 10, fraction = 2) BigDecimal amount,
                              @NotNull @Min(1) @Max(360) Integer termMonths) {}

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public LoanService.LoanResult apply(@Valid @RequestBody LoanRequest request) {
        return loans.apply(request.accountId(), request.amount(), request.termMonths());
    }
}
