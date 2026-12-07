package com.example.bank.account;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;

@RestController
@RequestMapping("/accounts")
public class AccountController {

    private final AccountService accounts;

    public AccountController(AccountService accounts) {
        this.accounts = accounts;
    }

    public record WithdrawalRequest(@NotNull @Positive @Digits(integer = 10, fraction = 2) BigDecimal amount) {}

    @GetMapping("/{id}")
    public AccountService.Account get(@PathVariable long id) {
        return accounts.find(id);
    }

    @PostMapping("/{id}/withdrawals")
    @ResponseStatus(HttpStatus.CREATED)
    public AccountService.WithdrawalResult withdraw(@PathVariable long id,
                                                    @Valid @RequestBody WithdrawalRequest request) {
        return accounts.withdraw(id, request.amount());
    }
}
