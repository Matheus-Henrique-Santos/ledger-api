package com.matheushenrique.ledger;

import java.util.Arrays;
import java.util.stream.Stream;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ConfigurableApplicationContext;

@SpringBootApplication
public class LedgerApplication {

    private static final String ISSUE_ADMIN_KEY = "--ledger.issue-admin-key.client=";

    public static void main(String[] args) {
        if (Arrays.stream(args).noneMatch(arg -> arg.startsWith(ISSUE_ADMIN_KEY))) {
            SpringApplication.run(LedgerApplication.class, args);
            return;
        }
        // Comando avulso: não disputa a porta nem publica eventos no lugar da instância que está no ar.
        String[] command = Stream.concat(Arrays.stream(args),
            Stream.of("--server.port=0", "--ledger.outbox.relay.enabled=false")).toArray(String[]::new);
        ConfigurableApplicationContext context = SpringApplication.run(LedgerApplication.class, command);
        System.exit(SpringApplication.exit(context));
    }
}
