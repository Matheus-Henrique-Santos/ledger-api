package com.matheushenrique.ledger.application;

import com.matheushenrique.ledger.domain.Account;
import com.matheushenrique.ledger.domain.Document;
import com.matheushenrique.ledger.domain.JournalEntry;
import com.matheushenrique.ledger.domain.LimitWindow;
import com.matheushenrique.ledger.domain.LedgerRuleViolation;
import com.matheushenrique.ledger.domain.LedgerRuleViolation.Code;
import com.matheushenrique.ledger.domain.Money;
import com.matheushenrique.ledger.domain.Posting;
import com.matheushenrique.ledger.domain.Transfer;
import com.matheushenrique.ledger.domain.TransferLimits;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Casos de uso do razão: abrir conta, consultar saldo, lançar e estornar. */
@Service
public class LedgerService {

    public record AccountView(Account account, Money balance) {}

    /** Resultado de uma transferência; replayed indica que a chave já tinha sido usada com o mesmo pedido. */
    public record TransferResult(Transfer transfer, boolean replayed) {}

    /** Limites da conta e quanto já saiu nas janelas atuais; usedTonight é null fora do horário noturno. */
    public record LimitsView(TransferLimits limits, boolean custom, Money usedToday, Money usedTonight) {}

    private final AccountRepository accounts;
    private final EntryRepository entries;
    private final TransferRepository transfers;
    private final LimitRepository limits;
    private final LimitSettings limitSettings;
    private final TransferEvents events;
    private final StatementRepository statements;
    private final ReconciliationRepository reconciliation;
    private final BalanceSnapshotRepository snapshots;
    private final Clock clock;

    public LedgerService(AccountRepository accounts, EntryRepository entries, TransferRepository transfers,
                         LimitRepository limits, LimitSettings limitSettings, TransferEvents events, StatementRepository statements,
                         ReconciliationRepository reconciliation, BalanceSnapshotRepository snapshots, Clock clock) {
        this.accounts = accounts;
        this.entries = entries;
        this.transfers = transfers;
        this.limits = limits;
        this.limitSettings = limitSettings;
        this.events = events;
        this.statements = statements;
        this.reconciliation = reconciliation;
        this.snapshots = snapshots;
        this.clock = clock;
    }

    @Transactional
    public Account openCustomerAccount(Caller caller, String holderName, String document) {
        Account account = Account.openCustomer(UUID.randomUUID(), holderName, Document.of(document), now());
        accounts.insert(account, caller.clientId());
        return account;
    }

    @Transactional(readOnly = true)
    public AccountView account(Caller caller, UUID id) {
        requireOwned(caller, id);
        Account account = accounts.findById(id).orElseThrow(() -> accountNotFound(id));
        return new AccountView(account, accounts.balanceOf(id));
    }

    /**
     * Lança partidas entre contas do cliente. Conta de sistema (contrapartida de depósito e saque)
     * só entra com escopo admin; conta de outro cliente responde como inexistente.
     */
    @Transactional
    public JournalEntry post(Caller caller, String description, List<Posting> postings) {
        return post(caller, null, description, postings).entry();
    }

    /** Resultado de um lançamento; replayed indica repetição com a mesma Idempotency-Key e o mesmo corpo. */
    public record EntryResult(JournalEntry entry, boolean replayed) {}

    /**
     * Lançamento com Idempotency-Key opcional (por cliente). A chave é reservada antes de travar as contas:
     * repetição com o mesmo corpo devolve o lançamento original; com corpo diferente, 422. Se uma regra for
     * violada, a reserva volta junto com a transação e o cliente pode tentar de novo.
     */
    @Transactional
    public EntryResult post(Caller caller, String idempotencyKey, String description, List<Posting> postings) {
        JournalEntry entry = JournalEntry.post(UUID.randomUUID(), description, postings, now());
        if (idempotencyKey != null) {
            if (!IDEMPOTENCY_KEY.matcher(idempotencyKey).matches()) {
                throw new LedgerRuleViolation(Code.INVALID_IDEMPOTENCY_KEY,
                    "Idempotency-Key deve ter de 8 a 64 caracteres (letras, números, . _ : -)");
            }
            String fingerprint = fingerprint(description, postings);
            if (!entries.tryReserveKey(caller.clientId(), idempotencyKey, fingerprint, entry.id(), entry.createdAt())) {
                EntryRepository.StoredRequest stored = entries.findRequest(caller.clientId(), idempotencyKey)
                    .orElseThrow(() -> new IllegalStateException("chave " + idempotencyKey + " em conflito mas não encontrada"));
                if (!stored.requestHash().equals(fingerprint)) {
                    throw new LedgerRuleViolation(Code.IDEMPOTENCY_KEY_REUSED,
                        "Idempotency-Key já usada em outro lançamento com dados diferentes");
                }
                return new EntryResult(entries.findById(stored.entryId()).orElseThrow(), true);
            }
        }
        apply(caller, entry);
        return new EntryResult(entry, false);
    }

