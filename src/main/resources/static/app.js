// 합성 데이터 시연 UI. 데이터와 PDF는 인증된 /api/** 응답에서만 가져온다.
const $ = (id) => document.getElementById(id);
const esc = (value) => String(value ?? '').replace(/[&<>"']/g,
  (char) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[char]));
// API 시각은 UTC ISO — 화면은 Asia/Seoul(KST)로 변환해 표기한다
const KST_DATE = new Intl.DateTimeFormat('en-CA', {
  timeZone: 'Asia/Seoul', year: 'numeric', month: '2-digit', day: '2-digit' });
const KST_TIME = new Intl.DateTimeFormat('en-GB', {
  timeZone: 'Asia/Seoul', hour: '2-digit', minute: '2-digit', second: '2-digit', hour12: false });
const parseDate = (value) => {
  if (!value) return null;
  const d = new Date(String(value));
  return Number.isNaN(d.getTime()) ? null : d;
};
const dateLabel = (value) => {
  const d = parseDate(value);
  return d ? KST_DATE.format(d) : '—';
};
const dateTimeLabel = (value) => {
  const d = parseDate(value);
  return d ? `${KST_DATE.format(d)} ${KST_TIME.format(d)} KST` : '—';
};
const STATUS_LABELS = { paid: '결제 완료', pending: '결제 대기', refunded: '환불 완료', canceled: '취소', cancelled: '취소', active: '사용 가능', revoked: '권한 회수', expired: '기간 만료', exhausted: '횟수 소진', ready: '준비 완료', generating: '생성 중', failed: '생성 실패' };
function statusLabel(value) { return STATUS_LABELS[String(value ?? '').toLowerCase()] || String(value ?? '상태 없음'); }
function statusTone(value) {
  const status = String(value ?? '').toLowerCase();
  if (['refunded', 'canceled', 'cancelled', 'revoked', 'expired', 'exhausted', 'failed'].includes(status)) return 'negative';
  if (['pending', 'generating'].includes(status)) return 'pending';
  if (['paid', 'active', 'ready'].includes(status)) return '';
  return 'neutral';
}
function badge(value) { return `<span class="status-badge ${statusTone(value)}">${esc(statusLabel(value))}</span>`; }
function entitlementDisplayStatus(entitlement) {
  if (!entitlement) return null;
  if (entitlement.status === 'active' && entitlement.expiresAt &&
      new Date(entitlement.expiresAt).getTime() <= Date.now()) return 'expired';
  return entitlement.status;
}
function canDownload(order, entitlement) {
  return order.status === 'paid' && entitlementDisplayStatus(entitlement) === 'active' &&
    Number(entitlement.remainingDownloads) > 0;
}
function representativeStatus(order, entitlement, copyStatus) {
  if (!order || order.status !== 'paid') {
    if (['refunded', 'canceled', 'cancelled'].includes(String(order?.status).toLowerCase())) {
      return { label: '환불 또는 취소된 주문입니다', tone: 'negative', allowed: false, help: '환불되거나 취소되어 이용할 수 없습니다.' };
    }
    return { label: '결제 확인 후 다운로드할 수 있습니다', tone: 'pending', allowed: false, help: '결제가 완료되면 다운로드 권한이 부여됩니다.' };
  }
  const entStatus = entitlementDisplayStatus(entitlement);
  if (!entitlement || entStatus === 'revoked' || entStatus === 'inactive') {
    return { label: '다운로드 권한이 없습니다', tone: 'negative', allowed: false, help: '다운로드 권한이 없거나 회수되었습니다.' };
  }
  if (entStatus === 'expired') {
    return { label: '이용 기간이 만료되었습니다', tone: 'negative', allowed: false, help: '다운로드 가능한 기간이 지났습니다.' };
  }
  if (Number(entitlement.remainingDownloads) <= 0) {
    return { label: '다운로드 가능 횟수를 모두 사용했습니다', tone: 'negative', allowed: false, help: '허용된 다운로드 횟수를 모두 소진했습니다.' };
  }
  if (copyStatus === 'failed') {
    return { label: '사본 준비 실패', tone: 'negative', allowed: false, help: 'PDF를 준비하지 못했습니다. 잠시 후 다시 시도해 주세요.' };
  }
  if (!copyStatus) {
    return { label: '다운로드 가능', tone: 'positive', allowed: true, help: '첫 요청 시 구매자별 사본을 생성합니다.' };
  }
  return { label: '다운로드 가능', tone: 'positive', allowed: true, help: 'PDF를 바로 다운로드할 수 있습니다.' };
}
const DECISION_LABEL = {
  ORDER_NOT_PAID: '결제가 완료되지 않았거나 주문이 취소되었습니다.', ENTITLEMENT_MISSING: '다운로드 권한이 없습니다.',
  ENTITLEMENT_REVOKED: '환불로 권한이 회수되었습니다.', ENTITLEMENT_EXPIRED: '다운로드 기간이 만료되었습니다.',
  ENTITLEMENT_EXHAUSTED: '다운로드 횟수를 모두 사용했습니다.', ENTITLEMENT_INACTIVE: '권한이 비활성 상태입니다.',
  DOWNLOAD_LIMIT_EXCEEDED: '다운로드 횟수를 초과했습니다.', COPY_NOT_READY: '사본을 준비 중입니다. 잠시 후 다시 시도해 주세요.',
  STORAGE_ERROR: '저장소에 문제가 생겼습니다. 잠시 후 다시 시도해 주세요.', NOT_FOUND: '주문 또는 악보 항목을 찾을 수 없습니다.',
};
let selectedBuyerOrder = null;
let selectedAdminOrder = null;
let buyerDetailRequest = 0;
let adminDetailRequest = 0;
let loggedIn = false;
let sessionExpired = false;
// 로그인/만료마다 증가하는 세대 번호. 이전 세대에서 시작된 요청의 늦은
// 응답(401이든 200이든)은 새 세션의 화면·상태를 건드리지 못하게 한다.
let sessionEpoch = 0;

