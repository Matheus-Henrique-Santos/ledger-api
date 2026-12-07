package com.matheushenrique.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import com.matheushenrique.ledger.application.ApiClientService;
import com.matheushenrique.ledger.application.Caller;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.jdbc.core.simple.JdbcClient;

@SpringBootTest(properties = {"ledger.dev-seed.enabled=true", "ledger.dev-seed.api-key=lg_dev_matheus_teste"})
@Import(PostgresContainerConfig.class)
@ActiveProfiles("dev")
class DevSeedIT {

    @Autowired
    ApiClientService clients;

    @Autowired
    JdbcClient jdbc;

    @Test
    void devSeedCreatesAdminKeyForMatheusOnlyOnce() {
        Caller matheus = clients.authenticate("lg_dev_matheus_teste").orElseThrow();
        assertThat(matheus.name()).isEqualTo("Matheus");
        assertThat(matheus.admin()).isTrue();

        assertThat(clients.ensure("Matheus", "lg_dev_matheus_teste", true)).as("2ª execução não duplica").isFalse();
        long count = jdbc.sql("SELECT count(*) FROM api_clients WHERE name = 'Matheus'").query(Long.class).single();
        assertThat(count).isEqualTo(1);
    }
}
