import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import ts from 'typescript';

// Vue 생명주기와 HTTP 경계에 간단한 대역을 두고 실제 setup 스크립트를 실행합니다.
async function mountPage(overrides = {}) {
  const hooks = {};
  const dependencies = {
    ref: value => ({ value }), computed: getter => ({ get value() { return getter(); } }),
    watch: () => {}, onMounted: callback => { hooks.mount = callback; }, onUnmounted: callback => { hooks.unmount = callback; },
    useRoute: () => ({ params: { databaseId: '1' }, query: {} }),
    useRouter: () => ({ replace: async () => {} }),
    defineProps: () => ({}), withDefaults: (props, defaults) => ({ ...defaults, ...props }),
    getApiErrorMessage: error => error.message,
    getDatabaseInstance: async () => ({ name: 'test database' }),
    ...overrides,
  };
  globalThis.__recoveryPageDependencies = dependencies;
  let source = (await readFile(new URL('../src/pages/RecoveryPage.vue', import.meta.url), 'utf8')).split('<script setup lang="ts">')[1].split('</script>')[0];
  source = source.replace(/^import .*;\n/gm, '');
  source = `const { ${Object.keys(dependencies).join(',')} } = globalThis.__recoveryPageDependencies;\n${source}\nexport { catalog, plan, run, error, incidentAt, confirmed, preview, execute };`;
  const code = ts.transpileModule(source, { compilerOptions: { target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.ESNext } }).outputText;
  const state = await import(`data:text/javascript;base64,${Buffer.from(code).toString('base64')}#${Math.random()}`);
  return { ...hooks, state };
}
function deferred() {
  let resolve;
  const promise = new Promise(done => { resolve = done; });
  return { promise, resolve };
}
test('unmount aborts catalog preparation and ignores a late successful response', async () => {
  const catalog = deferred(); let signal;
  const page = await mountPage({ startRecoveryCatalogPreparation: (_id, options) => { signal = options.signal; return catalog.promise; } });
  const mounted = page.mount();
  await new Promise(resolve => setImmediate(resolve));
  page.unmount();
  assert.equal(signal.aborted, true);
  catalog.resolve({ available: true, rangeTo: '2026-12-01T00:00:00Z' });
  await mounted;
  assert.equal(page.state.catalog.value, null);
  assert.equal(page.state.incidentAt.value, '');
});
test('unmount while loading inventory prevents starting catalog preparation', async () => {
  const inventory = deferred(); let catalogCalls = 0;
  const page = await mountPage({ getDatabaseInstance: () => inventory.promise, startRecoveryCatalogPreparation: () => { catalogCalls++; } });
  const mounted = page.mount(); page.unmount();
  inventory.resolve({ name: 'late database' }); await mounted;
  assert.equal(catalogCalls, 0);
});
test('unmount during preview prevents late plan and confirmation changes', async () => {
  const preview = deferred(); let signal;
  const page = await mountPage({ previewRecovery: (_id, _input, options) => { signal = options.signal; return preview.promise; } });
  page.state.incidentAt.value = '2026-12-01T00:00:00Z';
  page.state.confirmed.value = true;
  const result = page.state.preview(); page.unmount();
  assert.equal(signal.aborted, true);
  preview.resolve({ purpose: 'INSPECT' }); await result;
  assert.equal(page.state.plan.value, null);
  assert.equal(page.state.confirmed.value, true);
});
test('unmount after creating a run prevents navigation and execution requests', async () => {
  const creation = deferred(); let navigations = 0; let executions = 0;
  const page = await mountPage({
    createRecovery: () => creation.promise,
    useRouter: () => ({ replace: async () => { navigations++; } }),
    recoveryAction: () => { executions++; },
  });
  page.state.incidentAt.value = '2026-12-01T00:00:00Z';
  page.state.plan.value = { approvalToken: 'token' }; page.state.confirmed.value = true;
  const result = page.state.execute(); page.unmount();
  creation.resolve({ id: 3 }); await result;
  assert.equal(page.state.run.value, null);
  assert.equal(navigations, 0); assert.equal(executions, 0);
});