// 세션 만료 공통 처리: 로그인 상태에서 /api/**(인증 API 제외)가 401을
// 돌리면 사용자 상태를 비우고 로그인 화면으로 되돌린다. 멱등 — 이후
// 도착하는 401들도 같은 상태로 수렴한다.
function expireSession() {
  if (sessionExpired) return;
  sessionExpired = true;
  sessionEpoch++;
  loggedIn = false;
  selectedBuyerOrder = null;
  selectedAdminOrder = null;
  $('whoami').textContent = '';
  $('buyer-view').hidden = true;
  $('admin-view').hidden = true;
  $('orders').innerHTML = '';
  $('order-detail').innerHTML = '';
  $('admin-orders').innerHTML = '';
  $('admin-detail').innerHTML = '';
  $('login-view').hidden = false;
  $('login-error').textContent = '세션이 만료되었습니다. 다시 로그인해 주세요.';
}

async function api(path, opts) {
  const epoch = sessionEpoch;
  const response = await fetch(path, Object.assign({ credentials: 'same-origin' }, opts));
  // 이전 세대에서 나간 요청은 재로그인 뒤에 도착해도 새 세션을 만료시키면
  // 안 되고 응답 본문도 쓰면 안 된다 — stale로 표시해 호출자가 무시하게 한다.
  response._stale = epoch !== sessionEpoch;
  if (response.status === 401 && !response._stale && loggedIn
      && !path.startsWith('/api/auth/')) {
    expireSession();
  }
  return response;
}
async function apiJson(path) {
  const response = await api(path);
  return { status: response.status, stale: response._stale,
    body: await response.json().catch(() => ({})) };
}
function errorBox(message) { return `<div class="error-state" role="alert">${esc(message)}</div>`; }
function loading(box) { box.innerHTML = '<div class="loading-state" aria-label="불러오는 중"></div>'; }
function markSelected(containerId, orderId) {
  $(containerId).querySelectorAll('[data-oid]').forEach((button) => {
    const selected = button.dataset.oid === String(orderId);
    button.classList.toggle('is-selected', selected);
    button.setAttribute('aria-pressed', String(selected));
  });
}
const SCORE_NAMES = Object.freeze({
  'prod-score-001': '에튀드 연습곡',
  'prod-score-002': '소나타 데모',
  'prod-score-003': '행진곡 데모',
  'prod-score-004': '왈츠 데모',
  'prod-score-005': '표지 악보 데모',
  'prod-score-006': '레터 악보 데모',
  'prod-score-007': '혼합 크기 악보',
});
function scoreName(productId) {
  return Object.prototype.hasOwnProperty.call(SCORE_NAMES, productId)
    ? SCORE_NAMES[productId] : (productId || '악보');
}
function orderTitle(productIds) {
  if (!productIds?.length) return '악보 주문';
  return scoreName(productIds[0]) + (productIds.length > 1 ? ` 외 ${productIds.length - 1}곡` : '');
}
function orderButton(order, admin = false) {
  return `<button class="order-item" type="button" data-oid="${esc(order.id)}" aria-pressed="false">
    <span class="order-item-main"><span class="order-item-name">${esc(orderTitle(order.productIds))}</span>
    <span class="order-item-sub">주문 #${esc(order.id)} · ${admin ? `${esc(order.buyerId)} · ` : ''}${esc(dateLabel(order.createdAt || order.created_at))}</span></span>
    <span class="order-item-end">${badge(order.status)}<span class="order-arrow" aria-hidden="true">↗</span></span></button>`;
}
function detailHead(order, admin = false) {
  return `<div class="detail-head"><p class="detail-kicker">ORDER / ${esc(order.id)}</p>
    <h3>${esc(orderTitle(order.items.map((item) => item.productId)))} ${badge(order.status)}</h3>
    <p>주문 #${esc(order.id)} · ${admin ? `구매자 ${esc(order.buyerId)} · ` : ''}${esc(dateLabel(order.createdAt))} · 악보 ${order.items.length}건</p></div>`;
}

