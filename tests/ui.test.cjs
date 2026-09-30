const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const root = path.join(__dirname, '../src/main/resources/static');
const html = fs.readFileSync(path.join(root, 'index.html'), 'utf8');
const script = fs.readFileSync(path.join(root, 'app.js'), 'utf8');
const css = fs.readFileSync(path.join(root, 'style.css'), 'utf8');

test('Cafe24 demo overview is linked from home and loads public read-only data', () => {
  const cafe24Html = fs.readFileSync(path.join(root, 'cafe24.html'), 'utf8');
  const cafe24Script = fs.readFileSync(path.join(root, 'cafe24-demo.js'), 'utf8');
  assert.match(html, /href="\/cafe24\.html"/);
  assert.match(cafe24Html, /<main\b/);
  assert.match(cafe24Html, /연결 상태/);
  assert.match(cafe24Html, /합성 상품/);
  assert.match(cafe24Html, /aria-live="polite"/);
  assert.match(cafe24Script, /\/api\/demo\/cafe24/);
  assert.doesNotMatch(cafe24Script, /\/api\/admin\/cafe24/);
});

test('operator workspace offers Cafe24 overview in its navigation', () => {
  const workspace = html.match(/<section id="admin-view"[\s\S]*?<\/section>/)?.[0];
  assert.ok(workspace);
  assert.match(workspace, /<nav[^>]*aria-label="운영자 메뉴"/);
  assert.match(workspace, /href="\/cafe24\.html"[^>]*>[^<]*Cafe24 연동 현황/);
});

function ui() {
  const nodes = new Map();
  const document = {
    getElementById(id) {
      if (!nodes.has(id)) nodes.set(id, { hidden: false, textContent: '', innerHTML: '', value: '', addEventListener() {}, querySelector() { return null; }, querySelectorAll() { return []; }, focus() { this.focused = true; } });
      return nodes.get(id);
    },
  };
  const context = vm.createContext({ document, fetch: async () => ({ status: 401, ok: false, json: async () => ({}) }), location: {}, setTimeout, URL, console });
  vm.runInContext(script, context);
  return { context, nodes };
}

test('expired demo entitlements are labeled expired in both order views', () => {
  const { context } = ui();
  assert.equal(vm.runInContext("entitlementDisplayStatus({ status: 'active', expiresAt: '2020-01-01T00:00:00Z' })", context), 'expired');
  assert.equal(vm.runInContext("entitlementDisplayStatus({ status: 'active', expiresAt: '2099-01-01T00:00:00Z' })", context), 'active');
  assert.equal(vm.runInContext("entitlementDisplayStatus({ status: 'revoked', expiresAt: '2020-01-01T00:00:00Z' })", context), 'revoked');
  assert.equal((script.match(/badge\(entitlementDisplayStatus\(entitlement\)\)/g) || []).length, 2);
});

