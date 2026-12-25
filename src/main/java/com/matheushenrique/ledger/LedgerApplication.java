package com.matheushenrique.ledger;

import com.matheushenrique.ledger.application.ApiClientService;
import java.util.Arrays;
import java.util.Optional;
import java.util.stream.Stream;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ConfigurableApplicationContext;

@SpringBootApplication
public class LedgerApplication {

    private static final String ISSUE_ADMIN_KEY = "--issue-admin-key=";

    public static void main(String[] args) {
        Optional<String> client = Arrays.stream(args)
            .filter(arg -> arg.startsWith(ISSUE_ADMIN_KEY))
            .map(arg -> arg.substring(ISSUE_ADMIN_KEY.length()).strip())
            .findFirst();
        if (client.isEmpty()) {
            SpringApplication.run(LedgerApplication.class, args);
            return;
        }
        System.exit(issueAdminKey(client.get(), args));
    }

    /**
     * Comando do servidor: cria o cliente (se preciso), mostra uma chave admin e encerra. É como a primeira chave nasce
     * em produção, onde não há seed. Não disputa a porta nem publica eventos no lugar da instância que está no ar.
     */
    private static int issueAdminKey(String clientName, String[] args) {
        String[] command = Stream.concat(Arrays.stream(args), Stream.of("--server.port=0",
            "--management.server.port=-1", "--ledger.outbox.relay.enabled=false")).toArray(String[]::new);
        try (ConfigurableApplicationContext context = SpringApplication.run(LedgerApplication.class, command)) {
            ApiClientService.Issued issued = context.getBean(ApiClientService.class).issueAdminKeyFor(clientName);
            // Direto na saída, fora do log: a chave em claro não pode ir parar no agregador de logs.
            System.out.printf("%nCliente: %s (%s)%nChave admin (não será mostrada de novo): %s%n",
                issued.caller().name(), issued.caller().clientId(), issued.apiKey());
            return 0;
        } catch (IllegalArgumentException | IllegalStateException refused) {
            System.err.println("Nenhuma chave emitida: " + refused.getMessage());
            return 1;
        }
    }
}
