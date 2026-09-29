# M4-3 — 카페24 테스트 주문 상태·환불·웹훅 가능 범위 검증

무료 테스트몰(`nettlica`)에서 주문 상태를 Admin API로 읽고, 실시간
웹훅 수신 계약을 M2 모의 결제 이벤트에 매핑한다. 실 PG 승인·부분환불·
운영몰 권한 회수는 검증 범위 밖.

## 주문 조회 (Admin API, `mall.read_order`)

| 항목 | 실측 |
|---|---|
| 엔드포인트 | `GET /api/v2/admin/orders` |
| 필수 파라미터 | `start_date`+`end_date` **또는** `order_id` — 없으면 `422 {"error":{"code":422,"message":"Date range or an order number is required..."}}` (실측) |
| 목록 | `GET /api/admin/cafe24/orders?start_date=&end_date=&limit=` (운영자, 형식 검증 후 통과 — 아니면 `400 BAD_DATE_RANGE`) |
| 단건 | `GET /api/admin/cafe24/orders/{orderId}` (운영자) |
| 응답 정제 | 화이트리스트만 통과 — `order_id`, `order_status`, `payment_method_name`, `paid_date`, 금액 필드, 항목의 `product_no/custom_product_code/quantity`. 구매자명·연락처·주소 등 개인정보는 제거 |
| 인증 처리 | 401 → 토큰 갱신 후 1회 재시도; 429 → Retry-After 1회 대기 후 포기(`RATE_LIMITED`) |
| 실측 | 2026-09-28 `GET /admin/orders?start_date=2026-09-01&end_date=2026-09-29` → `200 {"orders":[]}` (몰에 주문 없음 — 테스트 주문 생성 대기) |

## 웹훅 수신 계약

| 항목 | 값 |
|---|---|
| 수신 경로 | `POST /api/cafe24/webhook/{token}` (공개 — `{token}`은 `CAFE24_WEBHOOK_SECRET`) |
| 출처 검증 | 카페24 웹훅은 **HMAC 서명 없음** → 등록 URL의 시크릿 토큰이 유일한 증명. 토큰 불일치 → 404(존재 은닉). 시크릿 미설정이면 수신은 하되 `verified=false`로 기록해 관측 데이터로만 취급. `resource.mall_id`는 내용 sanity 체크(위조 가능 — 증명 수단 아님) |
| 페이로드 | `{"event_no": <int>, "resource": {"mall_id", "event_shop_no", "event_code", "order_id", ...}}` — 카페24 타입 정의(cafe24-webhook@1.2.0) 기준 |
| 중복 | 고유 eventId 없음 → 내용 해시(`event_no|mall_id|order_id|event_code|시각필드`) 부분유니크로 dedup. 동일 본문 재전송은 `duplicate` + `duplicate_of` 추적. **한계**: 시각 필드는 발신자 조작 가능 — dedup는 "같은 본문의 재전송"만 정확히 잡고, 이벤트 신뢰는 URL 시크릿이 담당 |
| 순서 | 순서 보장 없음으로 간주 — `received_at`로 수신 순서 기록. **전이 적용은 웹훅이 아니라 Admin API 조회 상태를 진실로 간주**(웹훅=알림, 조회=재확인) |
| 방어 | IP별 분당 60건 한도(`429`), 저장 본문은 PII 키(`member_name`·`phone`·`email`·주소·수령인 등) `[REDACTED]` 스트리핑 후 저장, 64KB 초과 거부 |
| ack | 검증 통과는 항상 200 — 카페24 재시도 폭주 방지. 오류는 `Cafe24WebhookException` 코드로 400/403/429 |
| 이력 | `GET /api/admin/cafe24/webhooks` (운영자) — 수신 건·중복·verified·매핑 라벨 조회 |

## event_code → M2 이벤트 계약 매핑

| 카페24 event_code | M2 모의 이벤트 | 전이 |
|---|---|---|
| `paid_order` | `payment.approved` | pending → paid + entitlement 생성 |
| `refund_order`, `cancel_order`, `cancellation_complete`, `cancel_unpaid_order`, `auto_order_cancel`, `return_complete_refunded` | `payment.cancelled` | paid → refunded + 전항목 회수 |
| `create_order`, `unpaid` | (없음 — pending 유지) | 전이 없음 |
| `cancel_order_request`, `return_order_request`, `unrefund_order`, `return_order_process`, `return_order`, `exchange_order_request` | `claim_in_progress` | 신청 단계 — 확정 아님, 관측만 |
| 그 외 (배송/메모 등) | `observed:<event_no>` | 기록만 |

