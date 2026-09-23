# M2-2 · 다운로드 API의 인증·소유권·만료·횟수 판정

## 목표(Plane 이슈 기준)

- `GET /api/orders/{orderId}/items/{itemId}/download`가 인증 주체로 주문 소유권을 확인
- paid/active, expiresAt, maxDownloads, 사본 준비 상태를 판정
- 타인 ID·객체 키 직접 접근 경로 없음, 존재 여부 누출 최소화(404 통일)
- 실패 이유는 안정된 코드 + 감사 로그, 만료 경계·재다운로드 규칙은 설정으로 명시

## API

`GET /api/orders/{orderId}/items/{itemId}/download` — BUYER 전용, 세션 인증.

| 상황 | HTTP | code |
|---|---|---|
| 타인 주문 / 없는 주문 / 타 주문 항목 | 404 | `NOT_FOUND` (구분 없이 통일) |
| 주문이 paid 아님(pending/cancelled/refunded) | 403 | `ORDER_NOT_PAID` |
| entitlement 없음 | 403 | `ENTITLEMENT_MISSING` |
| entitlement revoked / expired / exhausted | 403 | `ENTITLEMENT_REVOKED` / `ENTITLEMENT_EXPIRED` / `ENTITLEMENT_EXHAUSTED` |
| entitlement 알 수 없는 상태 | 403 | `ENTITLEMENT_INACTIVE` |
| `expires_at` 경과 | 403 | `ENTITLEMENT_EXPIRED` |
| `download_count >= max_downloads` | 403 | `DOWNLOAD_LIMIT_EXCEEDED` |
| 사본 미준비/생성 실패 | 403 | `COPY_NOT_READY` |
| 허용 | 200 | `ALLOWED` + `remainingDownloads`, `expiresAt` |

- 미인증 → 401(기존 보안 규칙). 응답 본문에 객체 키·URL 없음 — private 객체 경로 비노출.
- 허용 시 현재는 판정 JSON을 반환한다. 실제 PDF 스트리밍과 카운트 차감은 M2-3에서
  같은 경로로 확장한다.

## 판정 규칙(설정으로 명시)

- `score.download.expiry-inclusive`(기본 `false`, `application.yml`에 명시):
  `expires_at` 시각부터 거부(exclusive 경계). `true`면 그 시각까지 허용.
- 재다운로드 규칙(코드 고정): 성공적 전송 1회당 `download_count` 1회 소비
  (차감은 M2-3 전송 시점). 거부된 요청은 카운트를 소비하지 않고 감사 행만 남는다.

## 구현

- `downloads/DownloadService.java` — `evaluate(orderId, itemId, buyerId)`:
  소유권 조인(`o.buyer_id = principal`) → 주문 상태 → entitlement 상태/만료/횟수
  → `CopyService.getOrCreate`로 사본 준비 확인(없으면 여기서 생성, 진행 중이면 완료 대기).
  거부는 `download_attempt`에 `denied`+코드로 기록(entitlement가 없으면 FK 때문에
  행 대신 order/item 식별자를 로그로 남김; 404 경로도 식별자 로그).
  `Clock` 주입으로 만료 경계를 테스트 가능하게 함.
  `expires_at`은 JDBC 반환 타입(Timestamp/OffsetDateTime)을 모두 허용하고
  `Instant`로 변환, 응답은 ISO-8601.
- `downloads/DownloadController.java` — 판정 → HTTP 매핑만.
- `downloads/DownloadProperties.java` — `score.download.*` 설정 바인딩.
- `config/TimeConfig.java` — `Clock` 빈.

## 테스트/증빙

- `DownloadServiceTest` 18건(Testcontainers): IDOR/미존재/타 주문 항목 404 통일,
  pending·cancelled·refunded(사본 준비돼도) 거부, entitlement 없음(감사 행 없음 확인)/
  revoked/expired/exhausted 상태, 만료 경계 exclusive·inclusive(설정), 횟수 0/4/5,
  사본 failed·생성 예외, allowed·denied 감사 기록
- `AuthzIntegrationTest` 추가: 미인증 401, IDOR 404, ENTITLEMENT_MISSING 403,
  ALLOWED 200(remainingDownloads)
- 실환경: pending→403 ORDER_NOT_PAID, refunded→403(사본 존재해도), paid+active→
  200 ALLOWED(실제 MinIO 워터마크 사본 생성 확인), IDOR→404, 미인증→401

## 한계

- 카운트 차감·동시성은 M2-3 범위 — 판정은 `download_count < max_downloads`만 본다
- 실제 바이트 스트리밍은 M2-3. 현재 허용 응답은 판정 JSON이다
