package com.matheushenrique.ledger.infrastructure;

import com.matheushenrique.ledger.application.ApiClientService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * Chave de API de desenvolvimento do usuário "Matheus" (escopo admin). Só existe com DEV_SEED=true E o
 * profile dev (o compose de desenvolvimento liga os dois). DEV_SEED=true sem o profile dev impede a
 * subida: é sinal de configuração de desenvolvimento vazando para outro ambiente.
 */
@Component
@ConditionalOnProperty(name = "ledger.dev-seed.enabled", havingValue = "true")
class DevClientSeeder implements ApplicationRunner {

    /** Falha a subida se o seed de desenvolvimento for ligado fora do profile dev. */
    static void requireDevProfile(Environment environment) {
        if (!environment.matchesProfiles("dev")) {
            throw new IllegalStateException(
                "DEV_SEED=true exige SPRING_PROFILES_ACTIVE=dev: a chave de desenvolvimento é pública e não pode existir em produção");
        }
    }

    private static final Logger log = LoggerFactory.getLogger(DevClientSeeder.class);

    private final ApiClientService clients;
    private final String apiKey;

    DevClientSeeder(ApiClientService clients, @Value("${ledger.dev-seed.api-key}") String apiKey, Environment environment) {
        requireDevProfile(environment);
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
