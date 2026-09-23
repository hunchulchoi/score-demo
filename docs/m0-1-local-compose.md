# M0-1 — Docker Compose 로컬 실행 환경

이슈: SCOREPDF-1 `[M0-1] Docker Compose로 API·DB·MinIO 로컬 실행`

## 산출물

- `compose.yaml` — 서비스 `api`(Spring Boot 4/Java 25), `postgres`(17-alpine), `minio`(quay.io/minio/minio), `minio-init`(quay.io/minio/mc, 1회성 버킷 초기화)
- `Dockerfile` — gradle:9.7-jdk25 빌드 → eclipse-temurin:25-jre-noble 런타임, 비루트 `appuser`, curl 포함(healthcheck용)
- `scripts/verify.sh` — health·익명 거부·재기동 영속성 자동 검증
- `scripts/reset.sh` — 데모 데이터만 제거(버킷 객체 삭제 + public 스키마 리셋, 스택/볼륨 유지)
- `README.md` — 시작/중지/초기화 명령, `.env.example` — 비밀 아닌 로컬 기본값 예시

## 설계 결정

- **버킷 2개 분리**: `score-originals`(원본), `score-copies`(워터마킹 사본) 모두 private(`mc anonymous set none` 명시). 원본 노출 경로 없음 — 계획 문서 요구사항.
- **자격증명**: compose 기본값은 localhost 데모 전용 평문(`score-demo-local-*`). `${VAR:-기본값}` 형태로 재정의 가능. `.env`의 실비밀값과 변수명이 겹치지 않도록 compose 컨테이너 env는 직접 기술.
- **MinIO 이미지**: Docker Hub `minio/minio`·`minio/mc`가 2026-09 현재 pull 거부되어 `quay.io/minio/*` 사용.
- **포트 바인딩**: 모두 `127.0.0.1`에만 노출. postgres는 호스트 `5433`(로컬 postgres 충돌 회피) → 컨테이너 5432.
- **Healthcheck**: postgres `pg_isready`, minio `/minio/health/live`, api `/actuator/health`(커스텀 `minio` HealthIndicator가 두 버킷 `headBucket` 수행). api는 `minio-init` 완료 후 기동.
- **Boot 4 주의점**: `HealthIndicator`는 `org.springframework.boot.health.contributor`, `TestRestTemplate`은 `spring-boot-resttestclient` 모듈 + `@AutoConfigureTestRestTemplate` 필요.

## 테스트/증빙 (2026-09-23 실행)

- `./gradlew test` — `HealthEndpointTest` GREEN (health 200/UP, `components.minio` 존재·UP)
- `./scripts/verify.sh` 결과:
  - `GET /actuator/health` → `{"status":"UP"}` + `minio` 컴포넌트 UP
  - 익명 `GET /score-originals/` → 403 AccessDenied
  - 익명 `GET /score-originals/marker.txt` → 403 AccessDenied (객체 존재 여부 비노출)
  - `compose down` → `up` 후 postgres `demo_marker` 행·MinIO `marker.txt` 객체 유지 확인
- `./scripts/reset.sh` — 객체 삭제 + 스키마 리셋 확인 (버킷은 유지)

## 완료 조건 대조

| 조건 | 결과 |
|---|---|
| 새 환경 `docker compose up --build` 후 API health·MinIO readiness 통과 | PASS |
| 익명 HTTP로 원본/사본 객체 접근 거부 | PASS (403) |
| 재기동 뒤 메타데이터·객체 유지 | PASS |
| 초기화 명령은 데모 데이터만 제거 | PASS (verify 마커 제거 확인) |
| 비밀값 미커밋 | PASS (.env gitignore, compose는 데모 기본값) |

## 제외 (이슈 명시)

프로덕션 배포, 카페24/출판사 자격증명 — 미수행.

## 알려진 한계

- MinIO 콘솔(9001)도 localhost만 노출. 원격 접속 시 별도 포워딩 필요.
- `postgres` 스키마는 M0-3에서 Flyway로 정의 예정. 현재 reset은 `public` 스키마 전체 리셋(데모 데이터 외 없음).
