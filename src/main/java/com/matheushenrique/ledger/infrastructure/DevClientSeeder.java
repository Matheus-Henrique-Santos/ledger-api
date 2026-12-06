package com.matheushenrique.ledger.infrastructure;

import com.matheushenrique.ledger.application.ApiClientService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Chave de API de desenvolvimento do usuário "Matheus" (escopo admin). Só existe com DEV_SEED=true,
 * que o compose de desenvolvimento liga; em produção a propriedade fica desligada e nada é criado.
 */
@Component
@ConditionalOnProperty(name = "ledger.dev-seed.enabled", havingValue = "true")
class DevClientSeeder implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(DevClientSeeder.class);

    private final ApiClientService clients;
    private final String apiKey;

    DevClientSeeder(ApiClientService clients, @Value("${ledger.dev-seed.api-key}") String apiKey) {
        this.clients = clients;
        this.apiKey = apiKey;
    }

    @Override
    public void run(ApplicationArguments args) {
        boolean created = clients.ensure("Matheus", apiKey, true);
        log.warn("DEV_SEED ligado: cliente de API de desenvolvimento \"Matheus\" {} (nunca use em produção)",
            created ? "criado" : "já existia");
    }
}
