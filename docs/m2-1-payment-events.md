# M2-1 · 모의 결제·환불 이벤트와 권한 상태 전이

## 목표(Plane 이슈 기준)

- 로컬 전용 승인/취소/부분취소 모의 이벤트 API(실 카페24 웹훅이 아님을 명시)
- eventId 중복 방지, 주문 항목별 entitlement 생성·회수, DB 트랜잭션 상태 전이
- 결제 확정 전 다운로드 불가, 동일 eventId 재전송 = 동일 결과
- 역순/불법 이벤트는 안전하게 거부·기록, 부분취소는 대상 항목만 회수

## API

`POST /api/admin/events` — OPERATOR 전용(`/api/admin/**` 기존 보안 규칙 재사용)

```json
{ "eventId": "evt-001", "type": "payment.approved", "orderId": 3 }
{ "eventId": "evt-002", "type": "payment.partially_cancelled", "orderId": 3,
  "orderItemIds": [5] }
{ "eventId": "evt-003", "type": "payment.cancelled", "orderId": 3 }
```

응답: `200` 적용 / `409` 거부 — `{eventId, result, orderStatus, detail}`.
동일 eventId 재전송은 부작용 없이 기록된 동일 결과를 반환(재전송도 200/409 그대로).
단, 동일 eventId에 다른 type/orderId 페이로드가 오면 불일치를 은닉하지 않고 409 거부.

## 상태 전이(보수적)

| 이벤트 | 허용 상태 | 결과 |
|---|---|---|
| `payment.approved` | pending | 주문 `paid`, 항목별 entitlement 생성(active, 5회/30일) |
| `payment.cancelled` | pending | 주문 `cancelled`(결제 전 취소) |
| `payment.cancelled` | paid | 주문 `refunded`, 전 항목 entitlement `revoked` |
| `payment.partially_cancelled` | paid | 지정 항목만 `revoked`, 전항목 회수 시 주문 `refunded` |

거부(rejected → 409, `processed_event`에 기록): 비pending 승인, 환불/취소된 주문의
재환불·재취소, 비paid 부분취소(미정 정책 보류), 타 주문 항목 지정, 없는 주문,
미지/누락 타입(`event_type='unknown'`으로 기록). eventId 자체가 없으면 기록 불가이므로
기록 없이 거부만 반환.

`refunded` 전이 판정: 주문의 모든 항목이 회수됐을 때만. expired/exhausted 등
회수되지 않은 항목이 남으면 주문은 `paid`를 유지한다(환불되지 않은 항목이 있으므로).

## 구현

- `events/PaymentEventService.java` — 주문 행 `SELECT ... FOR UPDATE`로 직렬화된 트랜잭션
  안에서 검증→전이→`processed_event` 기록. eventId PK 중복 삽입 경합 시
  `DuplicateKeyException`을 잡아 승자 커밋을 재조회해 그 기록을 반환(동시 이벤트 안전)
- 승인은 `INSERT ... ON CONFLICT DO UPDATE`로 entitlement를 active로 활성화
  (잔존 revoked/expired 행도 재활성화·만료 갱신)
- `events/AdminEventsController.java` — 요청 매핑·HTTP 코드 변환만 담당
- `V2__processed_event_result.sql` — `processed_event`에 `order_id`, `order_status`,
  `result`(applied/rejected), `detail` 추가 → 거부 이벤트도 감사 추적 가능
- `DemoDataSeeder` — buyer당 pending 주문이 없으면 하나를 시드(buyer-a 2항목,
  buyer-b 1항목)하고 entitlement는 만들지 않음 → 승인 이벤트 플로우를 항상 시연 가능.
  이미 승인된 주문은 건드리지 않는다
- 결제 전에는 entitlement 행 자체가 없으므로 "결제 확정 전 다운로드 불가"가 구조적으로 보장
  (M2-2 다운로드 판정의 전제)

## 테스트/증빙

- `PaymentEventServiceTest` 19건(Testcontainers): 승인 전이·권한 생성, eventId 멱등
  (적용/거부 모두), 페이로드 불일치 거부, 역순 거부·기록, pending 취소→cancelled,
  cancelled 재취소 거부, 전체 환불 회수, 부분취소 대상만 회수/전항목 시 refunded,
  expired 잔여 항목 시 paid 유지, pending 부분취소 거부, 타 주문 항목 거부,
  없는 주문/미지 타입 거부·기록, eventId 누락 기록 없는 거부, type 누락 'unknown' 기록,
  동일 eventId 동시 요청 1회만 적용
- `AuthzIntegrationTest` 추가 2건: buyer/미인증 → 403/401, HTTP 승인→중복→역순 409
- `SchemaMigrationTest` V2 검증: 신규 컬럼 + result CHECK 위반 거부
- 실환경(원격 DB+컨테이너): 승인→paid+권한2건, 동일 eventId 재전송 동일 결과,
  재승인 409, 부분취소 1건 회수·paid 유지, 전체 취소→refunded, buyer 403 확인

## 명시적 보류/한계

- 실 카페24 웹훅·서명 검증은 M4 범위 — 이 API는 로컬 모의 이벤트다
- 부분취소의 결제 전/부분 환불액 정산 등 미정 정책은 거부로 보류
- 다운로드 횟수·만료 판정과 스트리밍은 M2-2/M2-3에서 entitlement를 소비