    private static final Pattern IDEMPOTENCY_KEY = Pattern.compile("[A-Za-z0-9._:-]{8,64}");

    /** Hash do pedido na ordem em que as partidas vieram (mesma ordem = mesmo pedido). */
    private static String fingerprint(String description, List<Posting> postings) {
        StringBuilder canonical = new StringBuilder(description);
        for (Posting p : postings) {
            canonical.append('|').append(p.accountId()).append(':').append(p.direction()).append(':').append(p.amount().cents());
        }
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(canonical.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 indisponível", e);
        }
    }

    /** Lançamento visível ao cliente se movimenta ao menos uma conta dele. */
    @Transactional(readOnly = true)
    public JournalEntry entry(Caller caller, UUID id) {
        JournalEntry entry = entries.findById(id).orElseThrow(() -> entryNotFound(id));
        List<UUID> touched = entry.postings().stream().map(Posting::accountId).toList();
        if (accounts.ownedBy(caller.clientId(), touched).isEmpty()) {
            throw entryNotFound(id);
        }
        return entry;
    }

    /**
     * Estorna um lançamento. As contas são travadas antes de conferir se já existe estorno,
     * então dois pedidos simultâneos não geram dois estornos (e o índice único é a última barreira).
     */
    @Transactional
    public JournalEntry reverse(Caller caller, UUID entryId) {
        JournalEntry original = entry(caller, entryId);
        JournalEntry reversal = original.reversal(UUID.randomUUID(), now());
        apply(caller, reversal);
        // Estorno de transferência devolve o uso do limite (a consulta ignora transferências estornadas)
        // e vira evento no outbox, na mesma transação.
        events.entryReversed(reversal);
        return reversal;
    }

    /**
     * Transfere entre contas com idempotência. A chave é reservada antes de travar as contas: um pedido
     * repetido (mesmo concorrente) devolve a transferência original. Se uma regra for violada, a transação
     * inteira volta, inclusive a chave, e o cliente pode tentar de novo.
     */
    @Transactional
    public TransferResult transfer(Caller caller, String idempotencyKey, UUID from, UUID to, Money amount,
                                   String description) {
        Transfer transfer = Transfer.request(idempotencyKey, from, to, amount, description, now());
        String fingerprint = transfer.fingerprint();
        if (!transfers.tryInsert(caller.clientId(), transfer, fingerprint)) {
            TransferRepository.Stored stored = transfers.findByKey(caller.clientId(), idempotencyKey)
                .orElseThrow(() -> new IllegalStateException("chave " + idempotencyKey + " em conflito mas não encontrada"));
            if (!stored.fingerprint().equals(fingerprint)) {
                throw new LedgerRuleViolation(Code.IDEMPOTENCY_KEY_REUSED,
                    "Idempotency-Key já usada em outra transferência com dados diferentes");
            }
            return new TransferResult(stored.transfer(), true);
        }
        apply(caller, transfer.toEntry(), locked -> {
            if (locked.get(from).type() == Account.Type.CUSTOMER) {
                // A janela é a do instante gravado na transferência, não a do fim da espera pela trava: quem
                // chegou às 23:59 e travou às 00:00 conta no dia em que será somado pelas próximas.
                LimitsView view = limitsOf(from, transfer.id(), transfer.createdAt());
                view.limits().ensureAllows(amount, view.usedToday(), view.usedTonight());
            }
        });
        events.transferCompleted(transfer);
        return new TransferResult(transfer, false);
    }

    @Transactional(readOnly = true)
    public Transfer findTransfer(Caller caller, UUID id) {
        return transfers.findById(caller.clientId(), id).orElseThrow(
            () -> new LedgerRuleViolation(Code.TRANSFER_NOT_FOUND, "transferência " + id + " não encontrada"));
    }

    @Transactional(readOnly = true)
    public LimitsView limits(Caller caller, UUID accountId) {
        requireOwned(caller, accountId);
        return limitsOf(accountId, null, clock.instant());
    }

