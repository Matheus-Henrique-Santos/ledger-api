package com.matheushenrique.ledger.application;

import com.matheushenrique.ledger.domain.TransferLimits;
import java.time.LocalTime;
import java.time.ZoneId;

/** Fuso da instituição, horário noturno e limites padrão (contas sem limite próprio). */
public record LimitSettings(ZoneId zone, LocalTime nightStartsAt, LocalTime nightEndsAt, TransferLimits defaults) {}
