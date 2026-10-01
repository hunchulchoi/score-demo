# M2-5 · 구매자·운영자 최소 시연 화면과 다운로드 이력

## 목표(Plane 이슈 기준)

- 구매자가 자신의 결제/권한/남은 횟수/만료와 다운로드 결과를 보는 최소 UI
- 운영자가 주문 항목·사본·실패 사유·시도 이력을 조회하는 읽기 전용 화면
- 화면 전체에 합성 데이터 데모 표시, 미인증 관리자 조회 차단
- 정상 다운로드와 거부 사유(결제 전·타인·만료·초과·환불)를 UI에서 재현하고
  시도 이력과 대응. 원본 객체 링크는 UI/네트워크에 노출 금지

## 구현

### 정적 셸(`src/main/resources/static/`)

- `index.html` + `app.js` + `style.css` — 최소 SPA. 상단에
  "DEMO — 모든 데이터는 합성" 배너 상시 표시.
- 셸은 공개(`/`, `/index.html`, `/app.js`, `/style.css` permitAll)지만
  **모든 데이터는 인증된 `/api/**`에서만** 온다 — 셸 자체에 데이터 없음.
- 로그인 → `/api/me`의 역할로 뷰 분기:
  - **BUYER**: 주문 목록 → 상세(항목별 entitlement 상태·남은/최대 횟수·만료·
    사본 상태) → 항목별 "PDF 다운로드" 버튼. 성공 시 blob 저장, 거부 시
    코드를 한글 사유로 표시 후 남은 횟수 갱신.
    (2026-10-01) 버튼은 진행 중 `disabled` + `inflightDownloads` Set 가드로
    중복 클릭·리렌더된 새 버튼의 재클릭을 모두 차단 — 서버는 요청마다 횟수를
    차감하므로 더블클릭이 카운트를 중복 소비하지 않게 한다. 완료 후에는 다시
    다운로드 가능. 또한 `boot()` 진입 시 `history.pushState` + `popstate`
    재-push로 뒤로가기가 앱 바깥(빈 화면)으로 나가지 않게 가둔다 —
    미인증 로그인 화면에서는 뒤로가기가 정상 동작한다.
  - **OPERATOR**: 전체 주문 → 상세(항목별 entitlement·사본 메타·
    download_attempt 이력 표) 읽기 전용.

### API

- `GET /api/orders/{id}` 확장 — 항목에 `entitlement{status, expiresAt,
  maxDownloads, downloadCount, remainingDownloads}`와 `copyStatus` 추가.
  객체 키·버킷명은 응답에 포함하지 않는다.
- `GET /api/admin/orders/{id}` 신규(OPERATOR) — 주문 + 항목별 entitlement
  (revokedAt 포함) + 최신 사본 메타(status·assetVersion·checksum·generatedAt)
  + 시도 이력(decision·reason·attemptedAt). 없는 주문 404.
- `GET /api/admin/orders` 목록도 `buyerId` 등 camelCase로 정규화 — 상세와
  응답 키를 통일.
- `DemoDataSeeder` 확장 — buyer-a에게 거부 재현용 주문 3종을 멱등 시드:
  환불됨(revoked)·paid+만료 경과(active+과거 expires_at)·paid+횟수 소진.
  pending 주문(결제 전)과 buyer-b 주문(타인)은 기존 시드로 재현된다.
- 다운로드는 기존 M2-3 스트리밍 엔드포인트 그대로 — UI는 blob로 받아 저장.
  직접 MinIO URL·presigned URL·객체 키는 어느 화면/API에도 노출되지 않는다.

## 테스트/증빙

- `AuthzIntegrationTest` 추가:
  - 구매자 상세에 entitlement·남은 횟수·만료·사본 상태 포함 + 객체 키 문자열 부재
  - 운영자 상세에 attempts(decision/reason/attemptedAt)·사본 메타 포함 +
    구매자 403 / 미인증 401 / 없는 주문 404 + 객체 키 부재
  - `/`·`/app.js`·`/style.css` 비인증 200 + DEMO·합성 표기 + 버킷/키 문자열
    부재, 허용 목록 밖 경로는 401
  - `/api/me`의 `roles: ["ROLE_*"]` 계약 단언(프런트 역할 분기 의존)
  - 확장된 상세 API도 타인 주문 404 유지(A/B 분리 회귀)
- `DemoDataSeederTest` — 거부 상태 3종 시드 + 재실행 멱등
- 실환경: `/` HTML 서빙, buyer-a 주문 상세(remaining 4/5), 운영자 주문6 상세
  (refunded + revoked + allowed→denied 이력 + 사본 메타), 미인증 401/구매자 403,
  시드된 주문으로 거부 재현 — order7 `ORDER_NOT_PAID`, order8
  `ENTITLEMENT_EXPIRED`, order9 `ENTITLEMENT_EXHAUSTED`

## 화면 시나리오 재현 가이드

- 정상: buyer-a 로그인 → paid 주문 상세 → 다운로드 → PDF 저장, 남은 횟수 감소
- 거부 재현: 결제 전(pending) 주문 → `ORDER_NOT_PAID`; 타인 주문 ID → 404;
  횟수 소진 → `ENTITLEMENT_EXHAUSTED`/`DOWNLOAD_LIMIT_EXCEEDED`;
  환불 → 운영자가 이벤트 전송 후 `ORDER_NOT_PAID`
- 운영자 화면에서 같은 시도가 download_attempt 이력으로 대응되는 것을 확인

## 시각 표기 (2026-09-29 추가)

API는 모든 시각을 UTC ISO-8601(`Z`)로 반환하고, 화면은
`Intl.DateTimeFormat`(timeZone `Asia/Seoul`)로 변환해 표시한다.
날짜만 보이는 자리는 KST 기준 날짜, 시각 자리는
`YYYY-MM-DD HH:mm:ss KST` 형식 — UTC 새벽/저녁의 날짜 경계도 KST로
맞춰진다. 검증은 `app-kst.test.mjs`가 vm에서 직접 평가한다.
