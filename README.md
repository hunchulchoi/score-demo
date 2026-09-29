# score-demo

위시켓 158655 기반 **기술 검증 MVP** — 출판사 보유 PDF를 구매자·주문별로
워터마킹하고, 결제/환불 상태에 따라 안전하게 내려받게 하는 흐름을 검증한다.

> **이 저장소는 MVP다.** 실서비스 완성품이나 4개사 납품 완료 산출물이 아니다.
> 합성 샘플 PDF·데모 계정·모의 결제 이벤트만 사용하며, 카페24/실출판사
> 자격증명·실제 악보 파일·발주사 정책은 일절 포함하지 않는다.

## 스택

- API: Spring Boot 4 (Java 25), Spring Security 세션 인증, Flyway
- 스토리지: MinIO (S3 호환) — private 버킷 2개:
  `score-demo-originals`(원본) / `score-demo-copies`(워터마크 사본)
- DB: PostgreSQL
- 실행: Docker Compose — 기본 모드는 `.env`의 공유 dev 인프라 사용,
  완전 로컬은 `compose.local.yaml` 오버라이드

## 요구 사항

- Docker (`docker compose` 사용 가능)
- 테스트는 Testcontainers 기반 — **Docker 데몬 필요**(없으면 통합 테스트는
  실패가 아니라 스킵되므로 리포트의 skipped=0을 확인할 것)
- `scripts/e2e-demo.sh`: `curl`, `jq`, `python3`(PDF 텍스트 추출) 필수,
  `sips`(렌더 PNG, macOS만) 선택
- `.env` — `.env.example` 복사 후 자격증명 입력(기본 모드만 필요)
- 로컬 빌드: JDK 25 + `./gradlew`

## 시작 / 종료 / 초기화

### 기본 모드 (공유 dev 인프라)

> 주의: 이 모드의 DB·MinIO는 `.env`가 가리키는 **공유** 인프라다.
> `reset.sh`·시드·시연이 쓰는 데이터는 다른 사용자와 공유된다.

```bash
cp .env.example .env            # S3_*, DATABASE_URL 등 실제 값 입력
docker compose up --build -d    # api만 기동 — DB/MinIO는 .env 대상
curl http://localhost:8080/actuator/health   # minio UP 확인
docker compose down             # 종료(원격 데이터 유지)
```

### 완전 로컬 모드 (빈 환경 재현)

```bash
docker compose -f compose.yaml -f compose.local.yaml up --build -d
# api:8080, minio:9000(콘솔 9001), postgres:5433 — 전부 localhost 바인딩
# private 버킷·합성 샘플 7종·데모 주문 자동 시드
curl http://localhost:8080/actuator/health   # db·minio UP까지 수십 초 대기
```

### 초기화

```bash
./scripts/reset.sh              # 데모 테이블 TRUNCATE + 양 버킷 객체 삭제
docker compose -f compose.yaml -f compose.local.yaml down -v   # 로컬 볼륨까지 삭제
docker compose restart api      # 시더 재실행 → 새 pending 데모 주문 생성
```

`reset.sh`의 대상은 **실행 중인 로컬 스택 컨테이너가 있으면 로컬**,
없으면 `.env`의 원격 인프라다 — 실행 시 `reset target:` 줄을 확인할 것.
로컬 스택 기동 중 원격만 지우려면 불가하다(안전상 로컬 우선).

## 데모 계정 (합성 — 실계정 아님)

`POST /api/auth/login` `{"username","password"}` → HttpOnly +
SameSite=Strict 세션 쿠키. 로그인 시 세션 ID 회전, 로그아웃 시 무효화.

| 계정 | 역할 | 기본 비밀번호 | 접근 범위 |
|---|---|---|---|
| `buyer-a` | BUYER | `buyer-a-demo-pw` | 본인 주문/다운로드만 |
| `buyer-b` | BUYER | `buyer-b-demo-pw` | 동일 |
| `operator` | OPERATOR | `operator-demo-pw` | `/api/admin/**` |

비밀번호는 `DEMO_BUYER_A_PASSWORD`/`DEMO_BUYER_B_PASSWORD`/`DEMO_OPERATOR_PASSWORD`
env로 재정의. 시연 UI는 `/`에서 제공.

시연 UI의 구매자 A·B와 운영자 버튼은 공개된 합성 계정 기본 비밀번호로 기존 로그인
API를 호출한다. 환경변수로 비밀번호를 바꾼 경우 자동 로그인이 실패하며,
계정명이 채워진 입력란에서 변경된 비밀번호를 직접 입력한다. 운영자 데모 버튼은
인증에 성공하면 운영자 화면을 연다. 이 기본 계정은 공개 데모 전용이며
실제 운영자 인증에 사용하지 않는다.

