package com.matheushenrique.ledger.domain;

import com.matheushenrique.ledger.domain.LedgerRuleViolation.Code;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Transferência entre contas, identificada pela Idempotency-Key do cliente.
 * Cada transferência gera exatamente um lançamento: débito na origem, crédito no destino.
 */
public record Transfer(UUID id, String idempotencyKey, UUID fromAccountId, UUID toAccountId, Money amount,
                       String description, UUID entryId, Instant createdAt) {

    private static final Pattern KEY = Pattern.compile("[A-Za-z0-9._:-]{8,64}");

    public Transfer {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(entryId, "entryId");
        Objects.requireNonNull(createdAt, "createdAt");
        Objects.requireNonNull(fromAccountId, "fromAccountId");
        Objects.requireNonNull(toAccountId, "toAccountId");
        if (idempotencyKey == null || !KEY.matcher(idempotencyKey).matches()) {
            throw new LedgerRuleViolation(Code.INVALID_IDEMPOTENCY_KEY,
                "Idempotency-Key deve ter de 8 a 64 caracteres (letras, números, . _ : -)");
        }
        if (fromAccountId.equals(toAccountId)) {
            throw new LedgerRuleViolation(Code.INVALID_POSTING, "origem e destino devem ser contas diferentes");
        }
        if (amount == null || !amount.isPositive()) {
            throw new LedgerRuleViolation(Code.INVALID_POSTING, "valor da transferência deve ser maior que zero");
        }
        if (description == null || description.isBlank() || description.length() > 140) {
            throw new LedgerRuleViolation(Code.INVALID_POSTING, "descrição obrigatória (até 140 caracteres)");
        }
    }

    public static Transfer request(String idempotencyKey, UUID from, UUID to, Money amount, String description, Instant now) {
        return new Transfer(UUID.randomUUID(), idempotencyKey, from, to, amount,
            description == null ? null : description.strip(), UUID.randomUUID(), now);
    }

    /** Impressão digital do pedido: a mesma chave só pode ser repetida com o mesmo conteúdo. */
    public String fingerprint() {
        String canonical = fromAccountId + "|" + toAccountId + "|" + amount.cents() + "|" + description;
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 indisponível", e);
        }
    }

    public JournalEntry toEntry() {
        return JournalEntry.post(entryId, "Transferência: " + description,
            List.of(Posting.debit(fromAccountId, amount), Posting.credit(toAccountId, amount)), createdAt);
    }
}
