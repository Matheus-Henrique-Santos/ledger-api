package com.matheushenrique.ledger.application;

import java.time.Instant;
import java.time.LocalDate;

/** Porta de saída para os snapshots diários de saldo usados pelo extrato. */
public interface BalanceSnapshotRepository {

    /**
     * Fecha o dia: para cada conta com partidas novas lançadas antes de dayEnd, grava o saldo até a última delas.
     * Idempotente: rodar de novo no mesmo dia não grava nada. Devolve quantas contas ganharam snapshot.
     */
    int closeDay(LocalDate day, Instant dayEnd);
}
