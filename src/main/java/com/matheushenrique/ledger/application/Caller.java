package com.matheushenrique.ledger.application;

import java.util.UUID;

/**
 * Cliente de API autenticado que fez a chamada. Contas e transferências pertencem a um cliente;
 * admin libera conta de sistema (depósito/saque), limites, bloqueio e conciliação.
 */
public record Caller(UUID clientId, String name, boolean admin) {}
