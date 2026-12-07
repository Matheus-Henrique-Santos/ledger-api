package com.matheushenrique.ledger.application;

import com.matheushenrique.ledger.domain.Account;
import com.matheushenrique.ledger.domain.Money;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Porta de saída para contas e saldos. */
public interface AccountRepository {

    /** Grava a conta de cliente com o cliente de API dono dela. */
    void insert(Account account, UUID ownerClientId);

    /** Dos ids informados, os que são contas do cliente. */
    Set<UUID> ownedBy(UUID clientId, Collection<UUID> ids);

    /** Dos ids informados, os que são contas de sistema (leitura sem trava). */
    Set<UUID> systemAccounts(Collection<UUID> ids);

    Optional<Account> findById(UUID id);

    /** Trava as contas (SELECT … FOR UPDATE) sempre em ordem de id, para nunca haver deadlock. */
    List<Account> lockInIdOrder(Collection<UUID> ids);

    /** Saldo materializado (O(1)), mantido por gatilho na mesma transação de cada partida. */
    Money balanceOf(UUID accountId);

    void updateStatus(UUID accountId, Account.Status status);
}
