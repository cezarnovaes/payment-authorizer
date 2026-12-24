package com.cezar.authorizer;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.security.Principal;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v1/authorizations")
class AuthorizationController {

    private static final long MAX_AMOUNT = 1_000_000_000_000L;

    record Authorize(@NotNull UUID accountId,
                     @NotNull @Min(1) @Max(MAX_AMOUNT) Long amount,
                     @NotNull @Pattern(regexp = "[A-Z]{3}") String currency,
                     // NUL and half a surrogate pair are legal in JSON, but PostgreSQL cannot store them
                     @NotNull @Pattern(regexp = "[^\\x00\\p{Cs}]{1,100}") String reference) {
    }

    record Amount(@NotNull @Min(1) @Max(MAX_AMOUNT) Long amount) {
    }

    private final Authorizations authorizations;
    private final Idempotency idempotency;

    AuthorizationController(Authorizations authorizations, Idempotency idempotency) {
        this.authorizations = authorizations;
        this.idempotency = idempotency;
    }

    @PostMapping
    ResponseEntity<String> authorize(HttpServletRequest request) {
        return idempotency.run("authorize", request, Authorize.class, HttpStatus.CREATED, (merchant, body) ->
                authorizations.authorize(merchant, body.accountId(), body.amount(), body.currency(), body.reference()));
    }

    @GetMapping("/{id}")
    Authorization find(@PathVariable UUID id, Principal merchant) {
        return authorizations.find(merchant.getName(), id);
    }

    @PostMapping("/{id}/captures")
    ResponseEntity<String> capture(@PathVariable UUID id, HttpServletRequest request) {
        return idempotency.run("capture", request, Amount.class, HttpStatus.OK,
                (merchant, body) -> authorizations.capture(merchant, id, body.amount()));
    }

    @PostMapping("/{id}/void")
    ResponseEntity<String> voidHold(@PathVariable UUID id, HttpServletRequest request) {
        return idempotency.run("void", request, Void.class, HttpStatus.OK,
                (merchant, body) -> authorizations.voidHold(merchant, id));
    }

    @PostMapping("/{id}/refunds")
    ResponseEntity<String> refund(@PathVariable UUID id, HttpServletRequest request) {
        return idempotency.run("refund", request, Amount.class, HttpStatus.OK,
                (merchant, body) -> authorizations.refund(merchant, id, body.amount()));
    }
}
