# M3-1 생성·저장·스트리밍 실패 재시도와 일관성

## 목표

사본 생성 파이프라인의 실패를 단계별로 분류해 오류 코드와 retryable 여부를 기록하고,
제한된 자동 재시도와 운영자 수동 재처리 경로를 제공한다. 실패 후에도 entitlement·
다운로드 카운트의 일관성이 유지되어야 한다.

## 실패 분류 (`CopyService`)

생성 파이프라인은 단계(`Stage`)를 추적하고, 예외 발생 지점과 유형으로 오류를 분류한다.

| stage  | 발생 지점                     | code                | retryable | 근거 |
|--------|------------------------------|---------------------|-----------|------|
| fetch  | 원본 객체 getObject          | `ORIGINAL_MISSING`  | false     | 원본 없음은 결정적 — 재시도해도 동일 |
|        |                              | `S3_ERROR`          | true      | 스토리지 일시 장애 가능 |
| render | 워터마크 적용(입력 가드·PDFBox) | `PDF_REJECTED`      | false     | M1-4 정책 거부 — 결정적 입력 |
|        |                              | `RENDER_ERROR`      | false     | 손상/비지원 PDF — 재시도해도 동일 |
| upload | 사본 putObject/head 검증     | `S3_ERROR`          | true      | |
|        |                              | `COPY_VERIFY_FAILED`| true      | 업로드 결과 불일치 — 재시도로 회복 가능 |
| commit | ready 확정 UPDATE            | `DB_ERROR`          | true      | |
|        |                              | `COMMIT_ERROR`      | true      | |
| wait   | generating 선점 대기 타임아웃 | `GENERATING_TIMEOUT`| true      | 다음 요청이 재시도 역할 |

모든 실패는 `copy_attempt` 감사 테이블(V3 마이그레이션)에
`order_item_id / stage / code / retryable / detail / created_at`로 기록된다.
`watermarked_copy` 행은 실패 시 삭제되므로(고아 방지), 실패 이력은 이 테이블이
유일한 잔존 기록이다. 감사 INSERT 자체가 실패하면 warn 로그만 남기고 생성 흐름은
계속된다(감사 유실이 기능 실패가 되지 않음).

## 재시도 정책

- `retryable=true` 실패는 같은 generating 행·객체 키로 최대 `MAX_GENERATION_ATTEMPTS=2`
  회까지 재시도(150ms 백오프). 재시도 시도마다 `copy_attempt`에 기록된다.
- `retryable=false`(손상/비지원 PDF, 원본 분실)는 즉시 실패 — 무의미한 재시도 없음.
- 한도 소진 또는 비재시도 실패 시 `watermarked_copy` 행과 업로드된 객체를 모두
  정리한 뒤 원인 예외를 전파한다. 다음 다운로드 요청이 자연 재시도가 된다.
- 동시 요청은 여전히 UNIQUE 제약으로 하나의 생성에 수렴하고, 실패 후 동시 재시도도
  사본 하나로 수렴한다.

## 수동 재처리 경로

`POST /api/admin/copies/{orderItemId}/reprocess` (ROLE_OPERATOR)

- 성공 → `200 {orderItemId, productId, assetVersion, status:"ready"}`
- 없는 항목 → `404 {code:"ORDER_ITEM_NOT_FOUND"}`
- 생성 실패 → `500 {code:"GENERATION_FAILED"}` — 실패 상세는 `copy_attempt`에 남는다
- 응답에 객체 키·버킷 등 스토리지 식별자는 포함하지 않는다.

## 운영자 가시성

`GET /api/admin/orders/{id}`의 항목에 `copyAttempts` 배열을 추가했다
(`stage/code/retryable/detail/createdAt`) — 실패 사유와 재시도 가능 여부를
운영자 화면에서 확인할 수 있다.

## 실패 후 일관성

- 생성 실패는 다운로드 판정에서 `COPY_NOT_READY` 거부로 매핑된다 — 깨진 PDF나
  미검증 사본이 전달되지 않는다.
- 다운로드 카운트는 S3 스트림이 열리고 조건부 UPDATE가 성공한 뒤에만 차감되므로
  (M2-3), 생성·저장 실패는 카운트를 소비하지 않는다.
- entitlement 상태와 주문 상태는 생성 실패와 무관하게 유지된다.

## 스트리밍 실패

다운로드 카운트는 "응답 시작" 시점에 소비된다(M2-3 정책). 스트리밍 도중
클라이언트/스토리지 연결이 끊기면 카운트를 되돌리지 않으며 재요청은 새 카운트를
소비한다. M3-1에서는 이 중단을 감사로 기록한다 — `download_attempt`에
`decision='failed', reason='STREAM_INTERRUPTED'` 행을 추가한다(V4 마이그레이션으로
decision CHECK를 `allowed/denied/failed`로 확장). 한 요청에는 차감 시점의
'allowed' 행과 중단 시점의 'failed' 행이 함께 남아, 시작-중단 이력을 구분할 수 있다.

## 감사 detail 정제

`copy_attempt.detail`에는 예외 메시지가 들어가지만, 저장 전에 사본 객체 키·원본
객체 키·버킷 이름을 `<key>`/`<bucket>`으로 치환하고 500자로 제한한다 —
운영자 상세 API에서도 스토리지 식별자가 노출되지 않는다.

## 재처리 응답

`POST /api/admin/copies/{orderItemId}/reprocess` 실패 시
`{code:"GENERATION_FAILED", lastStage, lastCode, retryable}`를 반환한다 —
가장 최근 `copy_attempt`의 분류를 함께 보여줘 운영자가 조치 방향
(재시도 가능한 일시 장애인지, 원본/PDF 자체 문제인지)를 알 수 있다.

## 검증

`CopyServiceTest` (Testcontainers PG + 가짜 S3):

- `s3UploadFailureRecordedAsRetryableAndBounded` — 503 업로드 실패 ×2 기록,
  행·객체 정리, 복구 후 재시도 성공
- `retryableFailureSucceedsOnSecondAttempt` — 1회 실패 후 재시도 성공
- `corruptedOriginalRecordedAsNonRetryableRenderFailure` — render/비재시도 1회
- `missingOriginalRecordedAsNonRetryableFetchFailure` — fetch/`ORIGINAL_MISSING`
- `dbCommitFailureRecordedAndRecoveredOnRetry` — 확정 UPDATE 1회 실패→재시도 성공,
  commit/`DB_ERROR` 기록
- `dbCommitExhaustionCleansUpAndPropagates` — 재시도 한도 소진 시 정리+전파
- `generatingWaitTimeoutRecorded` — wait/`GENERATING_TIMEOUT` 기록
- `concurrentRetryAfterFailureConvergesToSingleCopy` — 실패 후 동시 재시도 수렴
- `interruptedRetryCleansUpGeneratingRow` — 재시도 대기 중 인터럽트도
  generating 행·객체를 정리해 다음 호출이 즉시 재생성 가능
- `verificationFailureDeletesOrphanObject`(확장) — 검증 실패는
  upload/`COPY_VERIFY_FAILED`/retryable로 기록, detail에 객체 키 미포함

`AuthzIntegrationTest`:

- `adminReprocessEndpointIsOperatorOnlyAndSurfacesResult` — 401/403/404/500
  (최근 실패 분류 포함)/200
- `adminDetailShowsCopyAttemptFailures` — 운영자 상세의 `copyAttempts` 노출
- `streamInterruptionIsAuditedAsFailedAttempt` — 전송 중단 시
  allowed+failed/`STREAM_INTERRUPTED` 감사, 카운트 미회복

전체 스위트 205 테스트 GREEN.
