# score-demo

위시켓 158655 기반 MVP — 출판사 자체 보유 PDF를 구매자별로 워터마킹하고 결제/환불 상태에 따라 안전하게 내려받게 하는 기술 검증 데모. 합성 자료만 사용하며 카페24/출판사 실계정·실제 악보는 쓰지 않는다.

## 스택

- API: Spring Boot 4 (Java 25) + AWS SDK S3
- 스토리지: MinIO (S3 호환) — private 버킷 2개: `score-demo-originals`(원본) / `score-demo-copies`(워터마킹 사본)
- DB: PostgreSQL
- 실행: Docker Compose — **기본 모드는 dev.devfor.link 공유 dev 인프라**(Postgres·MinIO 원격) 사용, 완전 로컬은 오버라이드로 지원

## 요구 사항

- Docker (Docker Desktop, colima 등 `docker compose` 사용 가능한 환경)
- `.env` — `.env.example`을 복사하고 dev.devfor.link 인프라 자격증명 입력
- 로컬 빌드/테스트 시 JDK 25와 Gradle (또는 `./gradlew`)

## 시작 / 중지 / 초기화

### 기본 (dev.devfor.link 인프라 사용)

```bash
cp .env.example .env   # 실제 자격증명 입력
docker compose up --build -d          # api만 기동, Postgres/MinIO는 원격 사용

docker compose ps
curl http://localhost:8080/actuator/health   # components.minio UP이면 원격 버킷 2개 접근 OK

docker compose logs -f api
docker compose down                    # 종료 (원격 인프라·데이터 유지)
```

### 완전 로컬 스택 (dev.devfor.link 없이)

```bash
docker compose -f compose.yaml -f compose.local.yaml up --build -d
# api:8080, minio:9000/9001, postgres:5433 — 모두 localhost 바인딩, private 버킷 자동 생성
```

### 데모 데이터 초기화 (스택 유지)

```bash
./scripts/reset.sh    # 양쪽 버킷 객체 삭제 + 알려진 데모 테이블 TRUNCATE
```

## 검증

```bash
./scripts/verify.sh         # 기동된 스택 대상. --up 옵션으로 기동 포함 가능
```

검증 항목 (대상 인프라는 `.env`와 로컬 minio 컨테이너 존재 여부로 자동 판별):

1. API `/actuator/health` UP + `minio` 컴포넌트가 두 private 버킷에 접근 가능
2. 익명 HTTP로 원본/사본 버킷 목록·객체 접근 시 403 AccessDenied
3. `docker compose down` → `up` 재기동 뒤에도 DB 행과 객체 유지

## 데모 계정 (합성 — 실계정 아님)

세션 로그인 `POST /api/auth/login` (`{"username","password"}`), HttpOnly+SameSite=Strict 쿠키.

| 계정 | 역할 | 기본 비밀번호 | 접근 범위 |
|---|---|---|---|
| `buyer-a` | BUYER | `buyer-a-demo-pw` | `GET /api/orders`, `/api/orders/{id}`(본인만), `/api/me` |
| `buyer-b` | BUYER | `buyer-b-demo-pw` | 동일 |
| `operator` | OPERATOR | `operator-demo-pw` | `/api/admin/**` |

타인 주문·운영자 API는 403/404, 미인증은 401. 비밀번호는 `DEMO_*_PASSWORD` env로 재정의 가능. 데모 주문은 `SEED_ENABLED=true` 시드 시 자동 생성(buyer-a→prod-score-001, buyer-b→prod-score-002).

## 환경 변수

`.env` (gitignore 대상, 실비밀값) — `.env.example` 참조:

| 변수 | 용도 |
|---|---|
| `S3_ENDPOINT` | S3 API 엔드포인트 (원격: `http://dev.devfor.link:9000`, 로컬: `http://localhost:9000`) |
| `S3_ACCESS_KEY_ID` / `S3_SECRET_ACCESS_KEY` | MinIO 자격증명 |
| `S3_PUBLIC_URL` / `AWS_ENDPOINT_URL_S3` | 외부 공개 URL (익명 접근 검증에 사용, `https://s3.devfor.link`) |
| `S3_BUCKET_ORIGINALS` / `S3_BUCKET_COPIES` | private 버킷 이름 (기본 `score-demo-originals` / `score-demo-copies`) |
| `DATABASE_URL` | PostgreSQL 접속 URL (M0-3 스키마에서 사용) |
| `PLANE_PROJECT` | Plane 프로젝트 ID (문서 연동) |

compose.local.yaml의 `MINIO_ROOT_*`, `POSTGRES_*` 기본값은 localhost 데모 전용 비밀 아닌 값이다.

## 로컬 개발 (Docker 없이)

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@25   # JDK 25
./gradlew test        # 단위 테스트
./gradlew bootRun     # .env의 S3_*를 export하거나 로컬 MinIO 필요
```
