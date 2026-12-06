package com.matheushenrique.ledger.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class LimitWindowTest {

    private static final ZoneId SP = ZoneId.of("America/Sao_Paulo");
    private static final LocalTime NIGHT = LocalTime.of(20, 0);
    private static final LocalTime MORNING = LocalTime.of(6, 0);

    private static LimitWindow at(String isoOffsetDateTime) {
        return LimitWindow.at(Instant.parse(isoOffsetDateTime), SP, NIGHT, MORNING);
    }

    @ParameterizedTest
    @CsvSource({
        // agora (UTC)              , início do dia local      , início da noite (vazio = dia)
        "2026-12-06T22:59:59Z, 2026-12-06T03:00:00Z, ",
        "2026-12-06T23:00:00Z, 2026-12-06T03:00:00Z, 2026-12-06T23:00:00Z",
        "2026-12-07T02:30:00Z, 2026-12-06T03:00:00Z, 2026-12-06T23:00:00Z",
        "2026-12-07T03:30:00Z, 2026-12-07T03:00:00Z, 2026-12-06T23:00:00Z",
        "2026-12-07T08:59:59Z, 2026-12-07T03:00:00Z, 2026-12-06T23:00:00Z",
        "2026-12-07T09:00:00Z, 2026-12-07T03:00:00Z, "
    })
    void windowsFollowLocalTimeAndNightCrossesMidnight(String now, String dayStart, String nightStart) {
        LimitWindow window = at(now);
        assertThat(window.dayStart()).isEqualTo(Instant.parse(dayStart));
        if (nightStart == null) {
            assertThat(window.night()).isEmpty();
        } else {
            assertThat(window.night()).contains(Instant.parse(nightStart));
        }
    }

    @Test
    void limitsCheckDailyAndNightlyWindows() {
        TransferLimits limits = new TransferLimits(Money.ofCents(500_000), Money.ofCents(100_000));

        limits.ensureAllows(Money.ofCents(100_000), Money.ofCents(400_000), null);
        limits.ensureAllows(Money.ofCents(40_000), Money.ofCents(60_000), Money.ofCents(60_000));
        assertThatThrownBy(() -> limits.ensureAllows(Money.ofCents(1), Money.ofCents(500_000), null))
            .hasMessageContaining("limite diário").hasMessageContaining("disponível R$ 0.00");
        assertThatThrownBy(() -> limits.ensureAllows(Money.ofCents(40_001), Money.ofCents(60_000), Money.ofCents(60_000)))
            .hasMessageContaining("limite noturno").hasMessageContaining("disponível R$ 400.00");
    }

    @Test
    void nightlyCannotExceedDaily() {
        assertThatThrownBy(() -> new TransferLimits(Money.ofCents(100), Money.ofCents(101)))
            .isInstanceOf(LedgerRuleViolation.class)
            .hasMessageContaining("noturno");
        assertThatThrownBy(() -> new TransferLimits(Money.ZERO, Money.ZERO)).isInstanceOf(LedgerRuleViolation.class);
    }
}
