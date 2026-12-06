package com.matheushenrique.ledger.application;

import com.matheushenrique.ledger.domain.JournalEntry;
import java.util.Optional;
import java.util.UUID;

/** Porta de saída para lançamentos (somente inserção e leitura). */
public interface EntryRepository {

    void insert(JournalEntry entry);

    Optional<JournalEntry> findById(UUID id);

    Optional<JournalEntry> findReversalOf(UUID entryId);
}