Cafe24 관리자 **데모 현황**은 [`/cafe24.html`](/cafe24.html)에서 로그인 없이
조회할 수 있다. 연결 여부와 최대 3개의 합성 상품 동기화 상태만 표시하며,
Cafe24 연결·상품 등록/정리 기능은 기존 운영자 인증이 필요하다.
운영자로 로그인하면 주문 운영 화면의 메뉴에서도 이 데모 현황을 열 수 있다.
자세한 공개 응답 필드와 제한은 `docs/cafe24-public-demo.md`를 참조한다.

## 시연 시나리오 재현

```bash
./scripts/e2e-demo.sh     # 16단계 자동 시연 + docs/evidence/m3-3/에 증빙
```

시드→승인→워터마크 다운로드→A/B 추적 ID 상이→IDOR·소진·만료 거부→환불
차단→운영자 감사 이력까지 관통한다. 단계별 예상 HTTP/DB/객체 상태는
`docs/m3-3-e2e-demo.md` 표 참조.

> 재실행 전제: 구매자별 **pending** 데모 주문이 필요하다. 이미 시연한 DB에서는
> `./scripts/reset.sh && docker compose restart api`로 재시드하거나,
> 로컬 모드에서는 `down -v` 후 재기동한다.

## API 계약

인증: 세션 쿠키. 미인증 401, 역할 부족 403, 타인 자원 404(존재 여부 비노출).
**다운로드 거부** 본문은 `{"code":"..."}`(다른 API의 거부 본문 형식은 다를 수 있음).

| 엔드포인트 | 역할 | 설명 |
|---|---|---|
| `POST /api/auth/login` · `logout` · `GET /api/me` | 공개/인증 | 세션 로그인·로그아웃·본인 확인 |
| `GET /api/orders` · `/api/orders/{id}` | BUYER | 본인 주문 목록(`productIds` 포함)/상세(entitlement·copyStatus 포함, 키 미포함) |
| `GET /api/orders/{o}/items/{i}/download` | BUYER | private 사본 스트리밍. 직접 URL 없음. 성공 시 카운트 차감 |
| `GET /api/admin/orders` · `/{id}` | OPERATOR | 주문 목록(`productIds` 포함) + entitlement·사본·시도 이력(키 미포함) |
| `POST /api/admin/events` | OPERATOR | 모의 결제 이벤트 `{eventId,type,orderId,orderItemIds?}` — type: `payment.approved`/`payment.cancelled`/`payment.partially_cancelled`, 멱등, 거부된 전이 409 |
| `POST /api/admin/copies/{itemId}/reprocess` | OPERATOR | 사본 수동 재생성 — 실패 시 최근 오류 코드 반환 |
| `POST /api/admin/experiments/presign` | OPERATOR | presigned URL 실험 — `SCORE_EXPERIMENTS_ENABLED=true`일 때만 활성 |
| `GET /api/demo/cafe24` | 공개 | Cafe24 연결 여부와 합성 상품 3건 이내의 조회용 상태 |

다운로드 거부 코드: `ORDER_NOT_PAID`(결제 전·환불·취소), `ENTITLEMENT_*`
(MISSING/INACTIVE/REVOKED/EXPIRED/EXHAUSTED), `DOWNLOAD_LIMIT_EXCEEDED`,
`COPY_NOT_READY`, `STORAGE_ERROR`. 전부 403.

## DB 스키마 개요

| 테이블 | 역할 |
|---|---|
| `asset` | 상품↔원본 객체 매핑(product_id, version, sha256) |
| `orders` / `order_item` | 주문·항목, `orders.status`: pending/paid/refunded/cancelled |
| `entitlement` | 항목별 다운로드 권한(active/revoked/expired/exhausted, 만료·횟수) |
| `watermarked_copy` | 사본 메타(상태, asset_version, 체크섬 — 행당 객체 1개) |
| `processed_event` | 결제 이벤트 멱등 처리 기록 |
| `copy_attempt` | 사본 생성 단계별 실패 감사(stage·code·retryable) |
| `download_attempt` | 다운로드 판정/스트림 감사(allowed/denied/failed + 사유) |

상세 DDL: `docs/m0-3-schema.md` + `src/main/resources/db/migration/`.

## 객체 버킷 운영

- 버킷은 앱이 생성하지 않는다 — 인프라에서 미리 만들고 private로 둔다.
  익명 접근 거부는 `scripts/verify.sh`와 `AnonymousBucketAccessTest`로 검증.
- 사본 키는 `copies/{uuid}.pdf` — buyer/product 식별자 미포함.
- **고아 객체**: 생성 실패 시 임시 객체는 자동 삭제를 시도하고, 실패하면
  운영 로그에 키를 남겨 수동 정리한다(예: `mc rm <copies-bucket>/copies/{uuid}.pdf`).
