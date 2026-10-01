// seq29: 화면 표시 시각을 Asia/Seoul(KST)로 변환한다.
// API는 UTC ISO(Z)를 주고, 변환은 화면에서 한다 — dateLabel/dateTimeLabel
// 두 헬퍼를 vm에서 직접 평가해 검증한다.
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { dirname, join } from 'node:path';
import vm from 'node:vm';

const APP_JS = join(dirname(fileURLToPath(import.meta.url)),
  '../../main/resources/static/app.js');

function makeCtx() {
  const el = () => ({
    hidden: false, value: '', dataset: {},
    addEventListener() {}, querySelectorAll() { return []; },
    querySelector() { return el(); },
    append() {}, replaceChildren() {}, setAttribute() {},
    focus() {}, click() {}, classList: { add() {}, remove() {} },
    set innerHTML(v) { this._h = v; this.children = []; },
    get innerHTML() { return this._h ?? ''; },
    set textContent(v) { this._t = v; this.children = []; },
    get textContent() { return this._t ?? ''; },
  });
  const ctx = {
    document: {
      getElementById: el,
      createElement: el,
      addEventListener() {},
    },
    addEventListener() {},
    history: { pushState() {}, replaceState() {} },
    fetch: () => Promise.resolve({ status: 401, json: () => Promise.resolve({}) }),
    URL: { createObjectURL: () => 'blob:x', revokeObjectURL() {} },
    setTimeout, clearTimeout, console,
    location: { reload() {} },
  };
  vm.createContext(ctx);
  vm.runInContext(readFileSync(APP_JS, 'utf8'), ctx);
  return ctx;
}

const ev = (ctx, expr) => vm.runInContext(expr, ctx);

test('시각은 KST로 표기하고 타임존 표기를 붙인다', () => {
  const ctx = makeCtx();
  // 2026-09-29 04:40:59 UTC = 13:40:59 KST
  assert.equal(ev(ctx, "dateTimeLabel('2026-09-29T04:40:59Z')"),
      '2026-09-29 13:40:59 KST');
});

test('날짜는 KST 기준 날짜로 변환된다(UTC 전날 밤이 KST 다음날)', () => {
  const ctx = makeCtx();
  assert.equal(ev(ctx, "dateLabel('2026-09-29T04:40:35Z')"), '2026-09-29');
  assert.equal(ev(ctx, "dateLabel('2026-09-29T20:00:00Z')"), '2026-09-30');
});

test('비어 있거나 파싱 불가한 값은 자리표시를 반환한다', () => {
  const ctx = makeCtx();
  assert.equal(ev(ctx, 'dateTimeLabel(null)'), '—');
  assert.equal(ev(ctx, 'dateLabel("")'), '—');
  assert.equal(ev(ctx, "dateTimeLabel('not-a-date')"), '—');
});
