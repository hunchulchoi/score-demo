// M2-5 최소 시연 화면 — 세션 로그인 후 역할에 따라 구매자/운영자 뷰를 렌더링.
// 모든 데이터는 /api/** 인증 JSON에서 온다. 객체 키·직접 URL은 사용하지 않는다.

const $ = (id) => document.getElementById(id);

async function api(path, opts) {
  const res = await fetch(path, Object.assign({ credentials: 'same-origin' }, opts));
  return res;
}

async function apiJson(path) {
  const res = await api(path);
  if (!res.ok) return { _status: res.status, _body: await res.json().catch(() => ({})) };
  return { _status: res.status, _body: await res.json() };
}

function esc(s) {
  return String(s ?? '').replace(/[&<>"']/g,
    (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
}

// ---------- 로그인 ----------

$('login-form').addEventListener('submit', async (e) => {
  e.preventDefault();
  $('login-error').textContent = '';
  const res = await api('/api/auth/login', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ username: $('username').value.trim(), password: $('password').value }),
  });
  if (!res.ok) {
    $('login-error').textContent = '로그인 실패 — 계정을 확인하세요.';
    return;
  }
  boot();
});

async function boot() {
  const me = await apiJson('/api/me');
  if (me._status !== 200) return; // 미로그인 — 로그인 폼 유지
  $('login-view').hidden = true;
  // /api/me는 authorities를 "ROLE_*" 문자열 배열로 돌려준다
  const roles = me._body.roles || [];
  const roleLabel = roles.map((r) => r.replace(/^ROLE_/, '')).join(',');
  $('whoami').innerHTML =
    `${esc(me._body.username)} (${esc(roleLabel)}) <button id="logout-btn">로그아웃</button>`;
  $('logout-btn').onclick = async () => {
    await api('/api/auth/logout', { method: 'POST' });
    location.reload();
  };
  if (roles.includes('ROLE_BUYER')) {
    $('buyer-view').hidden = false;
    loadBuyerOrders();
  } else {
    $('admin-view').hidden = false;
    loadAdminOrders();
  }
}

// ---------- 구매자 뷰 ----------

const DECISION_LABEL = {
  ORDER_NOT_PAID: '결제 전/환불/취소 — 다운로드 불가',
  ENTITLEMENT_MISSING: '다운로드 권한 없음',
  ENTITLEMENT_REVOKED: '권한 회수됨(환불)',
  ENTITLEMENT_EXPIRED: '다운로드 기간 만료',
  ENTITLEMENT_EXHAUSTED: '다운로드 횟수 소진',
  ENTITLEMENT_INACTIVE: '권한 비활성',
  DOWNLOAD_LIMIT_EXCEEDED: '다운로드 횟수 초과',
  COPY_NOT_READY: '사본 준비 중 — 잠시 후 재시도',
  STORAGE_ERROR: '저장소 오류 — 잠시 후 재시도',
  NOT_FOUND: '주문/항목 없음',
};

async function loadBuyerOrders() {
  const r = await apiJson('/api/orders');
  const box = $('orders');
  if (r._status !== 200) { box.textContent = '주문 조회 실패'; return; }
  box.innerHTML = r._body.orders.map((o) =>
    `<div class="card"><b>주문 #${o.id}</b> <span class="badge">${esc(o.status)}</span>
     <button data-oid="${o.id}" class="detail-btn">상세</button></div>`).join('');
  box.querySelectorAll('.detail-btn').forEach((b) =>
    b.addEventListener('click', () => loadBuyerOrder(b.dataset.oid)));
}

