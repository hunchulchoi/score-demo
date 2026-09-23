# M3-2 인증·스토리지·동시성 보안 회귀 테스트

## 목표

미인증·IDOR·관리자 우회·익명 스토리지·객체 키 추측·환불 경합·동시 카운트·
비밀 누출을 자동 부정 테스트로 묶는다. `./gradlew test` 한 명령으로 실행되며
실패는 빌드를 실패시킨다(Gradle test 태스크 기본 동작).

## 부정 테스트 표

| 위협 | 검증 | 테스트 |
|------|------|--------|
| 미인증 접근 | 표본 `/api/**` 경로(주문 목록·상세·다운로드·관리자·실험·me) → 401, 정적 셸만 공개. 신규 엔드포인트 추가 시 표본을 함께 확장해야 한다 | `SecurityRegressionTest.unauthenticatedSurfaceIsFullyRejected`, `AuthzIntegrationTest.unauthenticatedRequestsAreRejected` |
| 잘못된 자격증명 | 잘못된 비밀번호·없는 사용자 → 401 | `AuthzIntegrationTest.wrongPasswordIsRejected`, `unknownUserIsRejected` |
| A/B IDOR | 타인 주문 상세·다운로드·교차 항목 → 404 통일 | `SecurityRegressionTest.idorIsDeniedBothWaysAndOnDownload`, `AuthzIntegrationTest` |
| 관리자 API 우회 | 구매자가 `/api/admin/**` 표본(주문·이벤트·presign·재처리) → 403 | `SecurityRegressionTest.buyerCannotReachAnyAdminEndpoint`, `presignExperimentIsOperatorOnly`, `adminReprocessEndpointIsOperatorOnlyAndSurfacesResult` |
| 원본/사본 익명 접근 | 실제 MinIO에서 GET/목록/PUT → AccessDenied. 앱은 버킷을 생성하지 않고 익명 정책을 설정하지 않는다. 배포된 실버킷 검증은 `scripts/verify.sh`가 담당 | `AnonymousBucketAccessTest` (Testcontainers MinIO), `scripts/verify.sh` |
| 객체 키 추측 | 인증된 요청에도 키 기반 다운로드 경로가 없어 반드시 404 | `SecurityRegressionTest.objectKeyGuessingFindsNoRoute` |
| 스토리지 식별자 누출 | API 응답(로그인 성공·실패·주문·운영자 상세·me)에 객체 키·버킷·비밀번호 없음 | `SecurityRegressionTest.noSecretsOrStorageIdentifiersInResponses`, `AuthzIntegrationTest.buyerOrderDetailShowsEntitlementWithoutObjectKeys` |
| 비밀값 로그 누출 | 다운로드 경로의 경고 로그에 객체 키·버킷이 없다(ListAppender 검증). 단, 고아 객체 수동 정리를 위한 `CopyService` 운영 로그는 키를 포함한다 — 응답·사용자 표면이 아닌 운영 로그이며 키만으로는 접근 불가 | `DownloadServiceTest.logsDoNotLeakObjectKey` |
| 사본 키에 PII | `copies/{uuid}` 무작위 키, buyer/product 미포함 | `CopyServiceTest.createsReadyCopyWithRandomKeyAndWatermark` |
| 환불 경합 | 판정↔차감 사이 환불/회수 → 조건부 UPDATE가 걸러 거부 | `DownloadServiceTest.updateRaceRejectsRefundBetweenJudgeAndDecrement`, `updateRaceReEvaluatesToRealReason` (기존 테스트 인용) |
| 환불 즉시 차단 | 환불 이벤트 다음 요청부터 403 | `AuthzIntegrationTest.refundImmediatelyBlocksDownload` (기존 테스트 인용) |
| 동시 다운로드 횟수 | 진짜 동시 요청은 `concurrentDownloadsNeverExceedMax`(20스레드)가 검증. `raceAtLastSlotAllowsExactlyOne`은 마지막 슬롯의 순차 경합 재현 | `DownloadServiceTest.raceAtLastSlotAllowsExactlyOne`, `concurrentDownloadsNeverExceedMax` (기존 테스트 인용) |
| 세션 하이재킹 완화 | HttpOnly + SameSite=Strict + 로그인 시 JSESSIONID 회전(회전 전 ID로 인증 불가) + 로그아웃 무효화 | `SecurityRegressionTest.loginRotatesSessionId`, `AuthzIntegrationTest.logoutInvalidatesSession` |
| CSRF/교차 출처 | `Sec-Fetch-Site: cross-site` 상태변경 거부, preflight에 ACAO 없음 | `SecurityRegressionTest.corsIsNotPermissive`, `AuthzIntegrationTest`(cross-site 필터) |
| XSS(저장형) | `app.js`의 `${}` 보간 전부 `esc()` 또는 숫자·로컬 조립 조각만 허용 — esc() 없는 신규 보간 시 테스트 실패 | `SecurityRegressionTest.appJsEscapesEveryDataInterpolation` (정적 검사) |

