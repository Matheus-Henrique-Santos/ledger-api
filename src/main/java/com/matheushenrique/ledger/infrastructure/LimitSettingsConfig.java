package com.matheushenrique.ledger.infrastructure;

import com.matheushenrique.ledger.application.LimitSettings;
import com.matheushenrique.ledger.domain.Money;
import com.matheushenrique.ledger.domain.TransferLimits;
import java.time.LocalTime;
import java.time.ZoneId;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class LimitSettingsConfig {

    @Bean
    LimitSettings limitSettings(
            @Value("${ledger.time-zone:America/Sao_Paulo}") String zone,
            @Value("${ledger.limits.night-starts-at:20:00}") String nightStartsAt,
            @Value("${ledger.limits.night-ends-at:06:00}") String nightEndsAt,
            @Value("${ledger.limits.daily-cents:500000}") long dailyCents,
            @Value("${ledger.limits.nightly-cents:100000}") long nightlyCents) {
        return new LimitSettings(ZoneId.of(zone), LocalTime.parse(nightStartsAt), LocalTime.parse(nightEndsAt),
            new TransferLimits(Money.ofCents(dailyCents), Money.ofCents(nightlyCents)));
    }
}
