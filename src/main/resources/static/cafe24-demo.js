const cafe24Status = document.getElementById('cafe24-status');
const cafe24StatusHelp = document.getElementById('cafe24-status-help');
const cafe24Count = document.getElementById('cafe24-count');
const cafe24Products = document.getElementById('cafe24-products');
const cafe24RefreshBtn = document.getElementById('cafe24-refresh-btn');
const cafe24RefreshedAt = document.getElementById('cafe24-refreshed-at');

const syncLabels = Object.freeze({
  not_synced: '동기화 전', registered: '등록됨', updated: '갱신됨',
  unchanged: '등록됨', hidden: '비노출', deleted: '삭제됨', failed: '확인 필요',
});

const KST_FMT = new Intl.DateTimeFormat('ko-KR', {
  timeZone: 'Asia/Seoul',
  year: 'numeric', month: '2-digit', day: '2-digit',
  hour: '2-digit', minute: '2-digit', second: '2-digit',
  hour12: false
});

function showProducts(products) {
  cafe24Products.replaceChildren();
  if (!products.length) {
    const empty = document.createElement('div');
    empty.className = 'cafe24-empty';
    empty.textContent = '표시할 합성 상품이 없습니다.';
    cafe24Products.append(empty);
    return;
  }
  for (const product of products) {
    const row = document.createElement('article');
    row.className = 'cafe24-product';
    const heading = document.createElement('div');
    const name = document.createElement('h3');
    name.textContent = product.name || product.productId;
    const meta = document.createElement('p');
    meta.textContent = `${product.productId} · 원본 v${product.assetVersion}`;
    const state = document.createElement('em');
    state.textContent = Object.prototype.hasOwnProperty.call(syncLabels, product.syncStatus)
      ? syncLabels[product.syncStatus] : '상태 확인 중';
    heading.append(name, meta);
    row.append(heading, state);
    cafe24Products.append(row);
  }
}

async function loadCafe24Overview() {
  if (cafe24RefreshBtn) cafe24RefreshBtn.disabled = true;
  try {
    const response = await fetch('/api/demo/cafe24', { cache: 'no-store' });
    if (!response.ok) throw new Error(`HTTP ${response.status}`);
    const data = await response.json();
    cafe24Status.textContent = data.connected ? '연결 정보 있음' : '연결 정보 없음';
    cafe24StatusHelp.textContent = data.connected
      ? '저장된 Cafe24 OAuth 연결 정보가 확인되었습니다.'
      : '저장된 Cafe24 OAuth 연결 정보가 없습니다.';
    const products = Array.isArray(data.products) ? data.products : [];
    cafe24Count.textContent = `${products.length}개`;
    showProducts(products);
    if (cafe24RefreshedAt) {
      cafe24RefreshedAt.textContent = `조회 시각: ${KST_FMT.format(new Date())} KST`;
    }
  } catch (_) {
    cafe24Status.textContent = '조회 실패';
    cafe24StatusHelp.textContent = '연결 정보를 불러오지 못했습니다. 다시 시도해 주세요.';
    cafe24Count.textContent = '—';
    cafe24Products.textContent = '상품 정보를 불러오지 못했습니다.';
  } finally {
    if (cafe24RefreshBtn) cafe24RefreshBtn.disabled = false;
  }
}

if (cafe24RefreshBtn) {
  cafe24RefreshBtn.addEventListener('click', () => loadCafe24Overview());
}

loadCafe24Overview();