주문 관련 event_no: `90023` 주문접수, `90025` 결제상태 변경, `90026` 취소,
`90029` 환불, `90027` 반품, `90028` 교환, `90024` 배송.

## 구독 설정 (API 없음 — 개발자센터 수동)

`GET /admin/notifications`, `GET /admin/webhooks` 모두 `404 No API found`
(실측) — 웹훅 구독은 Admin API로 등록할 수 없고, 개발자센터 앱 설정에서:

1. 실시간 정보제공 권한 → **주문** 체크
2. 앱 재설치 동의(권한 변경 재동의)
3. 웹훅 URL 등록: `https://score-demo.devfor.link/api/cafe24/webhook/{CAFE24_WEBHOOK_SECRET}`
4. 테스트 발송 기능으로 수신 검증

## 완료 기준 표

| 항목 | 상태 |
|---|---|
| 주문 상태 조회 API 계약(필수 파라미터·응답 형식) | ✅ 실측 (422 계약 + 빈 목록 200) |
| 실 주문 상태 전이 증빙 (입금전→입금확인→취소/환불) | ✅ 실측 — 주문 20260929-0000014, `paid F→T` / `canceled F→T`, 무통장입금(비실결제), §아래 표 |
| 웹훅 수신 엔드포인트·mall_id 검증·중복 제거·매핑 | ✅ 구현 + 단위/통합 테스트(시크릿 URL 검증·레이트리밋·PII 스트리핑 포함) |
| 웹훅 구독/테스트 발송 가능 여부 | ❌ 현재 앱 UI에서 주문 이벤트 미제공 — 앱 이벤트 6종만 표시, Data Bridge에 주문 상태 이벤트 없음(2026-09-29 실측 표 참조). 플랫폼 전체 제한으로 단정하지 않음 |
| 환불완료 vs 취소처리중 구분 | ⚠️ 조회 API의 `paid`/`canceled`만으로 불가 — 관리자 UI에서만 확인. 환불 상세 정규화 미검증 |
| 부분환불·PG 승인·운영몰 회수 | ❌ 범위 밖 (명시) |

## 테스트

- `Cafe24WebhookServiceTest`(11건): 기록·중복·시각 다른 재발생 구분·다른몰
  거부·형식 오류·매핑·verified 플래그·레이트리밋·PII 스트리핑·이력 조회
- `Cafe24OrderServiceTest`(5건): 화이트리스트 정제·빈 목록·날짜 검증·
  422 코드 보존·단건 조회
- `AuthzIntegrationTest`: `/api/cafe24/webhook/*` 공개·관리 경로 운영자 전용

## 남은 작업 (사용자 조치 필요)

1. 개발자센터 앱 설정에서 **주문 실시간 권한** 체크 → 재동의
2. 웹훅 URL `https://score-demo.devfor.link/api/cafe24/webhook` 등록
3. 테스트몰 쇼핑몰에서 무통장입금으로 테스트 주문(기존 상품 9/10번
   또는 재동기화한 DEMO 상품) → `GET /api/admin/cafe24/orders` 증빙
4. 웹훅 테스트 발송 → `GET /api/admin/cafe24/webhooks` 수신 확인

## 2026-09-29 개발자센터 UI·대체 조회 실측

| 확인 항목 | 관찰 결과 | 판단 |
|---|---|---|
| 일반 앱 API 권한 | `SCOREPDF Cafe24 API Test`의 쇼핑몰 운영자 권한에 `mall.read_order`(읽기)가 저장돼 있음 | 주문 조회 scope 확보 |
| 실시간 권한 설정 | App 관리 목록의 개발정보 화면 전체에서 별도 `실시간 정보제공 권한` 체크 섹션을 찾지 못함 | 현재 앱 UI에서 주문 실시간 권한 선택 불가; 계정/앱 유형 원인은 미확인 |
| 일반 앱 WebHook 등록 | 앱 정보 저장, 설치 링크 재실행 후 OAuth 콜백에 연동 완료 표시, 화면 재조회. 이벤트 선택 목록은 앱 자체 이벤트(90077/90078/90079/90157/90158/90159)만 제공. 주문 90023/90025/90026/90029 없음 | 주문 WebHook URL 등록·TEST 발송 불가. 테스트몰/앱 UI에서 미제공으로 관찰했으나 플랫폼 전체 제한으로 단정하지 않음 |
| Data Bridge | 공식 `웹훅 설정` 가이드는 `데이터브릿지 전환측정 이벤트 정보 수신` 경로를 안내. 샘플 목록은 VIEW_CONTENT, BASKET_ADD, INITIATE_ORDERFORM, CREATE_ORDER이며 CREATE_ORDER는 `mall.read_order` 사용. 현재 일반 앱 개발정보에는 해당 등록 섹션이 없고 결제상태·취소·환불(90025/90026/90029)의 대체 이벤트는 문서에서 확인되지 않음 | 주문 완료 전환측정과 주문 상태 웹훅은 별개. 현재 앱에서 대체 등록 불가 |
| 주문 조회 폴링 | 운영자 세션에서 `GET /api/admin/cafe24/orders?start_date=2026-09-01&end_date=2026-09-29&limit=20` → HTTP 200, `count: 0`, `orders: []`. 날짜 없는 호출은 HTTP 400 | API 호출 경로와 빈 목록 응답 확인. 실제 주문/결제/환불 상태 변화는 주문 생성 후 별도 검증 필요 |