// Public synthetic demo credentials documented in README.md.
const DEMO_CREDENTIALS = Object.freeze({
  'buyer-a': 'buyer-a-demo-pw',
  'buyer-b': 'buyer-b-demo-pw',
  'operator': 'operator-demo-pw',
});
let loginInFlight = false;
// 항목별 진행 중 다운로드 — 리렌더로 버튼이 새로 만들어져도 중복 클릭을 막는다
const inflightDownloads = new Set();
const dlKey = (orderId, itemId) => `${orderId}:${itemId}`;

// 뒤로가기 방어: 앱 진입(boot 성공) 시 히스토리를 쌓고, pop되면 세션이 살아 있는
// 동안 다시 밀어넣는다 — 뒤로가기가 앱 바깥(빈 화면)으로 나가지 않게.
// 로그인 화면(미인증)에서는 건드리지 않아 뒤로가기가 정상 동작한다.
addEventListener('popstate', () => {
  if (loggedIn) history.pushState({ scorepdf: 'app' }, '');
});

async function signIn(username, password, button) {
  if (loginInFlight) return { ok: false, reason: 'busy' };
  loginInFlight = true;
  $('login-error').textContent = '';
  const demoButtons = $('demo-login-actions').querySelectorAll('[data-demo-user]');
  const manualButton = $('login-form').querySelector('button[type="submit"]');
  const original = button?.innerHTML;
  demoButtons.forEach((item) => { item.disabled = true; });
  if (manualButton) manualButton.disabled = true;
  if (button) { button.disabled = true; button.textContent = '로그인 중…'; }
  try {
    const response = await api('/api/auth/login', { method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ username, password }) });
    if (!response.ok) {
      const reason = response.status === 401 || response.status === 403 ? 'credentials' : 'server';
      $('login-error').textContent = reason === 'credentials'
        ? '로그인할 수 없습니다. 계정과 비밀번호를 확인해 주세요.'
        : '로그인 서버가 응답하지 않았습니다. 잠시 후 다시 시도해 주세요.';
      return { ok: false, reason };
    }
    await boot();
    return { ok: true };
  } catch (_) { $('login-error').textContent = '서버에 연결하지 못했습니다. 다시 시도해 주세요.'; return { ok: false, reason: 'network' }; }
  finally {
    loginInFlight = false;
    demoButtons.forEach((item) => { item.disabled = false; });
    if (manualButton) manualButton.disabled = false;
    if (button) { button.disabled = false; button.innerHTML = original; }
  }
}

async function loginDemo(username, button) {
  if (loginInFlight) return false;
  if (!Object.prototype.hasOwnProperty.call(DEMO_CREDENTIALS, username)) return false;
  const password = DEMO_CREDENTIALS[username];
  $('username').value = username;
  const result = await signIn(username, password, button);
  if (!result.ok && result.reason === 'credentials') {
    const manual = $('manual-login');
    if (manual) manual.open = true;
    $('password').value = '';
    $('password').focus();
    $('login-error').textContent = '자동 로그인에 실패했습니다. 데모 비밀번호가 변경됐다면 직접 입력해 주세요.';
  }
  return result.ok;
}

$('demo-login-actions').querySelectorAll('[data-demo-user]').forEach((button) => {
  button.addEventListener('click', () => loginDemo(button.dataset.demoUser, button));
});

