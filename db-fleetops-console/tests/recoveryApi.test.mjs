import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import ts from 'typescript';

async function apiWith(http) {
  const source = (await readFile(new URL('../src/api/recoveryApi.ts', import.meta.url), 'utf8'))
    .replace(/import \{ http \} from ['"]\.\/http['"];?/, 'const http = globalThis.__recoveryTestHttp;');
  globalThis.__recoveryTestHttp = http;
  const code = ts.transpileModule(source, { compilerOptions: { target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.ESNext } }).outputText;
  return import(`data:text/javascript;base64,${Buffer.from(code).toString('base64')}#${Math.random()}`);
}
const pending = { data: { preparationId: 1, status: 'PENDING' } };
const neverUntilAborted = config => new Promise((resolve, reject) => {
  config.signal.addEventListener('abort', () => reject(config.signal.reason), { once: true });
});

test('already aborted preparation never starts an HTTP request', async () => {
  let calls = 0;
  const api = await apiWith({ post: () => { calls++; return pending; } });
  const controller = new AbortController(); controller.abort();
  await assert.rejects(api.startRecoveryCatalogPreparation(1, { signal: controller.signal }));
  assert.equal(calls, 0);
});
test('abort cancels the initial preparation HTTP request', async () => {
  let config;
  const api = await apiWith({ post: (_url, _body, options) => { config = options; return neverUntilAborted(options); } });
  const controller = new AbortController();
  const result = api.startRecoveryCatalogPreparation(1, { signal: controller.signal });
  controller.abort();
  await assert.rejects(result);
  assert.equal(config.signal.aborted, true);
});
test('abort during polling delay does not send a follow-up request', async () => {
  let gets = 0;
  const api = await apiWith({ post: async () => pending, get: () => { gets++; return pending; } });
  const controller = new AbortController();
  const result = api.startRecoveryCatalogPreparation(1, { signal: controller.signal });
  await new Promise(resolve => setImmediate(resolve));
  controller.abort();
  await assert.rejects(result);
  assert.equal(gets, 0);
});
test('total deadline also bounds a stalled initial HTTP call', async () => {
  const api = await apiWith({ post: (_url, _body, options) => neverUntilAborted(options) });
  await assert.rejects(api.startRecoveryCatalogPreparation(1, { timeoutMs: 10 }), /시간|timed out/i);
});
test('polling passes cancellation to in-flight status HTTP calls', async t => {
  let getConfig;
  const api = await apiWith({ post: async () => pending, get: (_url, options) => { getConfig = options; return neverUntilAborted(options); } });
  t.mock.timers.enable({ apis: ['setTimeout'] });
  const controller = new AbortController();
  const result = api.startRecoveryCatalogPreparation(1, { signal: controller.signal });
  await new Promise(resolve => setImmediate(resolve));
  t.mock.timers.tick(1500);
  await new Promise(resolve => setImmediate(resolve));
  controller.abort();
  await assert.rejects(result);
  assert.equal(getConfig.signal.aborted, true);
});
test('successful preparation returns result and failed preparation surfaces its message', async () => {
  const api = await apiWith({ post: async () => ({ data: { status: 'SUCCEEDED', result: { available: true } } }) });
  assert.deepEqual(await api.startRecoveryCatalogPreparation(1), { available: true });
  const failed = await apiWith({ post: async () => ({ data: { status: 'FAILED', message: 'agent unavailable' } }) });
  await assert.rejects(failed.startRecoveryCatalogPreparation(1), /agent unavailable/);
});

test('a preparation that stays pending stops at the total deadline', async t => {
  let gets = 0;
  const api = await apiWith({ post: async () => pending, get: async () => { gets++; return pending; } });
  t.mock.timers.enable({ apis: ['setTimeout'] });
  const result = api.startRecoveryCatalogPreparation(1, { timeoutMs: 3000 });
  const rejected = assert.rejects(result, /시간/);
  await new Promise(resolve => setImmediate(resolve));
  t.mock.timers.tick(1500);
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(gets, 1);
  t.mock.timers.tick(1500);
  await rejected;
  assert.equal(gets, 1);
});

test('preview preserves the request body and shares bounded preparation behavior', async () => {
  let posted;
  const api = await apiWith({ post: async (url, body) => { posted = { url, body }; return pending; } });
  const input = { purpose: 'INSPECT', incidentAt: '2026-12-01T00:00:00Z', requestId: '', excludedTransactions: [] };
  await assert.rejects(api.previewRecovery(3, input, { timeoutMs: 10 }), /시간/);
  assert.equal(posted.url, '/api/v1/database-instances/3/recoveries/preview');
  assert.deepEqual(posted.body, input);
});