    @Transactional
    public LimitsView changeLimits(Caller caller, UUID accountId, TransferLimits newLimits) {
        requireOwned(caller, accountId);
        Account account = lock(accountId);
        if (account.type() != Account.Type.CUSTOMER) {
            throw new LedgerRuleViolation(Code.INVALID_LIMITS, "limites valem só para contas de cliente");
        }
        limits.save(accountId, newLimits);
        return limitsOf(accountId, null, clock.instant());
    }

    @Transactional
    public Account changeStatus(Caller caller, UUID accountId, Account.Status status) {
        requireOwned(caller, accountId);
        Account account = lock(accountId);
        accounts.updateStatus(accountId, status);
        return new Account(account.id(), account.holderName(), account.document(), account.type(), status, account.createdAt());
    }

    /** Página do extrato; nextCursor é o seq a passar na próxima chamada, ou null se acabou. */
    public record StatementPage(List<StatementRepository.Line> lines, Long nextBeforeSeq) {}

    @Transactional(readOnly = true)
    public StatementPage statement(Caller caller, UUID accountId, Long beforeSeq, int limit) {
        requireOwned(caller, accountId);
        List<StatementRepository.Line> lines = statements.page(accountId, beforeSeq, limit + 1);
        if (lines.size() > limit) {
            List<StatementRepository.Line> page = lines.subList(0, limit);
            return new StatementPage(List.copyOf(page), page.get(limit - 1).seq());
        }
        return new StatementPage(lines, null);
    }

    @Transactional(readOnly = true)
    public ReconciliationRepository.Report reconcile() {
        return reconciliation.run();
    }

    /** Resultado do fechamento: o dia local fechado e quantas contas ganharam snapshot. */
    public record SnapshotResult(LocalDate day, int accounts) {}

    /** Fecha o dia anterior (no fuso da instituição). Idempotente: rodar de novo no mesmo dia não grava nada. */
    @Transactional
    public SnapshotResult snapshotDailyBalances() {
        ZoneId zone = limitSettings.zone();
        LocalDate today = LocalDate.ofInstant(clock.instant(), zone);
        LocalDate day = today.minusDays(1);
        return new SnapshotResult(day, snapshots.closeDay(day, today.atStartOfDay(zone).toInstant()));
    }

    private Account lock(UUID accountId) {
        return accounts.lockInIdOrder(List.of(accountId)).stream().findFirst().orElseThrow(() -> accountNotFound(accountId));
    }

    private LimitsView limitsOf(UUID accountId, UUID exceptTransfer, Instant at) {
        LimitWindow window = LimitWindow.at(at, limitSettings.zone(),
            limitSettings.nightStartsAt(), limitSettings.nightEndsAt());
        TransferLimits own = limits.find(accountId).orElse(null);
        Money usedToday = limits.outgoingSince(accountId, window.dayStart(), exceptTransfer);
        Money usedTonight = window.night().map(start -> limits.outgoingSince(accountId, start, exceptTransfer)).orElse(null);
        return new LimitsView(own == null ? limitSettings.defaults() : own, own != null, usedToday, usedTonight);
    }

    /** Conta de cliente de outro cliente (ou inexistente) responde 404: não revela que existe. */
    private void requireOwned(Caller caller, UUID accountId) {
        if (accounts.ownedBy(caller.clientId(), List.of(accountId)).isEmpty()) {
            throw accountNotFound(accountId);
        }
    }

    private void apply(Caller caller, JournalEntry entry) {
        apply(caller, entry, locked -> { });
    }

    private void apply(Caller caller, JournalEntry entry, Consumer<Map<UUID, Account>> underLock) {
        Map<UUID, Money> net = entry.netEffectByAccount();
        // Dono e tipo são conferidos ANTES de travar: conta alheia responde 404 sem segurar a trava de ninguém.
        Set<UUID> owned = accounts.ownedBy(caller.clientId(), net.keySet());
        Set<UUID> others = net.keySet().stream().filter(id -> !owned.contains(id)).collect(Collectors.toSet());
        Set<UUID> system = accounts.systemAccounts(others);
        for (UUID id : others) {
            if (!system.contains(id)) {
                throw accountNotFound(id);
            }
        }
        if (!system.isEmpty() && !caller.admin()) {
            throw new LedgerRuleViolation(Code.SCOPE_REQUIRED,
                "movimentar conta de sistema (depósito/saque) exige chave com escopo admin");
        }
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
        underLock.accept(locked);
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
