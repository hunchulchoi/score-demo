# M2-3 · private MinIO 객체의 서버 스트리밍과 카운트 동시성

## 목표(Plane 이슈 기준)

- 매 요청 서버에서 권한 확인(M2-2 판정) 후 private MinIO 사본을 스트리밍
- downloadCount 조건부 갱신으로 동시 요청이 maxDownloads를 초과하지 않게
- 카운트 시점(응답 시작)·클라이언트 중단/재시도 정책 문서화
- Cache-Control, Content-Disposition, nosniff, 안전한 파일명

## 동작

`GET /api/orders/{orderId}/items/{itemId}/download` (BUYER, 세션)

1. **판정** — M2-2 `evaluate()`: 소유권(404 통일)·paid·active·만료·횟수·사본 ready
2. **객체 열기** — S3 `getObject`로 private 사본 스트림. 객체 없음 → `COPY_NOT_READY`,
   카운트 미소비
3. **카운트 차감(응답 시작 시점)** — 조건부 UPDATE:
   `WHERE status='active' AND download_count < max_downloads` + 조인으로
   `orders.status='paid'`까지 같은 문장에서 재확인(판정↔차감 사이의
   환불/취소 경합 차단). 갱신 0행이면 경합 — **재판정해 실제 사유**
   (`ENTITLEMENT_EXHAUSTED`/`REVOKED`/`ORDER_NOT_PAID` 등)를 반환.
   마지막 회차에서 status → `exhausted`
4. **스트리밍** — S3 스트림을 응답으로 복사. 직접 URL·객체 키 비노출
5. **감사** — `allowed`는 차감 성공 후에만 기록. 객체 없음·차감 실패로
   거부된 요청은 `denied` + 사유만 남는다

응답 헤더: `Content-Type: application/pdf`, `Content-Length`(S3 메타),
`Cache-Control: no-store, private`, `X-Content-Type-Options: nosniff`.

`Content-Disposition`(2026-10-01 변경): `attachment; filename="{productId}_
{traceId}_{날짜}_{시각}.pdf"; filename*=UTF-8''{제목}_{traceId}_{날짜}_{시각}.pdf"`.
제목은 카탈로그 표시명(`DownloadFileName.TITLES`, 미등록 시 productId), 시각은
다운로드 시점 KST(`yyyy-MM-dd_HH-mm-ss`). traceId는 사본 워터마크·QR과 같은
값이라 유출 파일명만으로 주문 항목을 역추적할 수 있다. 프론트(`app.js`)는
fetch→blob 저장이라 서버 헤더가 자동 적용되지 않아 `filename*`을 직접 파싱해
`a.download`에 쓴다.

## 카운트/중단/재시도 정책(명시)

- **차감 시점 = 응답 시작**(조건부 UPDATE 직후 스트리밍). 이후 중단·절단돼도 소비된
  카운트는 복구되지 않는다 — 클라이언트 재시도는 새 다운로드로 차감.
- **실패한 워터마크/사본 준비는 카운트를 소비하지 않는다** — 사본 미준비·객체 없음은
  차감 전에 거부.
- **Range 요청 미지원** — 헤더는 무시되고 항상 전체 본문을 200으로 반환
  (`Accept-Ranges` 미광고, 206 미사용). 부분 다운로드/이어받기는 MVP 범위 밖.
- 거부·허용 모두 `download_attempt`에 기록(전송 단계 거부도 `denied` 행 추가).
- **S3/MinIO 장애** — `NoSuchKeyException` 외 오류는 `STORAGE_ERROR`로
  거부(카운트 미소비). 차감 UPDATE 예외 시 열린 스트림은 반드시 닫는다.

## 구현

- `DownloadService.open(orderId, itemId, buyerId)` — 판정 → S3 스트림 열기 →
  조건부 UPDATE 차감 → `OpenResult(stream, contentLength, fileName)`.
  스트림은 호출자가 닫는다.
- `DownloadFileName` — 파일명 규칙(`제목_traceId_날짜_시각`)과 RFC 5987
  인코딩(ASCII fallback + UTF-8 filename*)·제목 sanitize(금지 문자 제거,
  60자 상한).
- `DownloadController` — `HttpServletResponse`에 직접 스트리밍
  (`StreamingResponseBody`는 `ResponseEntity<?>` 혼용 시 컨버터 미선택 문제로 기피).
  클라이언트 중단 IOException은 debug 로그로 흡수.
- `Decision`에 `objectKey`·`productId` 필드 — 판정에서 확보한 사본 키와
  파일명용 상품 식별자를 스트리밍에 전달.

## 테스트/증빙

- `DownloadServiceTest` M2-3분: 스트림 바이트+카운트+1, 마지막 회차 `exhausted` 전이,
  사본 없음/객체 없음/S3 오류 카운트 미소비, max=1 연속 2요청 중 1건만 허용,
  **20개 동시 요청·max=5 → 정확히 5 허용/15 거부·count=5**, 8MB 대용량 전송,
  **중단 후 카운트 유지 + 재시도 재차감**, 차감 경합 재판정(회수→`ENTITLEMENT_REVOKED`,
  환불→`ORDER_NOT_PAID`), 실패 요청의 `allowed` 감사 부재
- `AuthzIntegrationTest`: 실제 PDF 바이트·`application/pdf`·`no-store`·`nosniff`·
  `attachment` 헤더·Range 무시 전체 반환·`Accept-Ranges` 미광고·카운트 차감 확인
- 실환경: buyer-a 다운로드 → 200 + 유효 PDF(워터마크 사본 on-demand 생성) +
  `download_count` 0→1 + `download_attempt` allowed 행
