package com.matheushenrique.ledger.infrastructure;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class DevClientSeederTest {

    @Test
    void devSeedWithoutDevProfileStopsTheStartup() {
        assertThatThrownBy(() -> DevClientSeeder.requireDevProfile(new MockEnvironment()))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("SPRING_PROFILES_ACTIVE=dev");

        MockEnvironment prod = new MockEnvironment();
        prod.setActiveProfiles("prod");
        assertThatThrownBy(() -> DevClientSeeder.requireDevProfile(prod)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void devProfileAllowsTheSeed() {
        MockEnvironment dev = new MockEnvironment();
        dev.setActiveProfiles("dev");
        assertThatCode(() -> DevClientSeeder.requireDevProfile(dev)).doesNotThrowAnyException();
    }
}
