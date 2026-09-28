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
| 웹훅 수신 엔드포인트·mall_id 검증·중복 제거·매핑 | ✅ 구현 + 단위/통합 테스트 |
| 웹훅 구독/테스트 발송 가능 여부 | ⏳ 개발자센터 설정 필요(API 불가 실측 확인됨) |
| 실 주문 시나리오 수신 증빙 | ⏳ 테스트 주문 생성 후 |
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