## 실행 방법

```bash
./gradlew test        # 전체(통합+Testcontainers) — CI/한 명령 실행
./scripts/verify.sh   # 배포 환경 버킷 익명 거부·헬스·재시작 지속성
```

`./gradlew test`는 실패 시 `BUILD FAILED`로 종료 코드가 0이 아니므로
CI에 그대로 연결할 수 있다. 통합 테스트는 Testcontainers 기반이므로
실행 환경에 **Docker가 필요**하다 — Docker가 없으면 `@Testcontainers(
disabledWithoutDocker = true)` 클래스는 실패가 아니라 스킵되므로,
CI에서는 테스트 리포트의 skipped=0을 함께 확인해야 한다.

## 로컬 데모 한계 (명시적 미검증 범위)

- **TLS**: 로컬/개발 스택은 HTTP다. 종단 TLS는 배포 프록시(예: score-demo.devfor.link의
  Cloudflare)에서 종료된다. 앱은 프록시 헤더를 신뢰하지 않는다.
- **CORS**: 서버는 CORS 헤더를 발행하지 않는다(동일 출처 정적 셸만 제공).
  브라우저 cross-origin 호출은 SameSite=Strict 쿠키 + `Sec-Fetch-Site` 차단 필터로
  완화했을 뿐 정식 CORS 정책이 아니다.
- **CSRF**: 정식 토큰이 아닌 SameSite=Strict + cross-site POST 차단 필터 —
  공유 도메인 배포·M4 Cafe24 연동 시 정식 CSRF 토큰으로 교체한다.
- **헤더**: 다운로드 응답에 `nosniff`/`no-store`는 있으나 CSP·HSTS 같은 전역
  보안 헤더는 로컬 데모에 적용하지 않았다.
- **속도 제한**: 로그인/다운로드 rate limit 없음 — 데모 계정만 존재하므로
  무차별 대입은 위협 모델 밖으로 둔다(운영 전 필수 보강 사항).
- **경로 표본**: 미인증·관리자 우회 표는 대표 경로만 검사한다. 새 엔드포인트를
  추가하면 표본 목록도 함께 늘려야 회귀 감지가 유지된다.
- **배포 버킷 정책**: `AnonymousBucketAccessTest`는 "앱이 익명 정책을 만들지
  않는다"는 코드 수준 검증이다. 실제 배포 버킷의 정책은 `scripts/verify.sh`로
  확인한다.

## 추가된 것 (M3-2)

- `SecurityRegressionTest` — 부정 테스트 8종을 한 클래스로 통합
- `AnonymousBucketAccessTest` — 실제 MinIO에서 익명 GET/list/PUT 거부
- `DownloadService` — 스트리밍 중단 `failed/STREAM_INTERRUPTED` 감사(M3-1 연장),
  경고 로그에서 객체 키·버킷 제거
- `DownloadServiceTest.logsDoNotLeakObjectKey` — 로그 누출 회귀 검증
- `app.js` — 중첩 템플릿 보간 제거로 정적 이스케이프 검사 가능화
