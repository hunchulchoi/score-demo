# score-demo

위시켓 158655 기반 MVP — 출판사 자체 보유 PDF를 구매자별로 워터마킹하고 결제/환불 상태에 따라 안전하게 내려받게 하는 기술 검증 데모. 합성 자료만 사용하며 카페24/출판사 실계정·실제 악보는 쓰지 않는다.

## 스택

- API: Spring Boot 4 (Java 25) + AWS SDK S3
- 스토리지: MinIO (S3 호환, private 버킷 2개: `score-originals` 원본 / `score-copies` 워터마킹 사본)
- DB: PostgreSQL 17
- 실행: Docker Compose (`compose.yaml`)

## 요구 사항

- Docker (Docker Desktop, colima 등 `docker compose` 사용 가능한 환경)
- 로컬 빌드/테스트 시 JDK 25와 Gradle (또는 `./gradlew`)

## 시작 / 중지 / 초기화

```bash
# 빌드 + 전체 기동 (api:8080, minio:9000/9001, postgres:5433 — 모두 localhost 바인딩)
docker compose up --build -d

# 상태 확인
docker compose ps
curl http://localhost:8080/actuator/health   # components.minio 가 UP이면 버킷 2개 접근 OK

# 로그
docker compose logs -f api

# 종료 (볼륨·데이터 유지)
docker compose down

# 종료 + 전체 삭제 (볼륨 포함)
docker compose down -v

# 데모 데이터만 초기화 (버킷 객체 삭제 + public 스키마 리셋, 스택은 유지)
./scripts/reset.sh
```

## 검증

```bash
./scripts/verify.sh         # 기동된 스택 대상. --up 옵션으로 기동 포함 가능
```

검증 항목:

1. API `/actuator/health` 가 UP이고 `minio` 컴포넌트가 두 private 버킷에 접근 가능
2. 익명 HTTP로 원본/사본 버킷 목록·객체 접근 시 403 AccessDenied
3. `docker compose down` → `up` 재기동 뒤에도 DB 행과 객체 유지

## 환경 변수

컴포즈 파일의 기본값은 로컬 데모 전용 비밀 아닌 값이다. 재정의가 필요하면 환경변수로 주입:

| 변수 | 기본값 | 용도 |
|---|---|---|
| `POSTGRES_DB/USER/PASSWORD` | `scoredemo` / `score` / `score-demo-local-pw` | 로컬 PostgreSQL |
| `MINIO_ROOT_USER/PASSWORD` | `score-demo` / `score-demo-local-secret` | 로컬 MinIO 루트 + API S3 자격증명 |
| `S3_BUCKET_ORIGINALS/COPIES` | `score-originals` / `score-copies` | private 버킷 이름 |

실제 비밀값은 커밋하지 않는다. `.env.example` 참조 (`.env`는 gitignore 대상).

## 로컬 개발 (Docker 없이)

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@25   # JDK 25
./gradlew test        # 단위 테스트
./gradlew bootRun     # MinIO는 별도 필요 (기본 endpoint http://localhost:9000)
```