$('login-form').addEventListener('submit', async (event) => {
  event.preventDefault();
  const button = $('login-form').querySelector('button[type="submit"]');
  await signIn($('username').value.trim(), $('password').value, button);
});

async function boot() {
  let me;
  try { me = await apiJson('/api/me'); } catch (_) { return; }
  if (me.status !== 200) return;
  loggedIn = true;
  sessionExpired = false;
  sessionEpoch++; // 새 로그인 세대 — 이전 세대 요청은 전부 stale
  history.pushState({ scorepdf: 'app' }, ''); // 뒤로가기가 앱 안에 머물게
  $('login-error').textContent = '';
  $('login-view').hidden = true;
  const roles = me.body.roles || [];
  const roleLabel = roles.includes('ROLE_BUYER') ? '구매자' : '운영자';
  $('whoami').innerHTML = `<span><strong>${esc(me.body.username)}</strong> · ${roleLabel}</span><button id="logout-btn" class="logout-button" type="button">로그아웃</button>`;
  $('logout-btn').addEventListener('click', async () => { await api('/api/auth/logout', { method: 'POST' }); location.reload(); });
  if (roles.includes('ROLE_BUYER')) { $('buyer-view').hidden = false; await loadBuyerOrders(); }
  else { $('admin-view').hidden = false; await loadAdminOrders(); }
}

async function loadBuyerOrders() {
  const box = $('orders'); loading(box);
  try {
    const result = await apiJson('/api/orders');
    if (result.stale || result.status === 401) return;
    if (result.status !== 200) { box.innerHTML = errorBox('주문을 불러오지 못했습니다. 페이지를 새로고침해 주세요.'); return; }
    const orders = result.body.orders || [];
    $('buyer-count').textContent = `${orders.length} ORDERS`;
    box.innerHTML = orders.length ? orders.map((order) => orderButton(order)).join('') :
      '<div class="empty-list"><h3>주문 내역이 없습니다</h3><p>아직 표시할 데모 주문이 없습니다.</p></div>';
    box.querySelectorAll('[data-oid]').forEach((button) => button.addEventListener('click', () => loadBuyerOrder(button.dataset.oid)));
    if (selectedBuyerOrder) markSelected('orders', selectedBuyerOrder);
  } catch (_) { box.innerHTML = errorBox('연결에 실패했습니다. 페이지를 새로고침해 주세요.'); }
}
async function loadBuyerOrder(orderId, feedback) {
  const request = ++buyerDetailRequest;
  selectedBuyerOrder = String(orderId);
  markSelected('orders', orderId);
  const box = $('order-detail'); loading(box);
  try {
    const result = await apiJson(`/api/orders/${encodeURIComponent(orderId)}`);
    if (request !== buyerDetailRequest) return;
    if (result.stale || result.status === 401) return; // 만료 전환 중 재기록 금지
    if (result.status !== 200) { box.innerHTML = errorBox(`주문을 불러오지 못했습니다. (${result.status})`); return; }
    const order = result.body;
    box.innerHTML = `<div class="detail-panel">${detailHead(order)}${order.items.map((item) => {
      const entitlement = item.entitlement;
      const rep = representativeStatus(order, entitlement, item.copyStatus);
      const remaining = entitlement ? `${entitlement.remainingDownloads} / ${entitlement.maxDownloads}회` : '권한 없음';
      const busy = inflightDownloads.has(dlKey(orderId, item.id));
      const actionHtml = rep.allowed
        ? `<button type="button" class="download-button" data-iid="${esc(item.id)}"${busy ? ' disabled' : ''}>${busy ? 'PDF 준비 중…' : 'PDF 다운로드 ↗'}</button><p class="status-help">${esc(rep.help)}</p>`
        : `<p class="status-blocked-reason">${esc(rep.label)}</p><details class="rejection-inspection"><summary>데모 검증</summary><p class="rejection-help">이 요청은 서버에서 거부됩니다. 거부 시도 이력에 남을 수 있습니다.</p><button type="button" class="download-button secondary" data-iid="${esc(item.id)}"${busy ? ' disabled' : ''}>${busy ? '확인 중…' : '거부 결과 확인 ↗'}</button></details>`;
      return `<article class="item-card"><div class="item-top"><div><p class="item-type">악보 #${esc(item.id)} · ${esc(item.productId)}</p><h4>${esc(scoreName(item.productId))}</h4></div><span class="status-badge ${esc(rep.tone)}">${esc(rep.label)}</span></div>
        <dl class="meta-grid"><div><dt>다운로드 권한</dt><dd>${entitlement ? badge(entitlementDisplayStatus(entitlement)) : '권한 없음'}</dd></div><div><dt>남은 횟수</dt><dd>${esc(remaining)}</dd></div>
        <div><dt>이용 기한</dt><dd>${esc(dateLabel(entitlement?.expiresAt))}</dd></div><div><dt>사본 상태</dt><dd>${esc(statusLabel(item.copyStatus))}</dd></div></dl>
        <div class="item-actions">
          ${actionHtml}
          <span class="dl-result" id="dl-${esc(item.id)}" role="status"></span>
        </div></article>`;
    }).join('')}</div>`;
    box.querySelectorAll('[data-iid]').forEach((button) => button.addEventListener('click', () => download(orderId, button.dataset.iid)));
    if (feedback) {
      const slot = $(`dl-${feedback.itemId}`);
      if (slot) { slot.textContent = feedback.message; slot.className = `dl-result ${feedback.ok ? 'ok' : 'error'}`; }
    }
  } catch (_) { if (request === buyerDetailRequest) box.innerHTML = errorBox('연결에 실패했습니다. 다시 시도해 주세요.'); }
}
// 서버 Content-Disposition의 파일명을 쓴다: filename*(UTF-8·한글 제목) 우선,
// filename(ASCII) 폴백, 둘 다 없거나 깨지면 score-{itemId}.pdf
function downloadFileName(response, itemId) {
  const cd = response.headers?.get?.('content-disposition') || '';
  const star = /filename\*=UTF-8''([^;]+)/i.exec(cd);
  if (star) {
    try { return decodeURIComponent(star[1].trim().replace(/^"|"$/g, '')); }
    catch (_) { /* 깨진 인코딩 → 폴백 */ }
  }
  const quoted = /filename="([^"]+)"/i.exec(cd);
  if (quoted) return quoted[1];
  const bare = /filename=([^;]+)/i.exec(cd);
  return bare ? bare[1].trim() : `score-${itemId}.pdf`;
}

