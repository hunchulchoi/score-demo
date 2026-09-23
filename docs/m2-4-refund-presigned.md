# M2-4 · 환불 즉시 차단과 presigned URL 재사용 한계

## 목표(Plane 이슈 기준)

- 환불 처리 후 API를 통한 새 다운로드를 즉시 차단
- 선택 실험: 짧은 MinIO presigned URL을 발급해 만료 전 재사용·환불 후 잔여
  유효시간을 측정하고, 기본 경로에 사용하지 않는 이유를 기록
- 이미 구매자가 받은 PDF는 회수 불가임을 명시

## 환불 즉시 차단

별도 구현 없이 M2-1 상태 전이 + M2-2/3 게이트 조합으로 보장된다:

- `payment.cancelled`(paid 주문) → 주문 `refunded` + 전 항목 entitlement
  `revoked` (같은 트랜잭션)
- 다음 다운로드 요청부터 `evaluate()`의 주문 상태 검사가 `ORDER_NOT_PAID`로
  즉시 거부(403). 판정↔차감 경합도 조건부 UPDATE의 `orders.status='paid'`
  재확인이 차단(M2-3). 카운트는 더 차감되지 않는다.
- **단, 이미 전달된 PDF는 회수 불가** — 다운로드된 파일 자체는 로컬에 남는다.
  서버가 회수할 수 있는 것은 "앞으로의 다운로드"뿐이다.

## presigned URL 실험 — 왜 기본 경로에 쓰지 않는가

운영자 전용 실험 엔드포인트 `POST /api/admin/experiments/presign`
(`{orderItemId, ttlSeconds}`, ttl 1~3600s)로 ready 사본의 presigned GET
URL을 발급한다. 발급된 URL은 세션 밖에서도 동작하므로 이중으로 잠근다:
`score.experiments.enabled=true` opt-in(기본 비활성, compose 로컬만 켬) +
발급 시 `orders.status='paid'` + `entitlement='active'` + ready 사본을
요구해 환불·회수된 주문에는 새 URL을 내주지 않는다.
발급 자체는 다운로드 카운트·감사 로그를 소비하지 않는다.

측정 결과:

| 시나리오 | 결과 | 검증 위치 |
|---|---|---|
| 만료 전 같은 URL로 반복 GET | 모두 200 — **횟수 제한 없음** | 단위 테스트(MinIO) + dev |
| TTL 경과 후 GET | 403 `Request has expired` — 만료는 MinIO가 강제 | 단위 테스트 + dev |
| 발급된 URL의 서버 상태 의존성 | 없음 — presigner 폐기 후에도 200(자기완적) | 단위 테스트(MinIO) |
| 환불(entitlement revoked) 후 GET | **여전히 200** — 잔여 유효시간만큼 유효 | dev 실환경 |
| 발급 시 서버 권한 재확인 | 없음 — URL 자체가 인증 | 코드/문서 |

결론: presigned URL은 발급 순간 게이트를 영구 우회한다. URL 만료 전까지는
환불·회수·횟수 제한이 전혀 적용되지 않고, URL 유출 시 정책 우회가 된다.
또한 `X-Amz-Credential`에 접근 키 ID가 노출된다. 따라서 **기본 경로는
서버 스트리밍(M2-3)만 사용**하고 presigned는 실험용으로만 둔다.
만약 향후 도입한다면 TTL을 초 단위로 제한하고 "환불 후 잔여 유효시간 노출"을
감수한다는 전제가 필요하다.

## 구현

- `storage/PresignedUrlService` — `S3Presigner`(S3Config에 빈 추가)로 copies
  버킷 GET URL 발급. 실험 전용, 구매자 경로 미사용.
- `downloads/AdminPresignController` — `POST /api/admin/experiments/presign`.
  `@ConditionalOnProperty(score.experiments.enabled)` + paid/active 검사 후
  ready 사본의 최신 `asset_version` 키를 서명. 사본 없음 404, 비유효 주문 403.

## 테스트/증빙

- `AuthzIntegrationTest.refundImmediatelyBlocksDownload` — 다운로드 200 →
  `payment.cancelled` → 다음 요청 403 `ORDER_NOT_PAID` + 카운트 불변 +
  entitlement `revoked` 단언
- `AuthzIntegrationTest.presignExperimentIsOperatorOnly` — 미인증 401 /
  구매자 403 / 사본 없음 404 / 운영자 발급 성공 + `X-Amz-Expires` +
  카운트·감사 미소비
- `AuthzIntegrationTest.presignRejectsRefundedOrInactiveOrder` — revoked →
  403 `ENTITLEMENT_INACTIVE`, refunded → 403 `ORDER_NOT_PAID`
- `PresignedUrlExperimentTest`(MinIO 컨테이너) — 만료 전 재사용 200×2,
  TTL 1s 경과 후 403 expired(폴링), 발급자 폐기 후에도 URL 유효(서버 상태 무관)
- 실환경: 주문6 다운로드 200 → presigned 120s 발급·재사용 200 → 환불 →
  API 다운로드 403, **presigned URL은 잔여 유효시간 동안 여전히 200** →
  ttl=1 발급 후 2s 경과 시 403 확인
