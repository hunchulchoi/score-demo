# seq27 — 세션 만료(401) 시 로그인 화면 전환

## 현상

로그인 상태에서 세션이 만료되면(다른 탭 로그아웃, 서버 재시작 등) 주문 클릭 시
`GET /api/orders/{id}`가 401을 돌리지만, 화면은 상세 영역에 "(401)" 오류만
표시하고 헤더에 사용자명·로그아웃 버튼이 그대로 남아 있었다.

## 수정 (`app.js`)

- `api()` 래퍼에서 중앙 처리: 응답이 401이고 `loggedIn` 상태이며
  `/api/auth/**`(로그인 실패·로그아웃과 구분)가 아니면 `expireSession()` 호출.
- `expireSession()`은 멱등 — 사용자명/뷰/선택 상태를 지우고 `login-view`를
  보여주며 인페이지 안내 `세션이 만료되었습니다. 다시 로그인해 주세요.`를
  `login-error`에 표시(alert/confirm 미사용).
- `boot()` 성공 시 `loggedIn=true`, `sessionExpired=false`, 안내 초기화 —
  익명 첫 방문의 `/api/me` 401은 만료 안내를 띄우지 않는다.
- buyer/operator 뷰 공통 — 모든 `/api/**` 호출이 `api()`를 통한다.

## 리뷰 반영 — 세대(epoch) 방어

만료·재로그인 경합을 `sessionEpoch`로 차단한다:

- `expireSession()`과 `boot()` 성공 시 `sessionEpoch++` — 요청은 시작 시점의
  세대를 기억하고, 응답이 다른 세대에 도착하면 `stale`로 표시된다.
- 이전 세대의 늦은 **401**은 새 세션을 다시 만료시키지 않는다
  (`epoch === sessionEpoch`일 때만 만료 처리).
- 이전 세대의 늦은 **200**은 비워진 화면·로그인 화면을 덮어쓰지 않는다
  (각 로더/다운로드가 `stale` 또는 401이면 early return — 401 응답의
  오류 상자 재기록도 방지).

## 테스트

`src/test/js/app-session-expiry.test.mjs` (node:test, vm + DOM/fetch 스텁) —
`./gradlew test`의 `jsTest` 태스크로 연결(node 없으면 SKIPPED):

- 익명 부팅의 `/api/me` 401 → 안내 없이 로그인 화면 유지
- 주문 상세 401 → 로그인 화면 전환 + "만료" 안내 + 헤더 비움 +
  상세 영역 재기록 없음
- 운영자 화면(`/api/admin/orders/{id}` 401) → 동일 전환
- 다운로드 401 → 동일 전환
- 비행 중 요청의 늦은 200 → stale 처리로 화면 덮지 않음
- 이전 세대 요청의 늦은 401 → 재로그인 세션 유지
- 로그인 API 401 → 세션 만료가 아닌 자격증명 오류 유지
- 만료 후 재로그인 → 뷰 복원 + 안내 소거