async function download(orderId, itemId) {
  const key = dlKey(orderId, itemId);
  if (inflightDownloads.has(key)) return; // 진행 중 — 중복 클릭/리렌더 버튼 무시
  inflightDownloads.add(key);
  const slot = $(`dl-${itemId}`);
  const button = $('order-detail').querySelector(`[data-iid="${itemId}"]`);
  if (button) { button.disabled = true; button.textContent = 'PDF 준비 중…'; }
  if (slot) slot.textContent = 'PDF를 준비하고 있습니다.';
  try {
    const response = await api(`/api/orders/${encodeURIComponent(orderId)}/items/${encodeURIComponent(itemId)}/download`);
    if (response._stale || response.status === 401) return; // expireSession이 전환했다
    if (!response.ok) {
      const body = await response.json().catch(() => ({}));
      const message = DECISION_LABEL[body.code] || `다운로드가 거부되었습니다. (${response.status})`;
      if (selectedBuyerOrder === String(orderId)) await loadBuyerOrder(orderId, { itemId, message, ok: false });
      return;
    }
    const blob = await response.blob();
    const link = document.createElement('a');
    link.href = URL.createObjectURL(blob);
    link.download = downloadFileName(response, itemId);
    link.click();
    setTimeout(() => URL.revokeObjectURL(link.href), 10_000);
    if (selectedBuyerOrder === String(orderId)) await loadBuyerOrder(orderId, { itemId, message: 'PDF 저장을 시작했습니다. 남은 횟수를 갱신했습니다.', ok: true });
  } catch (_) {
    if (slot) {
      slot.textContent = '연결에 실패했습니다. 다시 시도해 주세요.';
      slot.className = 'dl-result error';
    }
    if (button) {
      button.disabled = false;
      button.textContent = 'PDF 다운로드 ↗';
    }
  } finally {
    inflightDownloads.delete(key);
    // 리렌더된 현재 버튼도 복구한다 — 진행 중 렌더는 disabled로 그려진다
    const current = $('order-detail')
      ?.querySelector(`[data-iid="${itemId}"]`);
    if (current && current.disabled) {
      current.disabled = false;
      current.textContent = current.classList.contains('secondary')
        ? '거부 결과 확인 ↗' : 'PDF 다운로드 ↗';
    }
  }
}

