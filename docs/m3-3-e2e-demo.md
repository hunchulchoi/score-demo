# M3-3 정상·환불·예외 시연 E2E와 증빙

## 목표

시드 → 구매자A 결제 확정 → 개인화 PDF 다운로드 → B와 다른 추적 ID →
횟수 초과/만료/타인 차단 → 환불 후 재요청 차단 → 운영자 감사 로그 확인까지의
E2E를 자동화하고, 각 단계의 증빙을 폴더에 남긴다.

## 두 가지 실행 경로

| 경로 | 명령 | 용도 |
|------|------|------|
| 자동 E2E | `./gradlew test --tests E2EDemoFlowTest` | Testcontainers(PG+MinIO)에서 mock 없이 전체 흐름 관통. 실 PDFBox 워터마크·실 S3 왕복 포함. 산출물은 `build/evidence/m3-3/` |
| 수동 E2E + 증빙 | `./scripts/e2e-demo.sh` | 구동 중인 스택(기본 `http://localhost:8080`, `BASE_URL`로 변경 가능)을 curl로 관통하고 `docs/evidence/m3-3/`에 증빙 저장 |

### 빈 로컬 환경 재현 절차

```bash
docker compose -f compose.yaml -f compose.local.yaml up -d --build   # 완전 로컬 스택(api+postgres+minio)
./scripts/e2e-demo.sh               # 16단계 전부 PASS
```

- 기본 `compose.yaml`은 api만 띄우고 DB/MinIO는 `.env`의 공유 인프라를
  가리킨다. 빈 로컬 재현에는 반드시 `compose.local.yaml` 오버라이드가 필요하다.
- 스크립트는 시드된 pending 주문을 운영자 API로 자동 탐색한다.
- 이미 승인된 주문만 남은 더러운 환경에서는 `docker compose restart api`로
  재기동하면 시더가 새 pending 주문을 심는다.
- 의존 도구: `curl`, `jq`, `python3`(PDF 텍스트 추출), `sips`(렌더, macOS — 없으면 PNG만 생략).

## 단계별 예상 결과 표

| # | 단계 | 예상 HTTP | 화면/본문 | DB 상태 | 객체 |
|---|------|-----------|-----------|---------|------|
| 0 | `GET /actuator/health` | 200 | `status=UP` | — | — |
| 1 | 미인증 `GET /api/orders` | 401 | 빈 본문 | — | — |
| 2 | 로그인 ×3 | 200 | roles 반환, `Set-Cookie: JSESSIONID; HttpOnly; SameSite=Strict` | — | — |
| 3 | 운영자 주문 목록/상세 | 200 | buyer-a/b pending 주문 id·item id 탐색 | `orders.status='pending'`, entitlement 없음 | — |
| 4 | 승인 전 다운로드 | 403 | `ORDER_NOT_PAID` | `download_attempt`에 denied 1건 | — |
| 5 | `payment.approved` | 200 | `result=applied`, `orderStatus=paid` | `orders='paid'`, `entitlement` active 생성 | — |
| 6 | 구매자 주문 상세 | 200 | `status=paid`, `entitlement.status=active`, `remainingDownloads=5` | 위와 동일 | — |
| 7 | 첫 다운로드 | 200 | `application/pdf`, `Content-Disposition: filename*=UTF-8''{제목}_{traceId}_{날짜}_{시각}.pdf`(2026-10-01 변경, 당시 `score-{item}.pdf`), 본문에 `TRC-XXXXXXXXXXXX | 구매일` | `download_count=1`, `watermarked_copy` ready | `copies/{uuid}` 생성 |
| 8 | 주문 상세 재조회 | 200 | `remainingDownloads=4` | `download_count=1` | — |
| 9 | 구매자B 승인+다운로드 | 200 | 다른 `TRC-*` — A와 상이 | B entitlement active, count=1 | B 사본 생성 |
| 10 | A→B 항목 다운로드(IDOR) | 404 | 빈 본문 | 변화 없음(카운트 미소비) | — |
| 11 | 5회 소진 후 재요청 | 403 | `ENTITLEMENT_EXHAUSTED` | count=5=max, 초과 없음 | — |
| 12 | 거부 사유 재현(시드 주문 포함) | 403 | 거부 상태 항목만 골라 시도 — `ENTITLEMENT_EXPIRED`·`ENTITLEMENT_EXHAUSTED`·`ORDER_NOT_PAID` 3종 모두 관측돼야 PASS | 각 거부 `download_attempt` 기록 | — |
| 13 | `payment.cancelled` → 재요청 | 200 → 403 | `orderStatus=refunded` → `ORDER_NOT_PAID` | `orders='refunded'`, entitlement revoked | 사본 객체는 남되 접근 차단 |
| 14 | 운영자 주문 상세 | 200 | `items[].attempts`에 allowed 5건·denied 2건(자동 E2E가 정확히 단언 — 승인 전 거부는 entitlement가 없어 미기록), `copyAttempts` 포함, 객체 키·버킷 미포함 | — | — |
| 15 | 사본 객체 존재 | — | 운영자 상세 `copy.status=ready` — ready는 headObject 검증 후에만 기록되고 7단계에서 실바이트가 스트리밍됐으므로 객체 존재가 전이적으로 입증. 익명 거부는 `verify.sh` | `watermarked_copy.status='ready'` | `copies/{uuid}` 존재 |
| 16 | 렌더 증빙 | — | 원본/사본 PNG 저장 | — | — |

