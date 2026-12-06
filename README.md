# ledger-api

Razão contábil de contas digitais em **Java 25 + Spring Boot 4**: lançamentos em partida dobrada imutáveis, transferências idempotentes estilo Pix, concorrência segura sobre PostgreSQL e eventos publicados por outbox transacional.

> Status: **em construção** — fase A (fundação) entregue. O roadmap abaixo mostra o que já existe e o que vem.

## Por que este projeto

Sistemas de conta digital erram sempre nos mesmos lugares: dinheiro em `double`, saldo atualizado com `UPDATE saldo = saldo - x` sem trava, transferência duplicada quando o cliente repete a requisição, evento publicado mesmo quando a transação deu rollback. O ledger-api resolve cada um desses problemas de forma explícita e testada.

## Decisões de projeto

| Tema | Decisão |
|---|---|
| Dinheiro | Centavos em `long` (`Money`), aritmética com `Math.*Exact` (estouro é erro, nunca dá a volta). `BigDecimal` só para taxas. |
| Razão | Partida dobrada: todo lançamento tem débitos = créditos. Lançamentos nunca sofrem `UPDATE`; estorno é um lançamento inverso. |
| Saldo | Soma dos lançamentos + snapshot diário para não varrer o histórico inteiro. |
| Concorrência | `SELECT … FOR UPDATE` nas contas envolvidas, sempre em ordem de id (sem deadlock entre A→B e B→A). |
| Idempotência | `Idempotency-Key` obrigatória em transferências: a mesma chave devolve a mesma transferência. |
| Eventos | Outbox na mesma transação do lançamento → Kafka. Evento existe se, e só se, a transferência foi confirmada. |
| Arquitetura | `api → application → domain`, com `infrastructure` como adaptador. O domínio não conhece Spring nem banco (regra verificada por ArchUnit no build). |
| Erros | RFC 9457 (`application/problem+json`). |

## Roadmap

| Fase | Conteúdo | Status |
|---|---|---|
| A | Fundação: Gradle, Spring Boot 4, Flyway, PostgreSQL 17, Testcontainers, ArchUnit, Docker, CI, scripts de dev | ✅ |
| B | Contas e lançamentos em partida dobrada | ⏳ |
| C | Transferências com idempotência e teste de concorrência (50 threads, saldo nunca negativo) | ⏳ |
| D | Limites diários e regra de Pix noturno configurável | ⏳ |
| E | Outbox transacional + Kafka (Redpanda no compose) | ⏳ |
| F | Extrato paginado por cursor e conciliação (débitos = créditos) | ⏳ |
| G | Segurança (chave de API), OpenAPI/Swagger UI | ⏳ |
| H | Revisão final e validação ponta a ponta | ⏳ |

## Stack

Java 25 · Spring Boot 4.2 (Web MVC, Data JDBC, Actuator) · Flyway · PostgreSQL 17 · JUnit 5 · Testcontainers · ArchUnit · Gradle (Kotlin DSL) · Docker Compose · GitHub Actions.

## Rodar localmente

Pré-requisito: **Docker** (Docker Desktop com WSL2 no Windows, ou Docker Engine no Linux). Não é preciso ter Java instalado: o build acontece dentro do container.

**Windows (PowerShell):**

```powershell
git clone https://github.com/Matheus-Henrique-Santos/ledger-api.git
cd ledger-api
.\dev.ps1                 # sobe; também: -Acao Status | Logs | Down | Reset
```

**WSL / Linux:**

```bash
git clone https://github.com/Matheus-Henrique-Santos/ledger-api.git ~/ledger-api
cd ~/ledger-api
./dev.sh                  # sobe; também: status | logs | down | reset
```

O script confere o Docker, cria o `.env`, recusa porta ocupada com mensagem clara, sobe a stack e espera o healthcheck.

| Serviço | Endereço |
|---|---|
| API (saúde) | http://localhost:8060/actuator/health |
| PostgreSQL | `localhost:5460`, banco/usuário/senha `ledger` |

As portas ficam presas a `127.0.0.1` e podem ser trocadas no `.env`.

## Testes

```bash
./gradlew build    # requer JDK 25 e Docker (Testcontainers sobe um PostgreSQL 17 real)
```

- `MoneyTest`: conversão de texto sem ponto flutuante, aritmética exata e estouro.
- `ArchitectureTest`: domínio livre de framework e camadas apontando para dentro.
- `LedgerApplicationIT`: aplicação sobe contra PostgreSQL real, migrations aplicadas, readiness inclui o banco, 404 em `problem+json`.

O CI roda os testes, valida os scripts (ShellCheck e PSScriptAnalyzer) e executa `./dev.sh` de verdade, como no PC.

## Estrutura

```
src/main/java/com/matheushenrique/ledger
├── api             # HTTP: controllers, DTOs, erros
├── application     # casos de uso
├── domain          # regras puras (Money, lançamentos, contas)
└── infrastructure  # PostgreSQL, outbox, Kafka
```

## Licença

MIT