async function loadAdminOrders() {
  const box = $('admin-orders'); loading(box);
  try {
    const result = await apiJson('/api/admin/orders');
    if (result.stale || result.status === 401) return;
    if (result.status !== 200) { box.innerHTML = errorBox('주문을 불러오지 못했습니다.'); return; }
    const orders = result.body.orders || [];
    $('admin-count').textContent = `${orders.length} ORDERS`;
    box.innerHTML = orders.length ? orders.map((order) => orderButton(order, true)).join('') :
      '<div class="empty-list"><h3>주문 내역이 없습니다</h3><p>아직 표시할 데모 주문이 없습니다.</p></div>';
    box.querySelectorAll('[data-oid]').forEach((button) => button.addEventListener('click', () => loadAdminOrder(button.dataset.oid)));
    if (selectedAdminOrder) markSelected('admin-orders', selectedAdminOrder);
  } catch (_) { box.innerHTML = errorBox('연결에 실패했습니다. 페이지를 새로고침해 주세요.'); }
}
async function loadAdminOrder(orderId) {
  const request = ++adminDetailRequest;
  selectedAdminOrder = String(orderId);
  markSelected('admin-orders', orderId);
  const box = $('admin-detail'); loading(box);
  try {
    const result = await apiJson(`/api/admin/orders/${encodeURIComponent(orderId)}`);
    if (request !== adminDetailRequest) return;
    if (result.stale || result.status === 401) return;
    if (result.status !== 200) { box.innerHTML = errorBox(`주문을 불러오지 못했습니다. (${result.status})`); return; }
    const order = result.body;
    box.innerHTML = `<div class="detail-panel">${detailHead(order, true)}${order.items.map((item) => {
      const entitlement = item.entitlement;
      const attempts = item.attempts || [];
      const copyAttempts = item.copyAttempts || [];
      const rows = attempts.map((attempt) => `<tr><td>${esc(dateTimeLabel(attempt.attemptedAt))}</td><td>${esc(attempt.decision)}</td><td>${esc(attempt.reason || '—')}</td></tr>`).join('');
      const copyRows = copyAttempts.map((attempt) => `<tr><td>${esc(dateTimeLabel(attempt.createdAt))}</td><td>${esc(attempt.stage)}</td><td>${esc(attempt.code)}</td><td>${attempt.retryable ? '재시도 가능' : '재시도 불가'}</td></tr>`).join('');
      return `<article class="item-card"><div class="item-top"><div><p class="item-type">DIGITAL SCORE · ITEM ${esc(item.id)} · ${esc(item.productId)}</p><h4>${esc(scoreName(item.productId))}</h4></div>${badge(item.copy?.status)}</div>
        <dl class="meta-grid"><div><dt>다운로드 권한</dt><dd>${entitlement ? badge(entitlementDisplayStatus(entitlement)) : '권한 없음'}</dd></div>
        <div><dt>남은 횟수</dt><dd>${entitlement ? `${esc(entitlement.remainingDownloads)} / ${esc(entitlement.maxDownloads)}회` : '—'}</dd></div>
        <div><dt>이용 기한</dt><dd>${esc(dateLabel(entitlement?.expiresAt))}</dd></div><div><dt>사본 버전</dt><dd>${item.copy ? `v${esc(item.copy.assetVersion)}` : '사본 없음'}</dd></div></dl>
        <div class="attempts-title">다운로드 시도 이력 · ${attempts.length}건</div>${rows ? `<div class="table-scroll"><table><thead><tr><th scope="col">시각</th><th scope="col">결정</th><th scope="col">사유</th></tr></thead><tbody>${rows}</tbody></table></div>` : '<p class="order-item-sub">아직 기록된 시도가 없습니다.</p>'}
        <div class="attempts-title">사본 생성 이력 · ${copyAttempts.length}건</div>${copyRows ? `<div class="table-scroll"><table><thead><tr><th scope="col">시각</th><th scope="col">단계</th><th scope="col">오류 코드</th><th scope="col">재시도</th></tr></thead><tbody>${copyRows}</tbody></table></div>` : '<p class="order-item-sub">아직 기록된 생성 실패가 없습니다.</p>'}</article>`;
    }).join('')}</div>`;
  } catch (_) { if (request === adminDetailRequest) box.innerHTML = errorBox('연결에 실패했습니다. 다시 시도해 주세요.'); }
}
boot();
