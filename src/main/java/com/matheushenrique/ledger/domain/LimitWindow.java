package com.matheushenrique.ledger.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Objects;
import java.util.Optional;

/**
 * Janelas de contagem dos limites, no fuso da instituição: o dia local (desde a meia-noite) e, se agora
 * for período noturno, a noite corrente (que começa num dia e termina no seguinte, como no Pix).
 */
public record LimitWindow(Instant dayStart, Instant nightStart) {

    public static LimitWindow at(Instant now, ZoneId zone, LocalTime nightStartsAt, LocalTime nightEndsAt) {
        Objects.requireNonNull(now, "now");
        ZonedDateTime local = now.atZone(zone);
        LocalDate today = local.toLocalDate();
        Instant dayStart = today.atStartOfDay(zone).toInstant();
        LocalTime time = local.toLocalTime();
        Instant nightStart = null;
        if (!time.isBefore(nightStartsAt)) {
            nightStart = today.atTime(nightStartsAt).atZone(zone).toInstant();
        } else if (time.isBefore(nightEndsAt)) {
            nightStart = today.minusDays(1).atTime(nightStartsAt).atZone(zone).toInstant();
        }
        return new LimitWindow(dayStart, nightStart);
    }

    public Optional<Instant> night() {
        return Optional.ofNullable(nightStart);
    }
}
