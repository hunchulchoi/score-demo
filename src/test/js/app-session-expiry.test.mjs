// seq27: /api/** 401 → 사용자 상태 초기화 + 로그인 화면 전환 + 인페이지 안내.
// app.js를 vm 컨텍스트에서 실행하고 fetch·DOM을 스텁해 실제 흐름을 검증한다.
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { dirname, join } from 'node:path';
import vm from 'node:vm';

const APP_JS = join(dirname(fileURLToPath(import.meta.url)),
  '../../main/resources/static/app.js');

function makeElement(id = '') {
  const el = {
    id,
    hidden: false,
    value: '',
    className: '',
    disabled: false,
    dataset: {},
    children: [],
    _listeners: {},
    addEventListener(type, fn) { (this._listeners[type] ??= []).push(fn); },
    querySelectorAll() { return []; },
    querySelector() { return makeElement(); },
    append(...nodes) { this.children.push(...nodes); },
    replaceChildren(...nodes) { this.children = [...nodes]; },
    setAttribute() {},
    focus() {},
    click() {},
  };
  // 실 DOM 의미에 맞게: textContent 설정은 innerHTML·자식을 소거하고
  // innerHTML 설정은 자식을 소거한다.
  let _text = '', _html = '';
  Object.defineProperty(el, 'textContent', {
    get: () => _text,
    set(v) { _text = v; _html = ''; el.children = []; },
  });
  Object.defineProperty(el, 'innerHTML', {
    get: () => _html,
    set(v) { _html = v; _text = ''; el.children = []; },
  });
  return el;
}

function deferred() {
  let resolve;
  const promise = new Promise((r) => { resolve = r; });
  return { promise, resolve };
}

function makeHarness() {
  const elements = new Map();
  const get = (id) => {
    if (!elements.has(id)) elements.set(id, makeElement(id));
    return elements.get(id);
  };

  // fetch 응답 프로그래머블 — path별 {status, body}
  const routes = new Map();
  const calls = [];
  const fetchStub = async (path) => {
    calls.push(path);
    let route = routes.get(path) ?? { status: 404, body: {} };
    if (route instanceof Promise) route = await route;
    return {
      status: route.status,
      ok: route.status >= 200 && route.status < 300,
      json: async () => route.body ?? {},
      blob: async () => ({}),
    };
  };

  const ctx = {
    document: {
      getElementById: get,
      createElement: () => makeElement(),
      addEventListener() {},
    },
    addEventListener() {},
    history: { pushState() {}, replaceState() {} },
    fetch: fetchStub,
    URL: { createObjectURL: () => 'blob:x', revokeObjectURL() {} },
    setTimeout,
    clearTimeout,
    console,
    location: { reload() { this.reloaded = true; } },
  };
  vm.createContext(ctx);
  vm.runInContext(readFileSync(APP_JS, 'utf8'), ctx);
  return { ctx, get, routes, calls };
}

const tick = () => new Promise((r) => setTimeout(r, 20));

function loginRoutes(routes, roles = ['ROLE_BUYER']) {
  routes.set('/api/me', { status: 200, body: { username: 'buyer-a', roles } });
  routes.set('/api/orders', { status: 200, body: { orders: [] } });
}

test('익명 부팅의 /api/me 401은 세션 만료 안내를 띄우지 않는다', async () => {
  const { get, routes, ctx } = makeHarness();
  routes.set('/api/me', { status: 401, body: {} });
  await ctx.boot(); await tick();

  assert.equal(get('login-view').hidden, false);
  assert.equal(get('login-error').textContent, '');
});

test('로그인 상태에서 주문 상세 401 → 로그인 화면 + 만료 안내', async () => {
  const { get, routes, ctx } = makeHarness();
  loginRoutes(routes);
  await ctx.boot(); await tick();
  assert.equal(get('buyer-view').hidden, false);
  assert.ok(get('whoami').innerHTML.includes('buyer-a'));

  routes.set('/api/orders/5', { status: 401, body: {} });
  await ctx.loadBuyerOrder('5'); await tick();

  assert.equal(get('login-view').hidden, false);
  assert.equal(get('buyer-view').hidden, true);
  assert.equal(get('admin-view').hidden, true);
  assert.equal(get('whoami').textContent, '');
  // 401 응답이 비워진 상세 영역에 오류 상자를 다시 쓰면 안 된다
  assert.equal(get('order-detail').innerHTML, '');
  assert.ok(get('login-error').textContent.includes('만료'),
    '인페이지 안내에 "만료"가 있어야 한다');
});

