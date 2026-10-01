// 뒤로가기 방어: 로그인(앱 진입) 시 히스토리를 쌓고 popstate에서 다시 밀어
// 브라우저 뒤로가기가 앱 바깥(빈 화면)으로 나가지 않게 한다.
// 로그아웃 상태에서는 뒤로가기가 정상적으로 페이지를 떠난다.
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
  const listeners = new Map();
  let pushCount = 0;
  const ctx = {
    document: { getElementById: el, createElement: el, addEventListener() {} },
    addEventListener: (type, fn) => listeners.set(type, fn),
    history: { pushState() { pushCount++; }, replaceState() {} },
    fetch: async (path) => {
      const route = routes.get(path) ?? { status: 404, body: {} };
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
  return { ctx, routes, listeners, pushes: () => pushCount };
}

const tick = () => new Promise((r) => setTimeout(r, 20));

test('로그인 진입 시 히스토리 엔트리를 쌓는다', async () => {
  const { ctx, routes, pushes } = load();
  routes.set('/api/me', { status: 200, body: { username: 'buyer-a', roles: ['ROLE_BUYER'] } });
  routes.set('/api/orders', { status: 200, body: { orders: [] } });

  await ctx.boot();

  assert.equal(pushes(), 1, '앱 진입 시 pushState 1회');
});

test('로그인 중 뒤로가기는 다시 앱 안으로 밀어넣는다', async () => {
  const { ctx, routes, listeners, pushes } = load();
  routes.set('/api/me', { status: 200, body: { username: 'buyer-a', roles: ['ROLE_BUYER'] } });
  routes.set('/api/orders', { status: 200, body: { orders: [] } });
  await ctx.boot();
  const before = pushes();

  listeners.get('popstate')();

  assert.equal(pushes(), before + 1, 'pop된 만큼 다시 push — 앱 밖으로 안 나감');
});

test('미로그인 상태의 popstate는 히스토리를 다시 쌓지 않는다', async () => {
  const { ctx, routes, listeners, pushes } = load();
  routes.set('/api/me', { status: 401 });
  await ctx.boot();
  const before = pushes();

  listeners.get('popstate')();

  assert.equal(pushes(), before, '로그인 화면에서는 뒤로가기가 정상 동작');
});