async function loadBuyerOrder(orderId) {
  const r = await apiJson(`/api/orders/${orderId}`);
  const box = $('order-detail');
  if (r._status !== 200) { box.textContent = `조회 실패 (${r._status})`; return; }
  const o = r._body;
  box.innerHTML = `<h3>주문 #${o.id} — ${esc(o.status)}</h3>` + o.items.map((it) => {
    const e = it.entitlement;
    const ent = e
      ? `권한 <span class="badge">${esc(e.status)}</span> · 남은 횟수 ${e.remainingDownloads}/${e.maxDownloads}` +
        (e.expiresAt ? ` · 만료 ${esc(e.expiresAt.slice(0, 10))}` : '')
      : '권한 없음';
    return `<div class="card">
      <b>${esc(it.productId)}</b> · 사본 ${esc(it.copyStatus || '-')}<br>${ent}<br>
      <button data-iid="${it.id}">PDF 다운로드</button>
      <span class="dl-result" id="dl-${it.id}"></span></div>`;
  }).join('');
  box.querySelectorAll('button[data-iid]').forEach((b) =>
    b.addEventListener('click', () => download(orderId, b.dataset.iid)));
}

async function download(orderId, itemId) {
  const slot = $(`dl-${itemId}`);
  slot.textContent = '요청 중…';
  const res = await api(`/api/orders/${orderId}/items/${itemId}/download`);
  if (res.ok) {
    const blob = await res.blob();
    const a = document.createElement('a');
    a.href = URL.createObjectURL(blob); // API 응답 blob — 직접 객체 URL 아님
    a.download = `score-${itemId}.pdf`;
    a.click();
    // 다운로드 시작 전 폐기되는 간헐 실패 방지 — 지연 폐기
    setTimeout(() => URL.revokeObjectURL(a.href), 10_000);
    slot.textContent = '다운로드 완료';
    slot.className = 'dl-result ok';
  } else {
    const body = await res.json().catch(() => ({}));
    const code = body.code || `HTTP ${res.status}`;
    slot.textContent = `거부: ${DECISION_LABEL[code] || code}`;
    slot.className = 'dl-result error';
  }
  loadBuyerOrder(orderId); // 남은 횟수 갱신
}

// ---------- 운영자 뷰 ----------

async function loadAdminOrders() {
  const r = await apiJson('/api/admin/orders');
  const box = $('admin-orders');
  if (r._status !== 200) { box.textContent = `조회 실패 (${r._status})`; return; }
  box.innerHTML = r._body.orders.map((o) =>
    `<div class="card"><b>#${o.id}</b> ${esc(o.buyerId)}
     <span class="badge">${esc(o.status)}</span>
     <button data-oid="${o.id}" class="detail-btn">상세</button></div>`).join('');
  box.querySelectorAll('.detail-btn').forEach((b) =>
    b.addEventListener('click', () => loadAdminOrder(b.dataset.oid)));
}

async function loadAdminOrder(orderId) {
  const r = await apiJson(`/api/admin/orders/${orderId}`);
  const box = $('admin-detail');
  if (r._status !== 200) { box.textContent = `조회 실패 (${r._status})`; return; }
  const o = r._body;
  box.innerHTML = `<h3>주문 #${o.id} — ${esc(o.buyerId)} / ${esc(o.status)}</h3>` +
    o.items.map((it) => {
      const e = it.entitlement;
      const ent = e
        ? `entitlement <span class="badge">${esc(e.status)}</span> · ` +
          `남은 ${e.remainingDownloads}/${e.maxDownloads}` +
          (e.expiresAt ? ` · 만료 ${esc(e.expiresAt)}` : '') +
          (e.revokedAt ? ` · 회수 ${esc(e.revokedAt)}` : '')
        : 'entitlement 없음';
      const copy = it.copy
        ? `사본 ${esc(it.copy.status)} v${it.copy.assetVersion} · ${esc(it.copy.generatedAt || '')}`
        : '사본 없음';
      const rows = (it.attempts || []).map((a) =>
        `<tr><td>${esc(a.attemptedAt)}</td><td>${esc(a.decision)}</td><td>${esc(a.reason || '')}</td></tr>`).join('');
      const table = rows
        ? `<table><tr><th>시각</th><th>결정</th><th>사유</th></tr>${rows}</table>`
        : '<p class="muted">시도 이력 없음</p>';
      return `<div class="card"><b>${esc(it.productId)}</b> (item ${it.id})<br>${ent}<br>${copy}
        ${table}
        </div>`;
    }).join('');
}

boot();
