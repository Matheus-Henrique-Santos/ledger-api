package com.matheushenrique.ledger.application;

import com.matheushenrique.ledger.domain.Account;
import com.matheushenrique.ledger.domain.Money;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Porta de saída para contas e saldos. */
public interface AccountRepository {

    void insert(Account account);

    Optional<Account> findById(UUID id);

    /** Trava as contas (SELECT … FOR UPDATE) sempre em ordem de id, para nunca haver deadlock. */
    List<Account> lockInIdOrder(Collection<UUID> ids);

    Money balanceOf(UUID accountId);

    void updateStatus(UUID accountId, Account.Status status);
}