test('만료 중 비행 요청의 늦은 200은 비워진 화면을 덮지 않는다', async () => {
  const { get, routes, ctx } = makeHarness();
  loginRoutes(routes);
  await ctx.boot(); await tick();
  // 상세 요청이 비행 중(응답 미해결)
  const d = deferred();
  routes.set('/api/orders/5', d.promise);
  const inflight = ctx.loadBuyerOrder('5');
  // 그 사이 세션 만료
  routes.set('/api/orders', { status: 401, body: {} });
  await ctx.loadBuyerOrders(); await tick();
  assert.equal(get('login-view').hidden, false);
  // 늦은 200이 도착해도 stale이라 화면에 쓰지 않는다
  d.resolve({ status: 200, body: { id: 5, status: 'paid', items: [] } });
  await inflight; await tick();

  assert.equal(get('order-detail').innerHTML, '');
  assert.equal(get('login-view').hidden, false);
  assert.equal(get('buyer-view').hidden, true);
});

test('이전 세대 요청의 늦은 401은 재로그인 세션을 다시 만료시키지 않는다', async () => {
  const { get, routes, ctx } = makeHarness();
  loginRoutes(routes);
  await ctx.boot(); await tick();
  // 만료 전 세대에서 나간 요청(응답 미해결)
  const d = deferred();
  routes.set('/api/orders/5', d.promise);
  const inflight = ctx.loadBuyerOrder('5');
  // 만료 → 재로그인
  routes.set('/api/orders', { status: 401, body: {} });
  await ctx.loadBuyerOrders(); await tick();
  assert.equal(get('login-view').hidden, false);
  routes.set('/api/auth/login', { status: 200, body: {} });
  loginRoutes(routes);
  await ctx.signIn('buyer-a', 'buyer-a-demo-pw'); await tick();
  assert.equal(get('buyer-view').hidden, false);
  // 이전 세대 요청이 401로 도착 — 새 세션은 유지되어야 한다
  d.resolve({ status: 401, body: {} });
  await inflight; await tick();

  assert.equal(get('buyer-view').hidden, false);
  assert.equal(get('login-view').hidden, true);
  assert.equal(get('login-error').textContent, '');
});

test('운영자 화면에서도 동일하게 로그인 화면으로 전환된다', async () => {
  const { get, routes, ctx } = makeHarness();
  loginRoutes(routes, ['ROLE_OPERATOR']);
  routes.set('/api/admin/orders', { status: 200, body: { orders: [] } });
  await ctx.boot(); await tick();
  assert.equal(get('admin-view').hidden, false);

  routes.set('/api/admin/orders/9', { status: 401, body: {} });
  await ctx.loadAdminOrder('9'); await tick();

  assert.equal(get('login-view').hidden, false);
  assert.equal(get('admin-view').hidden, true);
  assert.equal(get('whoami').textContent, '');
});

test('다운로드 401도 같은 경로로 처리된다', async () => {
  const { get, routes, ctx } = makeHarness();
  loginRoutes(routes);
  await ctx.boot(); await tick();

  routes.set('/api/orders/5/items/7/download', { status: 401, body: {} });
  await ctx.download('5', '7'); await tick();

  assert.equal(get('login-view').hidden, false);
  assert.equal(get('buyer-view').hidden, true);
  assert.ok(get('login-error').textContent.includes('만료'));
});

test('로그인 실패(401)는 세션 만료 처리가 아니라 자격증명 오류다', async () => {
  const { get, routes, ctx } = makeHarness();
  routes.set('/api/me', { status: 401, body: {} });
  await ctx.boot(); await tick();
  routes.set('/api/auth/login', { status: 401, body: {} });

  const r = await ctx.signIn('buyer-a', 'wrong');
  assert.equal(r.ok, false);
  assert.equal(r.reason, 'credentials');
  assert.ok(get('login-error').textContent.includes('계정과 비밀번호'));
  assert.ok(!get('login-error').textContent.includes('만료'));
});

test('만료 후 재로그인하면 화면이 복원되고 안내가 지워진다', async () => {
  const { get, routes, ctx } = makeHarness();
  loginRoutes(routes);
  await ctx.boot(); await tick();
  routes.set('/api/orders/5', { status: 401, body: {} });
  await ctx.loadBuyerOrder('5'); await tick();
  assert.ok(get('login-error').textContent.includes('만료'));

  routes.set('/api/auth/login', { status: 200, body: {} });
  loginRoutes(routes);
  await ctx.signIn('buyer-a', 'buyer-a-demo-pw'); await tick();

  assert.equal(get('login-view').hidden, true);
  assert.equal(get('buyer-view').hidden, false);
  assert.equal(get('login-error').textContent, '');
  assert.ok(get('whoami').innerHTML.includes('buyer-a'));
});
