#!/usr/bin/env node
// Validação local do ledger-api: `./dev.sh validate` ou `.\dev.ps1 Validate`.
// Cria contas e lançamentos novos a cada execução; pode rodar várias vezes no mesmo banco.
import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { client, main } from './runner.mjs';

const SETTLEMENT = '00000000-0000-0000-0000-000000000001';
const run = randomUUID().slice(0, 8);

const flows = [
  {
    name: 'Saúde: aplicação, banco e conciliação do razão',
    async run({ anonymous }) {
      const { json } = await anonymous('GET', '/actuator/health');
      assert.equal(json.status, 'UP');
    },
  },
  {
    name: 'Contrato OpenAPI e Swagger UI públicos',
    async run({ anonymous }) {
      const { json } = await anonymous('GET', '/v3/api-docs');
      assert.ok(json.paths['/v1/transfers'], 'o contrato não traz /v1/transfers');
      await anonymous('GET', '/swagger-ui/index.html');
      return `${Object.keys(json.paths).length} rotas`;
    },
  },
  {
    name: 'Sem chave ou com chave errada: 401',
    async run({ anonymous }) {
      const { json } = await anonymous('GET', '/v1/reconciliation', { status: 401 });
      assert.equal(json.code, 'unauthorized');
      await anonymous('GET', '/v1/reconciliation', { status: 401, headers: { Authorization: 'Bearer lg_errada' } });
    },
  },
  {
    name: 'Abre duas contas e recusa CPF inválido',
    async run({ api, state }) {
      const refused = await api('POST', '/v1/accounts', { body: { holderName: 'Ana', document: '529.982.247-24' }, status: 422 });
      assert.equal(refused.json.code, 'invalid_document');
      const ana = await api('POST', '/v1/accounts', { body: { holderName: `Ana ${run}`, document: '529.982.247-25' }, status: 201 });
      const bia = await api('POST', '/v1/accounts', { body: { holderName: `Bia ${run}`, document: '11.222.333/0001-81' }, status: 201 });
      assert.equal(ana.json.balanceCents, 0);
      state.ana = ana.json.id;
      state.bia = bia.json.id;
    },
  },
  {
    name: 'Depósito em partida dobrada; lançamento que não fecha em zero é recusado',
    async run({ api, need, state }) {
      const entry = (credit) => ({
        description: 'Depósito',
        postings: [
          { accountId: SETTLEMENT, direction: 'DEBIT', amountCents: 10_000 },
          { accountId: need('ana'), direction: 'CREDIT', amountCents: credit },
        ],
      });
      const refused = await api('POST', '/v1/entries', { body: entry(9_999), status: 422 });
      assert.equal(refused.json.code, 'unbalanced_entry');
      await api('POST', '/v1/entries', { body: entry(10_000), status: 201 });
      assert.equal((await api('GET', `/v1/accounts/${need('ana')}`)).json.balanceCents, 10_000);
      state.deposited = true;
    },
  },
  {
    name: 'Transferência idempotente: repetir a chave não move o dinheiro duas vezes',
    async run({ api, need, state }) {
      need('deposited');
      const headers = { 'Idempotency-Key': `validate-${run}` };
      const body = { fromAccountId: need('ana'), toAccountId: need('bia'), amountCents: 2_500, description: 'Aluguel' };
      const first = await api('POST', '/v1/transfers', { headers, body, status: 201 });
      const again = await api('POST', '/v1/transfers', { headers, body, status: 200 });
      assert.equal(again.json.id, first.json.id);
      assert.equal(again.headers.get('idempotent-replayed'), 'true');
      const reused = await api('POST', '/v1/transfers', { headers, body: { ...body, amountCents: 1 }, status: 422 });
      assert.equal(reused.json.code, 'idempotency_key_reused');
      assert.equal((await api('GET', `/v1/accounts/${need('ana')}`)).json.balanceCents, 7_500);
      assert.equal((await api('GET', `/v1/accounts/${need('bia')}`)).json.balanceCents, 2_500);
      state.transfer = first.json;
    },
  },
  {
    name: 'Saldo insuficiente, limite estourado e conta bloqueada não movimentam',
    async run({ api, need }) {
      need('transfer');
      const refused = async (amountCents, code) => {
        const { json } = await api('POST', '/v1/transfers', {
          headers: { 'Idempotency-Key': `validate-${randomUUID()}` },
          body: { fromAccountId: need('ana'), toAccountId: need('bia'), amountCents, description: 'Recusada' },
          status: 422,
        });
        assert.equal(json.code, code);
      };
      await refused(50_000, 'insufficient_funds');
      await api('PUT', `/v1/accounts/${need('ana')}/limits`, { body: { dailyCents: 3_000, nightlyCents: 3_000 } });
      await refused(1_000, 'limit_exceeded');
      await api('POST', `/v1/accounts/${need('ana')}/block`);
      await refused(100, 'account_blocked');
      await api('POST', `/v1/accounts/${need('ana')}/unblock`);
      assert.equal((await api('GET', `/v1/accounts/${need('ana')}`)).json.balanceCents, 7_500);
    },
  },
  {
    name: 'Extrato paginado com o saldo após cada linha',
    async run({ api, need, save }) {
      need('transfer');
      const path = `/v1/accounts/${need('ana')}/statement`;
      const first = (await api('GET', `${path}?limit=1`)).json;
      const second = (await api('GET', `${path}?limit=1&cursor=${encodeURIComponent(first.nextCursor)}`)).json;
      const lines = [...first.lines, ...second.lines];
      assert.deepEqual(lines.map((line) => [line.direction, line.amountCents, line.balanceAfterCents]), [
        ['DEBIT', 2_500, 7_500],
        ['CREDIT', 10_000, 10_000],
      ]);
      save('extrato.json', JSON.stringify(lines, null, 2));
    },
  },
  {
    name: 'Estorno devolve o dinheiro, uma vez só',
    async run({ api, need }) {
      const path = `/v1/entries/${need('transfer').entryId}/reversal`;
      await api('POST', path, { status: 201 });
      assert.equal((await api('POST', path, { status: 409 })).json.code, 'already_reversed');
      assert.equal((await api('GET', `/v1/accounts/${need('ana')}`)).json.balanceCents, 10_000);
      assert.equal((await api('GET', `/v1/accounts/${need('bia')}`)).json.balanceCents, 0);
    },
  },
  {
    name: 'Conciliação do razão inteiro consistente',
    async run({ api, save }) {
      const { json } = await api('GET', '/v1/reconciliation');
      assert.equal(json.consistent, true);
      save('conciliacao.json', JSON.stringify(json, null, 2));
    },
  },
];

await main({
  service: 'ledger-api',
  defaults: { baseUrl: 'http://localhost:8060', key: 'lg_dev_matheus_123' },
  flows,
  makeContext: ({ baseUrl, key }) => ({
    anonymous: client(baseUrl),
    api: client(baseUrl, { Authorization: `Bearer ${key}` }),
  }),
});
