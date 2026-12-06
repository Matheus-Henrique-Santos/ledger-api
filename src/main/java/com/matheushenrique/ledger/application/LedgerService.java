package com.matheushenrique.ledger.application;

import com.matheushenrique.ledger.domain.Account;
import com.matheushenrique.ledger.domain.Document;
import com.matheushenrique.ledger.domain.JournalEntry;
import com.matheushenrique.ledger.domain.LedgerRuleViolation;
import com.matheushenrique.ledger.domain.LedgerRuleViolation.Code;
import com.matheushenrique.ledger.domain.Money;
import com.matheushenrique.ledger.domain.Posting;
import com.matheushenrique.ledger.domain.Transfer;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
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

    /** Resultado de uma transferência; replayed indica que a chave já tinha sido usada com o mesmo pedido. */
    public record TransferResult(Transfer transfer, boolean replayed) {}

    private final AccountRepository accounts;
    private final EntryRepository entries;
    private final TransferRepository transfers;
    private final Clock clock;

    public LedgerService(AccountRepository accounts, EntryRepository entries, TransferRepository transfers, Clock clock) {
        this.accounts = accounts;
        this.entries = entries;
        this.transfers = transfers;
        this.clock = clock;
    }

    @Transactional
    public Account openCustomerAccount(String holderName, String document) {
        Account account = Account.openCustomer(UUID.randomUUID(), holderName, Document.of(document), now());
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
        JournalEntry entry = JournalEntry.post(UUID.randomUUID(), description, postings, now());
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
        JournalEntry reversal = original.reversal(UUID.randomUUID(), now());
        apply(reversal);
        return reversal;
    }

    /**
     * Transfere entre contas com idempotência. A chave é reservada antes de travar as contas: um pedido
     * repetido (mesmo concorrente) devolve a transferência original. Se uma regra for violada, a transação
     * inteira volta, inclusive a chave, e o cliente pode tentar de novo.
     */
    @Transactional
    public TransferResult transfer(String idempotencyKey, UUID from, UUID to, Money amount, String description) {
        Transfer transfer = Transfer.request(idempotencyKey, from, to, amount, description, now());
        String fingerprint = transfer.fingerprint();
        if (!transfers.tryInsert(transfer, fingerprint)) {
            TransferRepository.Stored stored = transfers.findByKey(idempotencyKey)
                .orElseThrow(() -> new IllegalStateException("chave " + idempotencyKey + " em conflito mas não encontrada"));
            if (!stored.fingerprint().equals(fingerprint)) {
                throw new LedgerRuleViolation(Code.IDEMPOTENCY_KEY_REUSED,
                    "Idempotency-Key já usada em outra transferência com dados diferentes");
            }
            return new TransferResult(stored.transfer(), true);
        }
        apply(transfer.toEntry());
        return new TransferResult(transfer, false);
    }

    @Transactional(readOnly = true)
    public Transfer findTransfer(UUID id) {
        return transfers.findById(id).orElseThrow(
            () -> new LedgerRuleViolation(Code.TRANSFER_NOT_FOUND, "transferência " + id + " não encontrada"));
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

    /** Instante com a precisão do PostgreSQL (microssegundos), para a resposta repetida ser idêntica à original. */
    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static LedgerRuleViolation accountNotFound(UUID id) {
        return new LedgerRuleViolation(Code.ACCOUNT_NOT_FOUND, "conta " + id + " não encontrada");
    }

    private static LedgerRuleViolation entryNotFound(UUID id) {
        return new LedgerRuleViolation(Code.ENTRY_NOT_FOUND, "lançamento " + id + " não encontrado");
    }
}
