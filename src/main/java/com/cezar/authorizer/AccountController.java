package com.cezar.authorizer;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v1/accounts")
class AccountController {

    record OpenAccount(@NotNull @Pattern(regexp = "[A-Z]{3}") String currency,
                       @NotNull @Min(0) @Max(1_000_000_000_000_000L) Long openingBalance) {
    }

    private final Accounts accounts;
    private final Idempotency idempotency;

    AccountController(Accounts accounts, Idempotency idempotency) {
        this.accounts = accounts;
        this.idempotency = idempotency;
    }

    @PostMapping
    ResponseEntity<String> open(HttpServletRequest request) {
        return idempotency.run("open_account", request, OpenAccount.class, HttpStatus.CREATED,
                (merchant, body) -> accounts.open(body.currency(), body.openingBalance()));
    }

    @GetMapping("/{id}")
    Account find(@PathVariable UUID id) {
        return accounts.find(id);
    }
}
