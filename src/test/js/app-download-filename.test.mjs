// 다운로드 파일명은 서버의 Content-Disposition에서 가져온다 —
// filename*(UTF-8, 한글 제목) 우선, filename(ASCII) 폴백, 없으면 score-{itemId}.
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
    addEventListener() {}, querySelectorAll: () => [], querySelector: () => el(),
    append() {}, replaceChildren() {}, setAttribute() {}, click() {},
    innerHTML: '', textContent: '',
  });
  const ctx = {
    document: { getElementById: el, createElement: el, addEventListener() {} },
    addEventListener() {},
    history: { pushState() {}, replaceState() {} },
    fetch: async () => ({ status: 404, ok: false, json: async () => ({}) }),
    URL: { createObjectURL: () => 'blob:x', revokeObjectURL() {} },
    setTimeout, clearTimeout, console,
    location: { reload() {} },
  };
  vm.createContext(ctx);
  vm.runInContext(readFileSync(APP_JS, 'utf8'), ctx);
  return ctx;
}

const res = (cd) => ({ headers: new Map([['content-disposition', cd]]) });

test('filename*(UTF-8) 헤더가 있으면 디코드된 한글 파일명을 쓴다', () => {
  const ctx = load();
  const cd = 'attachment; filename="prod-score-001_TRC-1_2026-10-01_00-00-00.pdf"'
    + "; filename*=UTF-8''"
    + encodeURIComponent('에튀드 연습곡_TRC-1_2026-10-01_00-00-00.pdf');
  assert.equal(ctx.downloadFileName(res(cd), '7'),
    '에튀드 연습곡_TRC-1_2026-10-01_00-00-00.pdf');
});

test('filename*이 없으면 ASCII filename을 쓴다', () => {
  const ctx = load();
  const cd = 'attachment; filename="prod-x_TRC-9_2026-10-01_00-00-00.pdf"';
  assert.equal(ctx.downloadFileName(res(cd), '7'),
    'prod-x_TRC-9_2026-10-01_00-00-00.pdf');
});

test('헤더가 없거나 깨지면 score-{itemId}로 폴백한다', () => {
  const ctx = load();
  assert.equal(ctx.downloadFileName({ headers: new Map() }, '7'), 'score-7.pdf');
  assert.equal(ctx.downloadFileName(res('attachment'), '7'), 'score-7.pdf');
  const bad = res("attachment; filename*=UTF-8''%E0%A4%A");
  assert.equal(ctx.downloadFileName(bad, '7'), 'score-7.pdf');
});
