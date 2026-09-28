# M4-2 — 합성 상품 Admin API 등록·갱신·조회

합성 악보 상품(asset 테이블 기준, 최대 3건)을 카페24 테스트몰 Admin API로
등록·조회·갱신·정리한다. 자체 외부키는 `custom_product_code`에 싣고,
반환된 `product_no`는 `cafe24_product_map`에 저장해 같은 피드를 재처리해도
중복 상품이 생기지 않게 한다. 발주사 운영몰·실카탈로그는 사용하지 않는다.

## 구성요소

| 구성요소 | 파일 | 역할 |
|---|---|---|
| 서비스 | `Cafe24ProductService` | 피드 생성, 멱등 upsert, advisory lock 직렬화, 429 백오프, 401→갱신→재시도, 정리(삭제→비노출 폴백) |
| 컨트롤러 | `Cafe24ProductController` | sync/list/cleanup 엔드포인트 + 예외→`{"code"}` 매핑 |
| 스키마 | `V7__cafe24_product_map.sql`, `V8__..._hidden.sql` | `external_key`↔`product_no` 매핑(UNIQUE), `(product_id, asset_version)` 복합 FK, `hidden` 상태 |

## 엔드포인트 (OPERATOR 전용)

| 메서드 | 경로 | 동작 |
|---|---|---|
| POST | `/api/admin/cafe24/products/sync?limit=3` | asset 최신 버전 피드(기본/최대 3건)를 멱등 등록·갱신 → `{created,updated,unchanged,skipped,failed[]}` |
| GET | `/api/admin/cafe24/products` | 매핑 목록 — externalKey·productId·assetVersion·productNo·status·lastError |
| POST | `/api/admin/cafe24/products/cleanup` | 매핑 상품 전부 DELETE → 실패 시 `display=F,selling=F` 비노출 폴백 → `{deleted,hidden,failed[]}` |

## 외부키·버전 매핑 규칙

- `externalKey = "DEMO-" + product_id.toUpperCase()` — 카페24
  `custom_product_code` 제한(최대 40자) 이내.
- 매핑 행의 `(product_id, asset_version)`은 `asset` 테이블 복합 FK —
  존재하지 않는 원본 버전을 가리키는 매핑은 DB가 거부한다.
- `product_no`에 UNIQUE 제약 — 하나의 카페24 상품이 두 외부키에 매핑되지
  않는다.

## 멱등 upsert 동작

항목별 `pg_try_advisory_xact_lock(hashtextextended(external_key))`으로
검색→생성→매핑 구간을 직렬화한다(잠금 실패 시 `SYNC_IN_PROGRESS`로
항목 실패 — 동시 sync가 upstream 중복을 만들지 않는다).

1. 매핑 행이 `deleted`/`hidden`이면 `skipped` — 정리된 상품을 자동
   부활시키지 않는다(재등록하려면 매핑 행을 지우고 sync)
2. `product_no`로 `GET /admin/products/{no}` → 404면 재검색으로 이어감
3. `GET /admin/products?custom_product_code={key}` — 카페24의 이 검색은
   **부분일치**이므로 결과에서 `custom_product_code` 완전 일치만 채택.
   일치가 복수면 `MAP_CONFLICT`로 실패(자동 갱신 금지)
4. 없으면 `POST /admin/products` `{"request":{...}}` → `registered`.
   201인데 `product_no`가 없으면 `UPSTREAM_MALFORMED` 실패(저장하지 않아
   다음 sync의 재생성으로 upstream 중복이 생기지 않게 함)
5. 있으면 `product_name`/`description`/`price`(BigDecimal 비교)/
   `display` 비교 → 다르면 `PUT` → `updated`, 같으면 `unchanged`

## 보내는 필드 (쓰기 본문 `{"request":{...}}`)

`shop_no=1`, `product_name`, `description`, `price`, `supply_price`,
`display=T`, `selling=T`, `custom_product_code`. 이름·설명에 "DEMO/합성"
표기로 실상품과 구분한다. 카테고리·이미지·디지털상품 유형 등의 추가 필드는
라이브 호출에서 수용 여부를 확인해 기록한다(§실측).

## 호출 제한·인증 대응

- **429**: `Retry-After`(초) 우선(상한 10초), 없으면 `500ms×attempt`로
  최대 3회 시도. 소진 시 `RATE_LIMITED`로 항목만 실패하고 계속 진행.
  (카페24 문서상 상품 API 40calls/sec + 10분 쿼터 3,000회)
- **401**: 토큰 갱신(`refresh()`) 후 1회만 재시도 — 429 재시도 예산과
  분리. 갱신도 실패하면 `REAUTH_REQUIRED` → HTTP 409.
- **그 외 오류**: `UPSTREAM_{status}` + upstream `error.code`를 붙인
  코드(`UPSTREAM_400_INVALID_FIELD`)로 `last_error`·응답에 기록.
  upstream `message`/`more_info`는 싣지 않는다.

## 정리 절차

