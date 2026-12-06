package com.matheushenrique.ledger.application;

import com.matheushenrique.ledger.domain.Account;
import com.matheushenrique.ledger.domain.Document;
import com.matheushenrique.ledger.domain.JournalEntry;
import com.matheushenrique.ledger.domain.LedgerRuleViolation;
import com.matheushenrique.ledger.domain.LedgerRuleViolation.Code;
import com.matheushenrique.ledger.domain.Money;
import com.matheushenrique.ledger.domain.Posting;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Casos de uso do razão: abrir conta, consultar saldo, lançar e estornar. */
@Service
public class LedgerService {

    public record AccountView(Account account, Money balance) {}

    private final AccountRepository accounts;
    private final EntryRepository entries;
    private final Clock clock;

    public LedgerService(AccountRepository accounts, EntryRepository entries, Clock clock) {
        this.accounts = accounts;
        this.entries = entries;
        this.clock = clock;
    }

    @Transactional
    public Account openCustomerAccount(String holderName, String document) {
        Account account = Account.openCustomer(UUID.randomUUID(), holderName, Document.of(document), clock.instant());
        accounts.insert(account);
        return account;
    }

    @Transactional(readOnly = true)
    public AccountView account(UUID id) {
        Account account = accounts.findById(id).orElseThrow(() -> accountNotFound(id));
        return new AccountView(account, accounts.balanceOf(id));
    }

    @Transactional
    public JournalEntry post(String description, List<Posting> postings) {
        JournalEntry entry = JournalEntry.post(UUID.randomUUID(), description, postings, clock.instant());
        apply(entry);
        return entry;
    }

    @Transactional(readOnly = true)
    public JournalEntry entry(UUID id) {
        return entries.findById(id).orElseThrow(() -> entryNotFound(id));
    }

    /**
     * Estorna um lançamento. As contas são travadas antes de conferir se já existe estorno,
     * então dois pedidos simultâneos não geram dois estornos (e o índice único é a última barreira).
     */
    @Transactional
    public JournalEntry reverse(UUID entryId) {
        JournalEntry original = entries.findById(entryId).orElseThrow(() -> entryNotFound(entryId));
        JournalEntry reversal = original.reversal(UUID.randomUUID(), clock.instant());
        apply(reversal);
        return reversal;
    }

    private void apply(JournalEntry entry) {
        Map<UUID, Money> net = entry.netEffectByAccount();
        Map<UUID, Account> locked = accounts.lockInIdOrder(net.keySet()).stream()
            .collect(Collectors.toMap(Account::id, Function.identity()));
        for (UUID id : net.keySet()) {
            if (!locked.containsKey(id)) {
                throw accountNotFound(id);
            }
        }
        if (entry.reversalOf() != null && entries.findReversalOf(entry.reversalOf()).isPresent()) {
            throw new LedgerRuleViolation(Code.ALREADY_REVERSED, "lançamento " + entry.reversalOf() + " já foi estornado");
        }
        net.forEach((id, delta) -> locked.get(id).ensureCanMove(accounts.balanceOf(id), delta));
        entries.insert(entry);
    }

    private static LedgerRuleViolation accountNotFound(UUID id) {
        return new LedgerRuleViolation(Code.ACCOUNT_NOT_FOUND, "conta " + id + " não encontrada");
    }

    private static LedgerRuleViolation entryNotFound(UUID id) {
        return new LedgerRuleViolation(Code.ENTRY_NOT_FOUND, "lançamento " + id + " não encontrado");
    }
}