- **백업/삭제**: 원본은 발주사 소유 — 데모는 백업을 구현하지 않는다.
  삭제는 `scripts/reset.sh`(데모 데이터) 또는 `mc`로 수행한다.
- 수명주기 정책·버저닝은 미적용 — 실서비스 전 결정 사항.

## 오류 대응

| 증상 | 확인 | 조치 |
|---|---|---|
| 다운로드 `COPY_NOT_READY` | 운영자 주문 상세 `copyAttempts`의 최근 stage/code | `POST /api/admin/copies/{itemId}/reprocess` |
| 생성 반복 실패 | `copy_attempt.retryable` — false면 입력/정책 문제 | 원본 PDF를 입력 정책(docs/m1-4)과 대조 |
| `STORAGE_ERROR` | MinIO 헬스 `/actuator/health` | 인프라 복구 후 자동 재사용(사본은 멱등) |
| 환불인데 다운로드됨 | `download_attempt` decision/reason + entitlement.status | 이벤트 재전송(멱등) — 전달된 파일 자체는 회수 불가 |
| 카운트 부정합 의심 | entitlement.download_count vs attempts allowed 수 | 조건부 UPDATE로 초과 불가 — 로그로 시점 대조 |

## 테스트 / 검증 명령

```bash
./gradlew test          # 전체(단위+Testcontainers 통합) — CI 한 명령
./gradlew test --tests E2EDemoFlowTest   # 자동 E2E만
./scripts/verify.sh     # 기동 스택 대상 헬스·익명 거부·재시작 지속성
./scripts/e2e-demo.sh   # 수동 E2E + 증빙 수집
./gradlew test --tests PdfQualityVerifierTest  # 전/후 품질 리포트 재생성
```

## 한계 · 미검증 범위 (실서비스 전 필수)

- **TLS**: 앱은 HTTP — 종단 TLS는 프록시에서. HSTS/CSP 등 전역 헤더 미적용.
- **CSRF**: 정식 토큰 대신 SameSite=Strict + `Sec-Fetch-Site` 차단 필터.
- **속도 제한**: 로그인/다운로드 rate limit 없음.
- **인증**: 인메모리 데모 계정 — 실 사용자 DB·SSO·비밀번호 정책 없음.
- **카페24 결제 이벤트 미수신**: OAuth·상품 동기화·주문 상태 조회는
  테스트몰 실측 완료(docs/m4-1~4-4). 결제·환불의 로컬 전이는
  `/api/admin/events` 모의 이벤트 — 주문 실시간 웹훅은 현재 테스트
  앱에서 등록 불가(수신 엔드포인트·계약은 구현돼 대기 중).
  환불완료↔취소처리중은 조회 API만으로 구분 불가.
- **실출판사 PDF 미검증**: 합성 샘플만 테스트 — 실제 악보의 암호화·손상·
  대용량·비표준 구조는 입력 정책(docs/m1-4)의 실파일 검증이 필요.
- **발주사 정책 미검증**: 다운로드 횟수/만료 기간/워터마크 형식·위치는
  합의된 실정책이 아니라 데모 기본값(30일/5회).
- **다운로드된 파일 회수 불가**: 환불은 이후 요청만 차단 — presigned URL
  잔여 유효기간 우회 포함(docs/m2-4 실험).
- **백업/DR·모니터링·로그 수집·배포 파이프라인**: 미구현.

## 후속 연동 경계

| 구분 | 데모에서 한 것 | 실서비스에서 필요한 것 |
|---|---|---|
| 결제 이벤트 | `/api/admin/events` 수동 호출 | 카페24/PG 웹훅 수신 + 서명 검증(카페24 웹훅은 서명 없음 — 시크릿 URL) 또는 주문 조회 폴링 |
| 원본 입고 | 합성 샘플을 시드 | 출판사 업로드 채널 + 입력 정책 검증 파이프라인 |
| 주문/회원 | 데모 계정·시드 주문 | 카페24 주문 API 연동·실 회원 인증 |
| 알림/정산 | 없음 | 환불 통지·정산·CS 절차 |

## 문서 색인

`docs/`에 마일스톤별 결정 사항: M0 인프라/시드/스키마/인증, M1 워터마크/
사본/품질/입력정책, M2 결제 이벤트/다운로드 게이트/스트리밍/환불·presigned
실험/시연 UI, M3 실패 재시도/보안 회귀/E2E 증빙, M4 카페24 연동
(OAuth·상품·주문/웹훅·인수 절차는 `docs/m4-4-handover.md`).

## 로컬 개발 (Docker 없이)

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@25   # JDK 25
./gradlew test        # 테스트(Testcontainers는 Docker 필요)
SEED_ENABLED=true ./gradlew bootRun   # .env의 S3_*/DATABASE_URL export 필요
                                    # SEED 없이 기동하면 데모 데이터 없음
```