`cleanup()`은 매핑(`deleted` 제외)을 순회하며 `DELETE /products/{no}`:
- 2xx 또는 404 → `deleted`
- 삭제 실패 → `PUT {display:F, selling:F}` 비노출 폴백 → `hidden`
  (deleted와 구분해 상태 조회에서 비노출 잔존을 확인 가능)
- 둘 다 실패 → `failed` + 코드
- 비노출만으로 정리된 상품은 몰 관리자 화면에서 수동 삭제한다(절차)

## 실 upstream 증빙 (2026-09-28, 테스트몰 `nettlica`)

OAuth 동의 완료 후 실제 Admin API로 전 체인을 검증했다:

| 단계 | 호출 | 실측 결과 |
|---|---|---|
| 연결 확인 | verify → `GET /admin/products?limit=1` | `{"status":"ok","upstreamStatus":200}` |
| 생성 | `POST /sync` → `POST /admin/products` ×3 | `created=3`, product_no **11/12/13** |
| 조회 | `GET /admin/products/11` 직접 호출 | `custom_product_code=DEMO-PROD-SCORE-001`, `price=10000.00` — 외부키 정착 확인 |
| 가격 드리프트 | upstream PUT price→7777 후 sync | `updated=1, unchanged=2` — 드리프트 감지 후 원복 |
| 멱등 | sync 재실행 | `unchanged=3`, POST/PUT 없음 — 중복 0 |
| 정리 | `POST /cleanup` → DELETE ×3 | `deleted=3` — 목록·검색에서 소거 확인 |

### 실측으로 확인된 사실 (문서/관례와 달랐던 것 포함)

- **API 버전은 앱이 정한다**: 개발자 앱의 default version `2026-09-01`.
  `X-Cafe24-Api-Version: 2025-03-01`로 요청하면
  `{"error":{"code":400,"message":"... not available ..."}}` —
  `.env`의 `CAFE24_API_VERSION`을 앱 버전에 맞춰야 한다.
- **`GET /admin/mall`은 존재하지 않음** (404 "No API found") —
  연결 검증(verify)은 `GET /admin/products?limit=1`으로 바꿨다.
- **DELETE는 소프트 삭제**: 삭제된 상품은 `GET /products` 목록과
  `custom_product_code` 검색에서 제외되지만 `GET /products/{no}`로는
  레코드가 조회된다(`display/selling` 플래그도 유지). 비노출 폴백과는
  별개의 동작이며, 쇼핑몰 카탈로그에서 사라진 것으로 정리 완료를 판정.
- **요청 봉투 `{"request":{...}}` 정상 수용** — shop_no/name/price/
  display/selling/custom_product_code 조합으로 생성·갱신 모두 성공.
- `price_excluding_tax`는 upstream이 자동 계산해 채운다(10000 → 9091).
- 실패 경로도 실측: 버전 오기 전 호출이 `UPSTREAM_400_400`으로
  `last_error`에 기록됐고, 다음 sync에서 정상 재시도로 복구됐다.

## 미검증 (남은 것)

- 이미지(`POST /products/images`), 카테고리 배정, 미리보기 연결은
  지원 범위 확인 대상 — MVP 피드에는 미포함.
- 429 실측(테스트몰에서 유도 불가) — 로직은 mock 테스트로만 검증됨.

## 테스트

`Cafe24ProductServiceTest`(20건, Testcontainers PG + MockRestServiceServer):
- 생성: 검색 빈결과 → POST → product_no 매핑 저장
- 멱등성: 재동기화 시 GET만(POST/PUT 없음을 server.verify로 단언)
- 변경 감지: price 변경 → PUT + `updated`; 숫자형 price `12000` ↔
  `"12000.00"` 동일값은 PUT 없음
- 채택: upstream에 custom code 존재 → product_no 채택, POST 없음
- 부분일치 방어: `DEMO-PROD-SCORE-001-OLD`만 반환되면 채택하지 않고 생성
- 충돌: 완전일치 복수 → `MAP_CONFLICT`, POST 없음
- 재생성: 매핑 상품 404 → 재검색 → POST로 새 product_no
- tombstone: `hidden` 매핑은 sync가 `skipped` — upstream 호출 0건
- 동시성: 두 스레드 sync → POST 정확히 1회, 나머지 `SYNC_IN_PROGRESS`
  (advisory lock)
- 무결성: 201인데 product_no 없음 → `UPSTREAM_MALFORMED`, product_no
  미저장으로 재POST 중복 방지
- 429: Retry-After 백오프 후 성공 / 소진 시 `RATE_LIMITED` 항목만 실패
- 401: 토큰 갱신 후 1회 재시도 성공
- 오류 코드 보존: upstream `error.code`가 `last_error`에 `UPSTREAM_400_*`
  형태로 기록
- 정리: DELETE·404→deleted / DELETE 실패→비노출(`hidden` 기록) /
  전부 실패→failed
- 외부키 형식·매핑 응답에 토큰/시크릿 비노출

`AuthzIntegrationTest.cafe24EndpointsAuthorization`: 상품 경로
미인증 401 / 구매자 403(GET·sync POST·cleanup POST) / 운영자 200.