※ DB 상태 열은 운영자/구매자 API 응답으로 확인하는 기대값이다 — 스크립트는
DB를 직접 쿼리하지 않고, SQL 조회가 필요하면 `docker compose exec postgres
psql` 등 별도 수단을 쓴다.

## 증빙 폴더 (`docs/evidence/m3-3/`)

| 파일 | 내용 |
|------|------|
| `transcript.txt` | 전 단계 PASS/FAIL 로그 |
| `NN-*.json` | 단계별 API 응답 본문 |
| `buyerA-order*-item*.pdf`, `buyerB-*.pdf` | 다운로드된 워터마크 사본(실바이트) |
| `original-*.png`, `buyerA/B-render.png` | 원본 vs 워터마크 사본 1페이지 렌더 |
| `14-admin-order-*.json` | 운영자 시점의 시도 이력(객체 키 없음 확인) |

워터마크 추적 ID는 PDF 콘텐츠 스트림에 `TRC-{sha256(order-item:id)[:12]}`로
기록된다. 스크립트는 FlateDecode 스트림을 해제해 실제 텍스트를 추출하고,
A/B 사본의 ID가 다른지 검증한다. 자동 E2E는 `PDFTextStripper`로 동일 검증을
한다.

## 명시적 한계

- 이 플로우는 **합성 데모**다 — 실 PG사 웹훅/Cafe24 연동이 아니라
  `/api/admin/events` 모의 이벤트로 결제·환불을 대체한다.
- 다운로드된 PDF 자체는 회수 불가 — 환불은 *이후 요청*만 차단한다(M2-4).
- `ENTITLEMENT_EXHAUSTED`(status 전이)와 `DOWNLOAD_LIMIT_EXCEEDED`(카운트
  초과) 두 코드가 공존한다 — 스크립트는 둘 다 허용.

## 시연용 시도 이력·사본 실패 시드 (2026-09-29 추가)

운영자 화면이 켜지자마자 사유별 이력이 보이도록 `DemoDataSeeder`에
`seedAttemptHistory()`를 추가했다(전부 멱등, `SEED_ENABLED=true`일 때):

| 상태 주문 | 심어진 download_attempt |
|---|---|
| 환불 prod-score-004 (revoked) | allowed×1 + denied `ORDER_NOT_PAID` |
| 만료 prod-score-005 | allowed×1 + denied `ENTITLEMENT_EXPIRED` |
| 소진 prod-score-006 (2/2) | allowed×2 + denied `ENTITLEMENT_EXHAUSTED` |

사본 실패 이력(`copy_attempt`): prod-score-006에 `upload/S3_ERROR`
(retryable), prod-score-007에 `render/PDF_REJECTED`(non-retryable).

**설계상 기록되지 않는 것**: `NOT_FOUND`(타인/없는 주문)는 존재 은닉
경로라 entitlement FK 없이 download_attempt에 남길 수 없다 — 의도된
동작이며 앱 로그로만 확인된다. `allowed`는 download_count와 합을
맞춘다(소진 2/2 = allowed×2).

### 시도 이력 시각 정렬 (seq31)

시드 이력의 `attempted_at`은 권한의 무효화 시각을 앵커로 잡는다 —
`allowed`는 `revoked_at`/`expires_at` **이전**, `denied`는 **이후**로
배치해 운영자 화면이 '허용 → 회수/만료 → 거부' 순으로 읽힌다. 재실행
시 잘못된 시각의 기존 행은 삽입이 아니라 UPDATE로 목표 시각에
정규화되므로 중복·역전이 생기지 않는다.
