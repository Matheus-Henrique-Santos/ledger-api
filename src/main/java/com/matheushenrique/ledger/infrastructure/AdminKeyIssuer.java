package com.matheushenrique.ledger.infrastructure;

import com.matheushenrique.ledger.application.ApiClientService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Comando do servidor: com --ledger.issue-admin-key.client="Nome", cria o cliente (se preciso), mostra uma chave admin
 * e a aplicação encerra (ver LedgerApplication). É como a primeira chave nasce em produção, onde não há seed.
 */
@Component
@ConditionalOnProperty("ledger.issue-admin-key.client")
class AdminKeyIssuer implements ApplicationRunner {

    private final ApiClientService clients;
    private final String clientName;

    AdminKeyIssuer(ApiClientService clients, @Value("${ledger.issue-admin-key.client}") String clientName) {
        this.clients = clients;
        this.clientName = clientName.strip();
    }

    @Override
    public void run(ApplicationArguments args) {
        if (clientName.isEmpty() || clientName.length() > 80) {
            throw new IllegalArgumentException("o nome do cliente deve ter de 1 a 80 caracteres");
        }
        ApiClientService.Issued issued = clients.issueAdminKeyFor(clientName);
        // Direto na saída, fora do log: a chave em claro não pode ir parar no agregador de logs.
        System.out.printf("%nCliente: %s (%s)%nChave admin (não será mostrada de novo): %s%n",
            issued.caller().name(), issued.caller().clientId(), issued.apiKey());
    }
}
