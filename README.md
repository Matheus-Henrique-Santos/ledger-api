# ledger-api

[![CI](https://github.com/Matheus-Henrique-Santos/ledger-api/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/Matheus-Henrique-Santos/ledger-api/actions/workflows/ci.yml)

Razão contábil de contas digitais em **Java 25 + Spring Boot 4**: lançamentos em partida dobrada imutáveis, transferências idempotentes estilo Pix, concorrência segura sobre PostgreSQL e eventos publicados por outbox transacional.

**Status:** funcional e validado de ponta a ponta — fases A a H concluídas (roadmap abaixo). O CI roda a suíte completa contra PostgreSQL e Kafka reais (Testcontainers) e sobe a stack com o mesmo `./dev.sh` do PC para abrir contas, depositar, transferir e ler o evento publicado.

Para experimentar: `./dev.sh` (ou `.\dev.ps1` no Windows) e abra o Swagger UI em <http://localhost:8060/swagger-ui.html> com a chave de desenvolvimento `lg_dev_matheus_123` — detalhes em [Rodar localmente](#rodar-localmente) e exemplos prontos com `curl` em [API](#api).

## Por que este projeto

Sistemas de conta digital erram sempre nos mesmos lugares: dinheiro em `double`, saldo atualizado com `UPDATE saldo = saldo - x` sem trava, transferência duplicada quando o cliente repete a requisição, evento publicado mesmo quando a transação deu rollback. O ledger-api resolve cada um desses problemas de forma explícita e testada.

## Decisões de projeto

| Tema | Decisão |
|---|---|
| Dinheiro | Centavos em `long` (`Money`); centavo fracionado no JSON (`19.99`) é recusado com 400, nunca truncado; aritmética com `Math.*Exact` (estouro é erro, nunca dá a volta). `BigDecimal` só para taxas. |
| Razão | Partida dobrada: todo lançamento tem débitos = créditos. Lançamentos nunca sofrem `UPDATE`; estorno é um lançamento inverso. |
| Saldo | Soma dos lançamentos + snapshot diário para não varrer o histórico inteiro. |
| Concorrência | `SELECT … FOR UPDATE` nas contas envolvidas, sempre em ordem de id (sem deadlock entre A→B e B→A). |
| Idempotência | `Idempotency-Key` obrigatória em transferências e opcional em lançamentos: a mesma chave devolve o mesmo resultado (200 + `Idempotent-Replayed: true`); com corpo diferente, 422. |
| Eventos | Outbox na mesma transação do lançamento → Kafka. Evento existe se, e só se, a transferência foi confirmada. |
| Arquitetura | `api → application → domain`, com `infrastructure` como adaptador. O domínio não conhece Spring nem banco (regra verificada por ArchUnit no build). |
| Erros | RFC 9457 (`application/problem+json`). |

## Roadmap

| Fase | Conteúdo | Status |
|---|---|---|
| A | Fundação: Gradle, Spring Boot 4, Flyway, PostgreSQL 17, Testcontainers, ArchUnit, Docker, CI, scripts de dev | ✅ |
| B | Contas e lançamentos em partida dobrada | ✅ |
| C | Transferências com idempotência e teste de concorrência (50 threads, saldo nunca negativo) | ✅ |
| D | Limites diários e regra de Pix noturno configurável | ✅ |
| E | Outbox transacional + Kafka (KRaft no compose) | ✅ |
| F | Extrato paginado por cursor e conciliação (débitos = créditos) | ✅ |
| G | Segurança (chave de API multi-cliente, escopo admin), OpenAPI/Swagger UI | ✅ |
| H | Revisão final e validação ponta a ponta (revisões de domínio/segurança e de API/documentação, correções com teste de regressão) | ✅ |

## API

### Autenticação e multi-cliente

Toda rota `/v1/**` exige uma chave de API: `Authorization: Bearer lg_…`. Cada cliente (um banco, uma fintech, um app) só enxerga as próprias contas: conta, lançamento ou transferência de outro cliente responde **404**, como se não existisse. A `Idempotency-Key` é única **por cliente**: dois clientes podem usar a mesma chave sem colidir.

- Um cliente pode ter várias chaves, todas sobre as mesmas contas: o backoffice usa uma **admin** para depositar e o aplicativo, uma comum para abrir contas e transferir. `POST /v1/api-keys` emite, `GET` lista e `DELETE` revoga na hora.
- Só o hash SHA-256 da chave fica no banco (`api_keys`); a chave em claro aparece uma vez, na emissão.
- Em produção, a primeira chave sai de um comando no servidor, que cria o cliente, mostra a chave admin e encerra. Para um cliente que já existe, ele emite outra chave admin (útil se a única foi perdida):

  ```bash
  docker compose run --rm app --issue-admin-key="Banco Exemplo"
  ```
- Escopo **admin** libera o que é de backoffice: chaves de API, lançamento manual e estorno (`/v1/entries`, inclusive depósito/saque pela conta de sistema), `PUT /limits`, `block`/`unblock` e `/v1/reconciliation`. Sem ele: **403** `scope_required`. Entre contas de cliente, dinheiro só se move por `/v1/transfers`, onde valem limites e idempotência.
- `/actuator/health`, o contrato OpenAPI (`/v3/api-docs`) e a Swagger UI (`/swagger-ui.html`) são públicos; na Swagger UI, use **Authorize** com a chave.
- No ambiente local o compose liga `DEV_SEED=true` e cria o cliente **Matheus** (admin) com a chave `lg_dev_matheus_123`, impressa pelo `dev.sh`/`dev.ps1`. Em produção `DEV_SEED` fica desligado (padrão) e nada é criado. A chave só vale com o profile `dev` (`SPRING_PROFILES_ACTIVE=dev`, também ligado pelo compose): fora dele qualquer chave `lg_dev_…` responde 401 mesmo que exista no banco, e `DEV_SEED=true` sem o profile impede a aplicação de subir.

| Método | Rota | O que faz |
|---|---|---|
| `POST` | `/v1/accounts` | Abre conta de cliente (`holderName`, `document` CPF/CNPJ com ou sem máscara; CNPJ com letras aceito) |
| `GET` | `/v1/accounts/{id}` | Conta com saldo (`balanceCents` e `balance`) |
| `POST` | `/v1/transfers` | Transferência entre contas; exige `Idempotency-Key` |
| `GET` | `/v1/transfers/{id}` | Consulta uma transferência |
| `GET` | `/v1/accounts/{id}/limits` | Limites diário e noturno, quanto já saiu e quanto resta |
| `PUT` | `/v1/accounts/{id}/limits` | Define limites próprios (`dailyCents`, `nightlyCents`; noturno ≤ diário) |
| `POST` | `/v1/accounts/{id}/block` · `/unblock` | Bloqueia/desbloqueia a conta (bloqueada não movimenta) |
| `GET` | `/v1/accounts/{id}/statement?limit=&cursor=` | Extrato do mais recente ao mais antigo, com saldo após cada linha; `nextCursor` opaco para a próxima página |
| `GET` | `/v1/reconciliation` | Confere o razão inteiro (200 consistente, 409 se algo diverge) |
| `POST` | `/v1/entries` | Lançamento manual em partida dobrada (2+ partidas que fecham em zero) — admin; aceita `Idempotency-Key` |
| `GET` | `/v1/entries/{id}` | Consulta um lançamento |
| `POST` | `/v1/entries/{id}/reversal` | Estorna um lançamento (uma vez só; um estorno não pode ser estornado) — admin; estorno de transferência devolve o uso do limite do dia |
| `POST` | `/v1/api-keys` | Emite uma chave para o próprio cliente (`name`, `admin` opcional, padrão `false`); `apiKey` só aparece nesta resposta — admin |
| `GET` | `/v1/api-keys` | Chaves do cliente, inclusive as revogadas, sem o valor — admin |
| `DELETE` | `/v1/api-keys/{id}` | Revoga a chave na hora; a única admin ativa não pode ser revogada — admin |

A conta `00000000-0000-0000-0000-000000000001` é a **Liquidação** (conta de sistema): é a contrapartida de depósitos e pode ficar negativa.

```bash
AUTH='Authorization: Bearer lg_dev_matheus_123'

# abrir duas contas e guardar os ids (precisa do jq: sudo apt install jq)
ANA=$(curl -s localhost:8060/v1/accounts -H "$AUTH" -H 'Content-Type: application/json' \
  -d '{"holderName":"Ana","document":"529.982.247-25"}' | jq -r .id)
BIA=$(curl -s localhost:8060/v1/accounts -H "$AUTH" -H 'Content-Type: application/json' \
  -d '{"holderName":"Bia Comércio","document":"11.222.333/0001-81"}' | jq -r .id)

# depositar R$ 100,00 na Ana (débito na Liquidação, crédito na Ana; exige escopo admin)
curl -s localhost:8060/v1/entries -H "$AUTH" -H 'Content-Type: application/json' -d '{
  "description":"Depósito",
  "postings":[
    {"accountId":"00000000-0000-0000-0000-000000000001","direction":"DEBIT","amountCents":10000},
    {"accountId":"'"$ANA"'","direction":"CREDIT","amountCents":10000}]}'

# transferir R$ 25,00; repetir o mesmo comando devolve a mesma transferência (200 + Idempotent-Replayed: true)
curl -si localhost:8060/v1/transfers -H "$AUTH" -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: pix-2026-12-06-0001' \
  -d '{"fromAccountId":"'"$ANA"'","toAccountId":"'"$BIA"'","amountCents":2500,"description":"Aluguel"}'
```

No PowerShell, o mesmo fluxo com `Invoke-RestMethod` (sem jq):

```powershell
$H = @{ Authorization = 'Bearer lg_dev_matheus_123' }
$ana = Invoke-RestMethod -Method Post http://localhost:8060/v1/accounts -Headers $H -ContentType 'application/json' -Body '{"holderName":"Ana","document":"529.982.247-25"}'
$bia = Invoke-RestMethod -Method Post http://localhost:8060/v1/accounts -Headers $H -ContentType 'application/json' -Body '{"holderName":"Bia Comercio","document":"11.222.333/0001-81"}'
$deposito = @{ description = 'Deposito'; postings = @(
  @{ accountId = '00000000-0000-0000-0000-000000000001'; direction = 'DEBIT'; amountCents = 10000 },
  @{ accountId = $ana.id; direction = 'CREDIT'; amountCents = 10000 }) } | ConvertTo-Json -Depth 4
Invoke-RestMethod -Method Post http://localhost:8060/v1/entries -Headers $H -ContentType 'application/json' -Body $deposito
$pix = @{ fromAccountId = $ana.id; toAccountId = $bia.id; amountCents = 2500; description = 'Aluguel' } | ConvertTo-Json
Invoke-RestMethod -Method Post http://localhost:8060/v1/transfers -Headers ($H + @{ 'Idempotency-Key' = 'pix-2026-12-06-0001' }) -ContentType 'application/json' -Body $pix
```

**Formatos.** Valores entram e saem em centavos inteiros (`amountCents`, `balanceCents`…, `long`), sem ponto no JSON: `2500.0` também é recusado; onde há também um campo de exibição (`amount`), ele é uma string decimal com ponto e duas casas (`"25.00"`), nunca `number` de ponto flutuante. Datas são ISO-8601 em UTC com `Z` (`2026-12-06T20:15:00.123456Z`); limites diário/noturno e o dia do extrato são contados no fuso `America/Sao_Paulo`.

Erros seguem a RFC 9457 (`application/problem+json`) com um `code` estável, também nos erros de protocolo:

| HTTP | `code` |
|---|---|
| 401 | `unauthorized` (sem chave, ou chave inválida, inativa ou revogada) |
| 403 | `scope_required` (operação de backoffice sem escopo admin) |
| 400 | `validation_failed` (com `errors[]` por campo), `malformed_body`, `missing_header`, `invalid_parameter`, `invalid_idempotency_key` (8 a 64 caracteres: letras, números, `. _ : -`), `invalid_cursor`, `invalid_limit` (`limit` do extrato fora de 1–100); valores acima de R$ 1 trilhão por lançamento caem em `validation_failed` |
| 404 | `account_not_found`, `entry_not_found`, `transfer_not_found`, `api_key_not_found` |
| 409 | `already_reversed`, `conflict` (corrida que bateu numa constraint do banco; consulte e tente de novo) |
| 422 | `insufficient_funds`, `limit_exceeded`, `invalid_limits`, `unbalanced_entry`, `invalid_posting`, `invalid_document`, `account_blocked`, `idempotency_key_reused`, `not_reversible` (o lançamento já é um estorno), `amount_too_large` (soma de centavos que estouraria o limite), `last_admin_key` (única chave admin ativa) |

### Limites e Pix noturno

Transferências de contas de cliente respeitam dois limites, contados no fuso `America/Sao_Paulo`:

- **Diário** (padrão R$ 5.000,00): soma das saídas desde a meia-noite local.
- **Noturno** (padrão R$ 1.000,00): das 20:00 às 06:00, como a regra do Pix noturno do Banco Central. A janela cruza a meia-noite: às 02:00 contam as saídas desde as 20:00 da véspera.

Os limites são conferidos com a conta travada, então transferências simultâneas não estouram o teto. A janela é a do instante gravado na transferência: a que chega às 23:59 e espera a trava até 00:00 conta no dia em que chegou. Padrões, fuso e horário noturno ficam em `application.yml` (`ledger.limits.*`); cada conta pode ter limites próprios.

### Como a idempotência e a concorrência funcionam

1. A transferência grava a `Idempotency-Key` (índice único) **antes** de travar as contas. Dois pedidos simultâneos com a mesma chave: o segundo espera o primeiro terminar e devolve o mesmo resultado.
2. A mesma chave com outro conteúdo (valor, contas, descrição) é recusada: o pedido guarda um hash SHA-256 do conteúdo.
3. As contas envolvidas são travadas com `SELECT … FOR UPDATE` em ordem de id, então A→B e B→A ao mesmo tempo não geram deadlock.
4. Se uma regra falha (saldo insuficiente, conta bloqueada), a transação inteira volta, inclusive a chave: o cliente pode tentar de novo com a mesma chave.
5. No banco, lançamentos e partidas não aceitam `UPDATE`/`DELETE`, e um gatilho adiado confere no `COMMIT` que cada lançamento fecha em zero, mesmo para quem escreve direto no SQL.
6. Dono da conta é conferido **antes** de travar: conta de outro cliente responde 404 sem segurar (nem esperar) a trava dela.
7. Saldo é **materializado** em `account_balances` (saldo + `version`): um gatilho atualiza a linha na mesma transação de cada partida, então consultar saldo é O(1) e nada grava partida sem mexer no saldo. `UPDATE`/`DELETE` direto nessa tabela é recusado; a conciliação ainda soma as partidas e derruba o health se divergir.
8. Extrato: `balanceAfterCents` parte do **snapshot diário** mais próximo (`daily_balances`, fechado às 00:05 de SP por job idempotente) e soma só as partidas desde ele, em vez do histórico inteiro.
9. Ordem do extrato: `postings.seq` vem de uma sequência global; como toda partida de uma conta entra com a conta travada, **por conta** o `seq` cresce na ordem dos `COMMIT`s.

## Conciliação

`GET /v1/reconciliation` e um job agendado (a cada 5 min) conferem:

- soma de todas as partidas = 0 (débitos = créditos no razão inteiro);
- nenhum lançamento desbalanceado ou com menos de duas partidas;
- nenhum lançamento sem partidas;
- toda transferência tem débito na origem e crédito no destino com o mesmo valor;
- o saldo materializado de cada conta (`account_balances`) é igual à soma das partidas dela (`mismatchedBalances`).

O último resultado do job aparece em `/actuator/health` como componente `ledger` (DOWN se algo diverge) e divergências vão para o log como erro.

## Eventos (outbox + Kafka)

Cada transferência confirmada grava um evento `TransferCompleted` na tabela `outbox_events` **na mesma transação** do lançamento: se a transferência volta, o evento não existe; replay idempotente e transferência recusada não geram evento.

Um relay agendado publica os pendentes no tópico `ledger.transfers`:

- um relay publica por vez, sob trava consultiva do PostgreSQL: com várias instâncias, as outras esperam o próximo ciclo em vez de trocar a ordem dos eventos;
- chave da mensagem = conta de origem, e o próximo evento da mesma chave só sai depois do ack do anterior, então os eventos de uma conta chegam em ordem na mesma partição;
- produtor idempotente com `acks=all`; `published_at` só é gravado depois do ack do broker;
- headers `event-id`, `event-type` e `traceparent` (o rastreio W3C do pedido que gerou o evento, quando houver). A entrega é **at-least-once**: se o processo cair entre o ack e o `COMMIT`, o evento sai de novo, e o consumidor deduplica pelo `event-id`.
- eventos de contas diferentes são disparados juntos e os acks são esperados depois (uma conta lenta não serializa as demais);
- **broker fora** (timeout, erro retentável): o evento continua pendente sem gastar tentativas, o lote para ali e tudo sai quando o Kafka volta — a transação de negócio nunca espera o Kafka;
- **evento venenoso** (recusa definitiva, ex.: maior que o limite do broker): cada falha conta uma tentativa e os próximos da mesma conta esperam; depois de `ledger.outbox.max-attempts` (padrão 10) ele recebe `failed_at`, sai da fila com o motivo em `last_error` e libera os seguintes; as outras contas não esperam;
- um lote dura no máximo cerca de 30 s e, se a máquina cair no meio dele, o banco encerra a sessão em 180 s e outra instância assume;
- publicados há mais de `ledger.outbox.retention-days` (padrão 7) são apagados em lotes de 1.000 a cada hora.

```json
{"eventId":"…","type":"TransferCompleted","transferId":"…","entryId":"…","fromAccountId":"…","toAccountId":"…","amountCents":2500,"occurredAt":"2026-12-06T20:15:00.123456Z"}
```

Estornos geram `EntryReversed` na mesma transação. Se o lançamento estornado era de uma transferência, o evento traz o `transferId` e usa a mesma chave de partição (conta de origem) do `TransferCompleted`, então no tópico o estorno nunca chega antes da transferência:

```json
{"eventId":"…","type":"EntryReversed","entryId":"…","reversalOf":"…","transferId":"…","occurredAt":"…"}
```

Para ver os eventos localmente:

```bash
docker compose exec kafka /opt/kafka/bin/kafka-console-consumer.sh \
  --bootstrap-server kafka:9092 --topic ledger.transfers --from-beginning
```

## Observabilidade

- **Rastreio W3C.** Um `traceparent` recebido no pedido é continuado (Micrometer Tracing com a ponte do OpenTelemetry, só para propagar: nenhum span é exportado); sem ele, a API abre um trace novo. Toda linha de log escrita durante o pedido leva `[trace_id=… span_id=…]`, e o evento do outbox guarda o `traceparent` e o repassa no header da mensagem do Kafka, para o consumidor seguir o mesmo trace.
- **Saúde.** `/livez` e `/readyz` (banco incluído) ficam sempre na porta da API; `/actuator/health` também, enquanto o actuator estiver nela.
- **Métricas (desligadas por padrão).** Com o profile `metrics` (`SPRING_PROFILES_ACTIVE=dev,metrics`, por exemplo), o actuator vai para a porta de gestão `METRICS_PORT` (padrão 9464) com `/actuator/prometheus`. Essa porta não pede chave (só saúde, info e Prometheus passam; qualquer outro endpoint é recusado): deixe-a só na rede interna, como o `/metrics` dos outros serviços. Sem o profile, não há métricas expostas em lugar nenhum. `./dev.sh validate` confere `/actuator/health` (componente `ledger` da conciliação) e por isso roda no profile padrão do compose, sem `metrics`.

| Métrica | O que mede |
|---|---|
| `ledger_operations_total{operation, result}` | transferências, lançamentos manuais e estornos: `posted`, `replayed` ou o código do erro (`insufficient_funds`, `limit_exceeded`…) |
| `http_server_requests_seconds` | latência por rota, com o modelo da rota (`/v1/transfers/{id}`), nunca o id |
| `ledger_outbox_events{state="pending\|failed"}`, `ledger_outbox_oldest_pending_seconds`, `ledger_outbox_queue_up` | fila do outbox, lida por um agendamento a cada 5 s (nunca no scrape), com statement_timeout de 1,5 s; `queue_up` 0 quando a leitura falha ou passa de 30 s |
| `ledger_outbox_publish_total{result}` | envios ao Kafka: `published`, `transient_error`, `permanent_error`, `poisoned` |

Nenhum rótulo leva conta, cliente, chave ou valor.

## Stack

Java 25 · Spring Boot 4.2 (Web MVC, JDBC, Actuator, Kafka) · Micrometer (Prometheus e Tracing) · Flyway · PostgreSQL 17 · Apache Kafka 4.1 (KRaft) · JUnit 5 · Testcontainers · ArchUnit · Gradle (Kotlin DSL) · Docker Compose · GitHub Actions.

## Rodar localmente

Pré-requisito: **Docker** (Docker Desktop com WSL2 no Windows, ou Docker Engine no Linux). Não é preciso ter Java instalado: o build acontece dentro do container.

**Windows (PowerShell):**

```powershell
git clone https://github.com/Matheus-Henrique-Santos/ledger-api.git
cd ledger-api
.\dev.ps1                 # sobe; também: -Acao Status | Logs | Down | Reset | Validate
```

Se o PowerShell bloquear scripts: `powershell -ExecutionPolicy Bypass -File .\dev.ps1`. Funciona no Windows PowerShell 5.1 (o que vem no Windows 10/11) e no PowerShell 7.x — o CI roda o script e os testes dele nas duas versões num Windows de verdade (workflow `dev.ps1 no Windows`); `.\dev.ps1 -Acao Help` lista os comandos. Nos exemplos com `curl`, use `curl.exe` no PowerShell: lá `curl` é apelido do `Invoke-WebRequest` e aceita outros parâmetros.

**WSL / Linux:**

```bash
git clone https://github.com/Matheus-Henrique-Santos/ledger-api.git ~/ledger-api
cd ~/ledger-api
./dev.sh                  # sobe; também: status | logs | down | reset | validate
```

O script confere o Docker, cria o `.env`, recusa porta ocupada com mensagem clara, sobe a stack e espera o healthcheck.

| Serviço | Endereço |
|---|---|
| API (saúde) | http://localhost:8060/actuator/health |
| Swagger UI | http://localhost:8060/swagger-ui.html |
| Chave de API (usuário **Matheus**, admin) | `lg_dev_matheus_123` (`DEV_API_KEY` no `.env`) |
| PostgreSQL | `localhost:5460`, banco/usuário/senha `ledger` |
| Kafka | só na rede do compose (`kafka:9092`), tópico `ledger.transfers` |

As portas ficam presas a `127.0.0.1` e podem ser trocadas no `.env`.

### Validar no seu PC

Um comando sobe a stack (se ainda não estiver no ar) e percorre a API como um cliente faria: contas (CPF inválido recusado), depósito em partida dobrada, transferência idempotente, saldo insuficiente, limite, conta bloqueada, extrato paginado, estorno único e conciliação do razão. Cria contas novas a cada execução e pode rodar várias vezes no mesmo banco.

```bash
./dev.sh validate          # WSL / Linux
```

```powershell
.\dev.ps1 Validate         # Windows (PowerShell 5.1 ou 7)
```

Precisa do **Node.js 20+** (Windows: `winget install OpenJS.NodeJS.LTS`; WSL: `nvm install --lts`), sem instalar pacote nenhum. Cada fluxo sai com ✓ ou ✗ e o motivo, e no fim vem o resumo:

```text
Validação: 10/10 fluxos ok
Relatório: validacao/2026-12-17_2105/relatorio.md
```

A pasta `validacao/<data>/` (fora do Git) guarda `relatorio.md`, `resultado.json`, `extrato.json` e `conciliacao.json`. O código de saída é diferente de 0 se algum fluxo falhar. O CI roda os dois scripts a cada mudança.

## Testes

```bash
./gradlew build    # requer JDK 25 e Docker (Testcontainers sobe um PostgreSQL 17 real)
```

- `MoneyTest`: conversão de texto sem ponto flutuante, aritmética exata e estouro.
- `ArchitectureTest`: domínio livre de framework e camadas apontando para dentro.
- `DocumentTest`, `JournalEntryTest`, `TransferTest`: CPF/CNPJ, partida dobrada, estorno, saldo de cliente nunca negativo.
- `LedgerApplicationIT`: aplicação sobe contra PostgreSQL real, migrations aplicadas, readiness inclui o banco, 404 em `problem+json`.
- `LedgerFlowIT`: depósito, transferência, estorno (e estorno repetido → 409), e o banco recusando `UPDATE` e lançamento desbalanceado feito direto no SQL.
- `LimitWindowTest`, `TransferLimitsIT`: janelas do dia e da noite (20:00/06:00, virada da meia-noite, dia local ≠ dia UTC) com relógio controlável; 20 transferências simultâneas de R$ 600,00 com limite de R$ 5.000,00 → exatamente 8 passam; limites próprios e conta bloqueada; transferência que espera a trava na virada da meia-noite conta no dia em que chegou.
- `StatementReconciliationIT`: 25 lançamentos em páginas de 10 → 10/10/5 sem repetição nem buraco e saldo após cada linha correto; cursor inválido → 400; lançamento forjado sem partidas → conciliação 409 e health `ledger` DOWN.
- `MaterializedBalanceIT`: 1.000 lançamentos aleatórios (2 e 3 partidas, com recusas por saldo) → saldo materializado = soma das partidas em todas as contas e `version` = nº de partidas; `UPDATE`/`DELETE` direto em `account_balances` recusado; divergência forçada → conciliação acusa e health DOWN; conta de outro cliente travada por outra transação → 404 imediato, sem esperar a trava.
- `DailyBalanceSnapshotIT`: fechamento pelo dia local de SP (23:30 entra no dia, 00:10 fica para o seguinte), rodar 2x não duplica, conta parada não ganha snapshot novo, e o extrato paginado bate linha a linha com o saldo recalculado do zero, inclusive na partida exata do snapshot.
- `OutboxKafkaIT`: Kafka real via Testcontainers; 4 transferências confirmadas → exatamente 4 mensagens com `event-id` distintos, nenhuma para o replay nem para a recusada, outbox zerado. Evento de 1,2 MB vira venenoso em 3 tentativas sem impedir a transferência seguinte de sair; publicados há 8 dias são apagados e os de 6 dias ficam. Com outra instância publicando, ou com a transferência presa em outra transação, o estorno espera e chega depois dela.
- `TransferConcurrencyIT`: 50 saques simultâneos de R$ 1,00 numa conta com R$ 10,00 → exatamente 10 passam e o saldo termina em zero; 40 transferências cruzadas A↔B sem deadlock; 20 pedidos simultâneos com a mesma chave → uma transferência só.

O CI roda os testes, valida os scripts (ShellCheck e PSScriptAnalyzer) e executa `./dev.sh` de verdade, como no PC: abre contas, deposita, transfere (e repete a mesma chave) por HTTP e lê o evento publicado no Kafka.

## Estrutura

```
src/main/java/com/matheushenrique/ledger
├── api             # HTTP: controllers, DTOs, erros
├── application     # casos de uso
├── domain          # regras puras (Money, lançamentos, contas)
└── infrastructure  # PostgreSQL, outbox e relay para o Kafka
```

## Licença

MIT
