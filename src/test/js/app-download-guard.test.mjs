// 다운로드 버튼 중복 클릭 방어: 같은 항목의 다운로드가 진행 중이면
// 추가 호출은 서버 요청 없이 무시된다(리렌더로 버튼이 새로 만들어져도 동일).
// 완료 후에는 다시 다운로드할 수 있다.
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { dirname, join } from 'node:path';
import vm from 'node:vm';

const APP_JS = join(dirname(fileURLToPath(import.meta.url)),
  '../../main/resources/static/app.js');

function load() {
  const el = () => ({
    hidden: false, value: '', className: '', disabled: false, dataset: {},
    classList: { contains: () => false, add() {}, remove() {}, toggle() {} },
    addEventListener() {}, querySelectorAll: () => [], querySelector: () => el(),
    append() {}, replaceChildren() {}, setAttribute() {}, click() {},
    innerHTML: '', textContent: '',
  });
  const routes = new Map();
  const calls = [];
  const ctx = {
    document: { getElementById: el, createElement: el, addEventListener() {} },
    addEventListener() {},
    history: { pushState() {}, replaceState() {} },
    fetch: async (path) => {
      calls.push(path);
      let route = routes.get(path) ?? { status: 404, body: {} };
      if (route instanceof Promise) route = await route;
      return {
        status: route.status, ok: route.status >= 200 && route.status < 300,
        json: async () => route.body ?? {}, blob: async () => ({}),
        headers: new Map(),
      };
    },
    URL: { createObjectURL: () => 'blob:x', revokeObjectURL() {} },
    setTimeout, clearTimeout, console,
    location: { reload() {} },
  };
  vm.createContext(ctx);
  vm.runInContext(readFileSync(APP_JS, 'utf8'), ctx);
  return { ctx, routes, calls };
}

const deferred = () => {
  let resolve;
  const promise = new Promise((r) => { resolve = r; });
  return { promise, resolve };
};
const tick = () => new Promise((r) => setTimeout(r, 20));
const DL = '/api/orders/5/items/7/download';
const dlCalls = (calls) => calls.filter((c) => c.endsWith('/download')).length;

test('진행 중인 다운로드는 중복 호출을 무시한다', async () => {
  const { ctx, routes, calls } = load();
  const d = deferred();
  routes.set(DL, d.promise);

  const first = ctx.download('5', '7');
  await tick();
  const second = ctx.download('5', '7'); // 진행 중 → 즉시 무시
  await tick();

  assert.equal(dlCalls(calls), 1, '중복 호출은 fetch를 발생시키지 않는다');
  d.resolve({ status: 200, body: {} });
  await Promise.all([first, second]);
});

test('완료 후에는 다시 다운로드할 수 있다', async () => {
  const { ctx, routes, calls } = load();
  routes.set(DL, { status: 200, body: {} });
  routes.set('/api/orders/5', { status: 200, body: { items: [] } });

  await ctx.download('5', '7');
  await ctx.download('5', '7');

  assert.equal(dlCalls(calls), 2);
});

test('다른 항목의 다운로드는 진행 중이어도 막지 않는다', async () => {
  const { ctx, routes, calls } = load();
  const d = deferred();
  routes.set(DL, d.promise);
  routes.set('/api/orders/5/items/8/download', { status: 200, body: {} });

  const first = ctx.download('5', '7');
  await tick();
  await ctx.download('5', '8');

  assert.equal(dlCalls(calls), 2, '다른 항목은 독립적으로 진행');
  d.resolve({ status: 200, body: {} });
  await first;
});