test('order list and detail describe the scores instead of leading with an order number', () => {
  const { context } = ui();
  const order = { id: 1, status: 'paid', createdAt: '2026-09-28T00:00:00Z',
    productIds: ['prod-score-001', 'prod-score-002'],
    items: [{ productId: 'prod-score-001' }, { productId: 'prod-score-002' }] };
  context.orderForTest = order;
  const row = vm.runInContext('orderButton(orderForTest)', context);
  const detail = vm.runInContext('detailHead(orderForTest)', context);
  assert.match(row, /에튀드 연습곡 외 1곡/);
  assert.match(detail, /에튀드 연습곡 외 1곡/);
  assert.match(row, /주문 #1/);
  assert.doesNotMatch(row, /order-item-name">주문 #1/);
});

test('unknown score identifiers stay escaped and are not treated as catalog keys', () => {
  const { context } = ui();
  context.orderForTest = { id: 2, status: 'paid', productIds: ['toString'], createdAt: '2026-09-28T00:00:00Z' };
  assert.match(vm.runInContext('orderButton(orderForTest)', context), /order-item-name">toString/);
  context.orderForTest.productIds = ['<script>alert(1)</script>'];
  const row = vm.runInContext('orderButton(orderForTest)', context);
  assert.match(row, /&lt;script&gt;/);
  assert.doesNotMatch(row, /<script>/);
});

test('the page gives login, orders, and download results clear accessible landmarks', () => {
  assert.match(html, /<main\b/);
  assert.match(html, /<form[^>]+id="login-form"/);
  assert.match(html, /id="login-error"[^>]*role="alert"/);
  assert.match(html, /id="order-detail"[^>]*aria-live="polite"/);
  assert.match(html, /id="admin-detail"[^>]*aria-live="polite"/);
  assert.match(html, /합성 데이터/);
});

test('brand assets are local, reusable, and accessible', () => {
  assert.match(html, /<img[^>]+src="\/logo\.svg"[^>]+alt="SCOREPDF"/);
  assert.match(html, /<link[^>]+rel="icon"[^>]+href="\/favicon\.svg"/);
  for (const name of ['logo.svg', 'favicon.svg']) {
    const svg = fs.readFileSync(path.join(root, name), 'utf8');
    assert.match(svg, /<svg\b[^>]+viewBox=/);
    assert.match(svg, /<title\b/);
    assert.match(svg, /<path\b/);
  }
  const security = fs.readFileSync(path.join(root, '../../java/com/wishket/scoredemo/config/SecurityConfig.java'), 'utf8');
  assert.match(security, /"\/logo\.svg"/);
  assert.match(security, /"\/favicon\.svg"/);
});

test('login presentation shows the score delivery flow without decorative emoji', () => {
  assert.match(html, /class="score-stage"[^>]*aria-hidden="true"/);
  assert.match(html, /class="score-sheet"/);
  assert.match(html, /class="delivery-receipt"/);
  assert.doesNotMatch(html, /class="intro-ornament"/);
  assert.match(html, /주문 확인/);
  assert.match(html, /사본 생성/);
  assert.match(html, /안전한 다운로드/);
  assert.match(css, /\.login-intro\s*\{[^}]*background:var\(--charcoal\)/s);
  assert.match(css, /@media\(max-width:650px\)[\s\S]*?\.score-stage\s*\{[^}]*display:none/);
  assert.match(css, /@media\(max-width:360px\)[\s\S]*?\.login-intro h1\s*\{[^}]*font-size:33px/);
  assert.doesNotMatch(html, /역할을 선택해/);
});

test('order workspace keeps the same brand hierarchy and a clear selected state', () => {
  assert.match(css, /\.workspace-heading\s*\{[^}]*background:var\(--charcoal\)/s);
  assert.match(css, /\.order-item\.is-selected\s*\{[^}]*border-color:var\(--charcoal\)/s);
  assert.match(css, /\.download-button\s*\{[^}]*background:var\(--charcoal\)/s);
});

test('the interface and brand assets use the requested charcoal and amber palette', () => {
  assert.match(css, /--paper:#fafaf7/);
  assert.match(css, /--charcoal:#2b2b2e/);
  assert.match(css, /--amber:#f5a524/);
  assert.match(css, /\.primary-button\s*\{[^}]*background:var\(--amber\)/s);
  assert.doesNotMatch(css, /--green|--mint|--navy|--coral|#244238|#2a493d/i);
  assert.match(html, /name="theme-color" content="#2b2b2e"/);
  for (const name of ['logo.svg', 'favicon.svg']) {
    const svg = fs.readFileSync(path.join(root, name), 'utf8');
    assert.match(svg, /#2b2b2e/i);
    assert.match(svg, /#f5a524/i);
    assert.doesNotMatch(svg, /#2a493d/i);
  }
});

test('demo account buttons provide direct login without embedding passwords in HTML', async () => {
  for (const username of ['buyer-a', 'buyer-b']) {
    assert.match(html, new RegExp(`data-demo-user="${username}"`));
    const { context, nodes } = ui();
    const requests = [];
    context.fetch = async (url, options) => {
      if (url === '/api/auth/login') {
        requests.push(JSON.parse(options.body));
        return { status: 200, ok: true };
      }
      return { status: 401, ok: false, json: async () => ({}) };
    };
    await vm.runInContext(`loginDemo('${username}')`, context);
    assert.equal(requests.length, 1);
    assert.equal(requests[0].username, username);
    assert.equal(requests[0].password, `${username}-demo-pw`);
    assert.equal(nodes.get('username').value, username);
  }
  assert.doesNotMatch(html, /data-demo-password|demo-pw/);
});

test('operator demo button signs in directly with the synthetic account', async () => {
  assert.match(html, /data-demo-user="operator"/);
  const { context, nodes } = ui();
  const requests = [];
  context.fetch = async (url, options) => {
    if (url === '/api/auth/login') {
      requests.push(JSON.parse(options.body));
      return { status: 200, ok: true };
    }
    return { status: 401, ok: false, json: async () => ({}) };
  };
  assert.equal(await vm.runInContext("loginDemo('operator')", context), true);
  assert.deepEqual(requests, [{ username: 'operator', password: 'operator-demo-pw' }]);
  assert.equal(nodes.get('username').value, 'operator');
  assert.match(html, /구매자와 운영자는 바로 로그인/);
});

test('operator demo button falls back to manual entry if its password was changed', async () => {
  const { context, nodes } = ui();
  context.fetch = async () => ({ status: 401, ok: false });
  assert.equal(await vm.runInContext("loginDemo('operator')", context), false);
  assert.equal(nodes.get('username').value, 'operator');
  assert.equal(nodes.get('password').value, '');
  assert.equal(nodes.get('password').focused, true);
});

test('demo login falls back to manual password when configured credentials differ', async () => {
  const { context, nodes } = ui();
  context.fetch = async () => ({ status: 401, ok: false });
  await vm.runInContext("loginDemo('buyer-a')", context);
  assert.equal(nodes.get('username').value, 'buyer-a');
  assert.equal(nodes.get('password').value, '');
  assert.equal(nodes.get('password').focused, true);
  assert.match(nodes.get('login-error').textContent, /비밀번호/);
});

test('demo login keeps connection errors distinct from changed passwords', async () => {
  const { context, nodes } = ui();
  context.fetch = async () => { throw new Error('network offline'); };
  await vm.runInContext("loginDemo('buyer-a')", context);
  assert.match(nodes.get('login-error').textContent, /서버에 연결하지 못했습니다|연결에 실패/);
  assert.doesNotMatch(nodes.get('login-error').textContent, /비밀번호가 변경/);
});

test('demo login ignores usernames outside the three public accounts', async () => {
  const { context } = ui();
  let requests = 0;
  context.fetch = async () => { requests += 1; return { status: 401, ok: false }; };
  assert.equal(await vm.runInContext("loginDemo('toString')", context), false);
  assert.equal(requests, 0);
});

test('demo login does not start overlapping requests when buttons are clicked twice', async () => {
  const { context } = ui();
  const releases = [];
  let requests = 0;
  context.fetch = async () => {
    requests += 1;
    return new Promise((resolve) => releases.push(() => resolve({ status: 401, ok: false })));
  };
  const first = vm.runInContext("loginDemo('buyer-a')", context);
  const second = vm.runInContext("loginDemo('buyer-b')", context);
  assert.equal(requests, 1);
  releases.forEach((release) => release());
  await Promise.all([first, second]);
});

test('order statuses and download eligibility have useful Korean labels', () => {
  const { context } = ui();
  assert.equal(vm.runInContext("statusLabel('paid')", context), '결제 완료');
  assert.equal(vm.runInContext("statusLabel('refunded')", context), '환불 완료');
  assert.equal(vm.runInContext("canDownload({status:'paid'}, {status:'active',remainingDownloads:2}, 'ready')", context), true);
  assert.equal(vm.runInContext("canDownload({status:'paid'}, {status:'active',remainingDownloads:2}, null)", context), true);
  assert.equal(vm.runInContext("canDownload({status:'pending'}, {status:'active',remainingDownloads:2}, 'ready')", context), false);
  assert.equal(vm.runInContext("canDownload({status:'paid'}, {status:'active',remainingDownloads:0}, 'ready')", context), false);
});

test('empty buyer orders explain what happened', async () => {
  const { context, nodes } = ui();
  context.fetch = async () => ({ status: 200, ok: true, json: async () => ({ orders: [] }) });
  await vm.runInContext('loadBuyerOrders()', context);
  assert.match(nodes.get('orders').innerHTML, /주문 내역이 없습니다/);
});

test('blocked demo orders still let users inspect the server rejection', async () => {
  const { context, nodes } = ui();
  context.fetch = async () => ({ status: 200, ok: true, json: async () => ({
    id: 7, status: 'pending', createdAt: '2026-09-25T10:00:00Z',
    items: [{ id: 3, productId: 'demo-score', copyStatus: null, entitlement: null }],
  }) });
  await vm.runInContext("loadBuyerOrder('7')", context);
  assert.match(nodes.get('order-detail').innerHTML, /거부 결과 확인/);
  assert.doesNotMatch(nodes.get('order-detail').innerHTML, /data-iid="3" disabled/);
});

test('operator detail shows copy creation failures and retryability', async () => {
  const { context, nodes } = ui();
  context.fetch = async () => ({ status: 200, ok: true, json: async () => ({
    id: 8, buyerId: 'buyer-a', status: 'paid', createdAt: '2026-09-25T10:00:00Z',
    items: [{ id: 4, productId: 'demo-score', entitlement: null, copy: null, attempts: [],
      copyAttempts: [{ stage: 'UPLOAD', code: 'STORAGE_ERROR', retryable: true, detail: 'test failure', createdAt: '2026-09-25T10:00:00Z' }] }],
  }) });
  await vm.runInContext("loadAdminOrder('8')", context);
  assert.match(nodes.get('admin-detail').innerHTML, /사본 생성 이력/);
  assert.match(nodes.get('admin-detail').innerHTML, /STORAGE_ERROR/);
  assert.match(nodes.get('admin-detail').innerHTML, /재시도 가능/);
});

test('late buyer detail responses cannot replace a newer selection', async () => {
  const { context, nodes } = ui();
  let releaseFirst;
  context.fetch = (url) => url.endsWith('/1')
    ? new Promise((resolve) => { releaseFirst = () => resolve({ status: 200, ok: true, json: async () => ({ id: 1, status: 'paid', createdAt: '', items: [] }) }); })
    : Promise.resolve({ status: 200, ok: true, json: async () => ({ id: 2, status: 'paid', createdAt: '', items: [] }) });
  const first = vm.runInContext("loadBuyerOrder('1')", context);
  await vm.runInContext("loadBuyerOrder('2')", context);
  releaseFirst();
  await first;
  assert.match(nodes.get('order-detail').innerHTML, /ORDER \/ 2/);
});

test('UX0-1 common shell, tokens, and components follow DESIGN.md specifications', () => {
  assert.match(css, /--paper:\s*#fafaf7/i);
  assert.match(css, /--surface:\s*#ffffff/i);
  assert.match(css, /--ink:\s*#2b2b2e/i);
  assert.match(css, /--muted:\s*#626268/i);
  assert.match(css, /--line:\s*#e4e3df/i);
  assert.match(css, /--control-border:\s*#85858b/i);
  assert.match(css, /--amber:\s*#f5a524/i);
  assert.match(css, /--amber-soft:\s*#fff4df/i);
  assert.match(css, /--success:\s*#236347/i);
  assert.match(css, /--warning:\s*#805113/i);
  assert.match(css, /--danger:\s*#a33a32/i);
  assert.match(css, /--focus:\s*#805113/i);

  assert.match(css, /min\(100% - [^,]+,\s*1200px\)/);
  assert.match(css, /\.site-header\s*\{[^}]*(?:height|min-height):\s*64px/);
  assert.match(css, /@media\s*\([^)]*max-width:[^)]+\)\s*\{[\s\S]*?\.site-header\s*\{[^}]*(?:height|min-height):\s*56px/);

  assert.match(css, /min-height:\s*44px/);
  assert.match(css, /@media\s*\(prefers-reduced-motion:\s*reduce\)/);

  const cafe24Html = fs.readFileSync(path.join(root, 'cafe24.html'), 'utf8');
  assert.match(html, /합성 데이터 데모 · 실제 결제와 출판사 파일을 사용하지 않습니다\./);
  assert.match(cafe24Html, /합성 데이터 데모 · 실제 결제와 출판사 파일을 사용하지 않습니다\./);
  assert.doesNotMatch(html, /DEMO ENVIRONMENT/);
  assert.doesNotMatch(cafe24Html, /<style>/);
});

test('UX0-2 quick role start and manual login fallback conform to DESIGN.md', async () => {
  // Title and role button descriptions
  assert.match(html, /구매한 악보를 안전하게 받아보세요/);
  assert.match(html, /내 주문과 다운로드/);
  assert.match(html, /다른 구매자의 주문/);
  assert.match(html, /사본과 시도 이력 조회/);

  // Manual login inside details
  assert.match(html, /<details[^>]+id="manual-login"/);
  assert.match(html, /<summary[^>]*>[^<]*계정 직접 입력/);

  // Test network error message and fallback open
  const { context, nodes } = ui();
  context.fetch = async () => { throw new Error('offline'); };
  await vm.runInContext("loginDemo('buyer-a')", context);
  assert.match(nodes.get('login-error').textContent, /서버에 연결하지 못했습니다\. 다시 시도해 주세요\./);

  // Test credentials failure opens manual login
  context.fetch = async () => ({ status: 401, ok: false });
  await vm.runInContext("loginDemo('buyer-a')", context);
  assert.equal(nodes.get('manual-login').open, true);
  assert.equal(nodes.get('password').focused, true);
});

test('UX0-3 representative status and demo rejection inspection conform to DESIGN.md', () => {
  const { context } = ui();
  assert.equal(
    vm.runInContext("representativeStatus({ status: 'pending' }, null, null).label", context),
    '결제 확인 후 다운로드할 수 있습니다'
  );
  assert.equal(
    vm.runInContext("representativeStatus({ status: 'refunded' }, null, null).label", context),
    '환불 또는 취소된 주문입니다'
  );
  assert.equal(
    vm.runInContext("representativeStatus({ status: 'paid' }, { status: 'revoked' }, null).label", context),
    '다운로드 권한이 없습니다'
  );
  assert.equal(
    vm.runInContext("representativeStatus({ status: 'paid' }, { status: 'active', expiresAt: '2020-01-01T00:00:00Z', remainingDownloads: 5 }, null).label", context),
    '이용 기간이 만료되었습니다'
  );
  assert.equal(
    vm.runInContext("representativeStatus({ status: 'paid' }, { status: 'active', expiresAt: '2099-01-01T00:00:00Z', remainingDownloads: 0 }, null).label", context),
    '다운로드 가능 횟수를 모두 사용했습니다'
  );
  const readyNoCopy = vm.runInContext("representativeStatus({ status: 'paid' }, { status: 'active', expiresAt: '2099-01-01T00:00:00Z', remainingDownloads: 5 }, null)", context);
  assert.equal(readyNoCopy.allowed, true);
  assert.equal(readyNoCopy.label, '다운로드 가능');
  assert.match(readyNoCopy.help, /첫 요청 시 구매자별 사본을 생성합니다/);
});