따라서 이 테스트 환경의 주문 실시간 수신은 **미검증/현재 UI에서 등록 불가**로 남긴다. 웹훅 수신·상태 전이의 M2/M3 모의 검증을 실제 Cafe24 수신 증빙으로 바꾸어 적지 않는다. 실운영 설계에서는 주문 조회 폴링(상태 재확인, 지연·중복·재시도 및 환불 회수 정책 포함)을 대안으로 두되, 테스트몰에서 무통장입금 등 비실결제 주문을 생성한 뒤 `pending → paid → cancelled/refunded`의 실제 API 상태/응답을 따로 확보해야 한다. WebHook URL 시크릿은 문서/스크린샷에 기록하지 않는다.

참고: [일반 앱 WebHook 안내](https://developers.cafe24.com/app/front/app/develop/webhook/manage), [Data Bridge 샘플 이벤트](https://developers.cafe24.com/app/front/cafe24bridge/setWebhook/sampleWebhook).

## 2026-09-29 무통장입금 DEMO 주문 상태 전이 실측

이 절은 위의 '주문 생성 대기/상태 미검증' 표를 갱신한다. 일반 앱 주문 WebHook 등록 불가/실시간 수신 미검증 판단은 그대로 유지한다.

- 테스트몰 nettlica, 비회원 주문 `20260929-0000014`: [DEMO] 합성 악보 상품 14/15/16 각 1개, 상품 30,000원 + 배송비 2,500원 = 32,500원. 무통장입금 테스트 계좌(기타 / 0000-000-00000 / DEMO 입금금지)를 사용했다. 실제 입금, PG 승인, 환불 송금, 배송은 없었다.
- 조회 경로: 운영자 세션 `GET /api/admin/cafe24/orders/20260929-0000014` (각 단계 HTTP 200). 목록 `GET /api/admin/cafe24/orders?start_date=2026-09-29&end_date=2026-09-29&limit=20`도 최종 HTTP 200, `count: 1`로 같은 주문을 반환했다.

| 관측 단계 (KST) | Cafe24 관리자 UI | 단건 조회 응답의 주요 필드 |
| --- | --- | --- |
| 13:06:45 주문 생성 | 입금전 | `paid: F`, `canceled: F`, `payment_amount: 0.00`, `total_amount_due: 32500.00` |
| 13:10:59 수동 입금확인 | 결제완료/배송준비중 | `paid: T`, `canceled: F`, `payment_amount: 32500.00`, `total_amount_due: 0.00` |
| 13:17:49 전체 취소 접수 | 취소처리중/환불전 | `paid: T`, `canceled: T`, `payment_amount: 0.00` |
| 이후 관리자 환불완료 처리 | 취소 3건, 환불 1건(환불완료, 번호 `C20260929-0000001`, 32,500원) | `paid: T`, `canceled: T`, `payment_amount: 0.00`, `cancel_date: 2026-09-29T13:17:49+09:00` |

환불 완료 표기는 관리자 수동 처리 결과다. 현금 환불 방식은 운영자의 별도 송금이 필요하다고 UI에 표시되지만 이 DEMO에서는 송금하지 않았고, 테스트 사유/처리 메모에도 이를 명시했다. SMS/자동메일 발송은 제외했다. 현재 조회 API의 `paid`/`canceled`/금액만으로는 '취소처리중·환불전'과 '환불완료'를 구분할 수 없다. 환불완료는 관리자 UI에서 별도 확인한 사실이며, 별도 환불 상세 조회·정규화 구현 및 자동 회수 전이는 미검증이다. 이 결과를 실제 PG 승인·정산·환불 검증 또는 실시간 WebHook 수신 증빙으로 해석하지 않는다.
