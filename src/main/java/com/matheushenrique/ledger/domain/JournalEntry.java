package com.matheushenrique.ledger.domain;

import com.matheushenrique.ledger.domain.LedgerRuleViolation.Code;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Lançamento em partida dobrada: imutável, com débitos iguais aos créditos.
 * Correção nunca altera um lançamento; gera o estorno (lançamento inverso).
 */
public record JournalEntry(UUID id, String description, List<Posting> postings, UUID reversalOf, Instant createdAt) {

    public static final int MAX_POSTINGS = 50;

    public JournalEntry {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(createdAt, "createdAt");
        if (description == null || description.isBlank() || description.length() > 200) {
            throw new LedgerRuleViolation(Code.INVALID_POSTING, "descrição obrigatória (até 200 caracteres)");
        }
        postings = List.copyOf(Objects.requireNonNull(postings, "postings"));
        if (postings.size() < 2 || postings.size() > MAX_POSTINGS) {
            throw new LedgerRuleViolation(Code.INVALID_POSTING, "lançamento precisa de 2 a " + MAX_POSTINGS + " partidas");
        }
        if (postings.stream().map(Posting::accountId).distinct().count() < 2) {
            throw new LedgerRuleViolation(Code.INVALID_POSTING, "lançamento precisa movimentar ao menos duas contas");
        }
        Money total = postings.stream().map(Posting::balanceEffect).reduce(Money.ZERO, Money::plus);
        if (!total.isZero()) {
            throw new LedgerRuleViolation(Code.UNBALANCED_ENTRY,
                "débitos e créditos não fecham (diferença " + total.toDecimalString() + ")");
        }
    }

    public static JournalEntry post(UUID id, String description, List<Posting> postings, Instant now) {
        return new JournalEntry(id, description.strip(), postings, null, now);
    }

    /**
     * Estorno: mesmas contas e valores com débito e crédito trocados. Um estorno não é estornável: desfazê-lo
     * refaria a movimentação sem passar pelos limites da transferência. Para refazer, lance ou transfira de novo.
     */
    public JournalEntry reversal(UUID reversalId, Instant now) {
        if (reversalOf != null) {
            throw new LedgerRuleViolation(Code.NOT_REVERSIBLE,
                "lançamento " + id + " já é um estorno; para refazer a movimentação, faça uma nova");
        }
        String text = "Estorno: " + description;
        return new JournalEntry(reversalId, text.length() > 200 ? text.substring(0, 200) : text,
            postings.stream().map(Posting::inverted).toList(), id, now);
    }

    /** Variação líquida de saldo por conta, na ordem em que as contas aparecem. */
    public Map<UUID, Money> netEffectByAccount() {
        Map<UUID, Money> net = new LinkedHashMap<>();
        for (Posting posting : postings) {
            net.merge(posting.accountId(), posting.balanceEffect(), Money::plus);
        }
        return net;
    }
}
