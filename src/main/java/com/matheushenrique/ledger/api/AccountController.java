package com.matheushenrique.ledger.api;

import com.matheushenrique.ledger.application.Caller;
import com.matheushenrique.ledger.application.LedgerService;
import com.matheushenrique.ledger.application.LedgerService.AccountView;
import com.matheushenrique.ledger.application.LedgerService.LimitsView;
import com.matheushenrique.ledger.domain.Account;
import com.matheushenrique.ledger.domain.Money;
import com.matheushenrique.ledger.domain.TransferLimits;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.time.Instant;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v1/accounts")
class AccountController {

    record OpenAccountRequest(@NotBlank @Size(max = 120) String holderName, @NotBlank @Size(max = 18) String document) {}

    record AccountResponse(UUID id, String holderName, String document, String type, String status,
                           long balanceCents, String balance, Instant createdAt) {

        static AccountResponse of(Account account, Money balance) {
            return new AccountResponse(account.id(), account.holderName(),
                account.document() == null ? null : account.document().digits(),
                account.type().name(), account.status().name(),
                balance.cents(), balance.toDecimalString(), account.createdAt());
        }
    }

    record LimitsRequest(@Positive @Max(Money.MAX_CENTS) long dailyCents, @Positive @Max(Money.MAX_CENTS) long nightlyCents) {}

    /** usedTonightCents e nightAvailableCents são null fora do horário noturno. */
    record LimitsResponse(long dailyCents, long nightlyCents, boolean custom, long usedTodayCents,
                          Long usedTonightCents, long dailyAvailableCents, Long nightAvailableCents) {

        static LimitsResponse of(LimitsView view) {
            Money dailyLeft = view.limits().daily().minus(view.usedToday());
            Money nightLeft = view.usedTonight() == null ? null : view.limits().nightly().minus(view.usedTonight());
            return new LimitsResponse(view.limits().daily().cents(), view.limits().nightly().cents(), view.custom(),
                view.usedToday().cents(), view.usedTonight() == null ? null : view.usedTonight().cents(),
                Math.max(0, dailyLeft.cents()), nightLeft == null ? null : Math.max(0, nightLeft.cents()));
        }
    }

    private final LedgerService ledger;

    AccountController(LedgerService ledger) {
        this.ledger = ledger;
    }

    @ResponseStatus(HttpStatus.CREATED)
    @PostMapping
    ResponseEntity<AccountResponse> open(@AuthenticationPrincipal Caller caller, @Valid @RequestBody OpenAccountRequest request) {
        Account account = ledger.openCustomerAccount(caller, request.holderName(), request.document());
        return ResponseEntity.created(URI.create("/v1/accounts/" + account.id()))
            .body(AccountResponse.of(account, Money.ZERO));
    }

    @GetMapping("/{id}")
    AccountResponse get(@AuthenticationPrincipal Caller caller, @PathVariable UUID id) {
        AccountView view = ledger.account(caller, id);
        return AccountResponse.of(view.account(), view.balance());
    }

    @GetMapping("/{id}/limits")
    LimitsResponse limits(@AuthenticationPrincipal Caller caller, @PathVariable UUID id) {
        return LimitsResponse.of(ledger.limits(caller, id));
    }

    @PutMapping("/{id}/limits")
    LimitsResponse changeLimits(@AuthenticationPrincipal Caller caller, @PathVariable UUID id, @Valid @RequestBody LimitsRequest request) {
        TransferLimits limits = new TransferLimits(Money.ofCents(request.dailyCents()), Money.ofCents(request.nightlyCents()));
        return LimitsResponse.of(ledger.changeLimits(caller, id, limits));
    }

    @PostMapping("/{id}/block")
    AccountResponse block(@AuthenticationPrincipal Caller caller, @PathVariable UUID id) {
        return withBalance(caller, ledger.changeStatus(caller, id, Account.Status.BLOCKED));
    }

    @PostMapping("/{id}/unblock")
    AccountResponse unblock(@AuthenticationPrincipal Caller caller, @PathVariable UUID id) {
        return withBalance(caller, ledger.changeStatus(caller, id, Account.Status.ACTIVE));
    }

    private AccountResponse withBalance(Caller caller, Account account) {
        return AccountResponse.of(account, ledger.account(caller, account.id()).balance());
    }
}
