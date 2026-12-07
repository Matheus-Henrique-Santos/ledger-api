package com.matheushenrique.ledger.application;

import java.util.List;
import java.util.UUID;

/** Porta de saída para as conferências do razão inteiro. */
public interface ReconciliationRepository {

    record Report(long postingsTotalCents, long unbalancedEntries, List<UUID> unbalancedSample,
                  long entriesWithoutPostings, long mismatchedTransfers, long mismatchedBalances) {

        public boolean consistent() {
            return postingsTotalCents == 0 && unbalancedEntries == 0 && entriesWithoutPostings == 0 && mismatchedTransfers == 0
                && mismatchedBalances == 0;
        }
    }

    Report run();
}
