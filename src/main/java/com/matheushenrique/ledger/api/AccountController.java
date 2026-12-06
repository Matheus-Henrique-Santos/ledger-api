package com.matheushenrique.ledger.api;

import com.matheushenrique.ledger.application.LedgerService;
import com.matheushenrique.ledger.application.LedgerService.AccountView;
import com.matheushenrique.ledger.domain.Account;
import com.matheushenrique.ledger.domain.Money;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.time.Instant;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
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

    private final LedgerService ledger;

    AccountController(LedgerService ledger) {
        this.ledger = ledger;
    }

    @PostMapping
    ResponseEntity<AccountResponse> open(@Valid @RequestBody OpenAccountRequest request) {
        Account account = ledger.openCustomerAccount(request.holderName(), request.document());
        return ResponseEntity.created(URI.create("/v1/accounts/" + account.id()))
            .body(AccountResponse.of(account, Money.ZERO));
    }

    @GetMapping("/{id}")
    AccountResponse get(@PathVariable UUID id) {
        AccountView view = ledger.account(id);
        return AccountResponse.of(view.account(), view.balance());
    }
}
