# M0-1 — Docker Compose 로컬 실행 환경

이슈: SCOREPDF-1 `[M0-1] Docker Compose로 API·DB·MinIO 로컬 실행`

## 산출물

- `compose.yaml` — 기본 모드: `api`(Spring Boot 4/Java 25)만 로컬 컨테이너. PostgreSQL/MinIO는 dev.devfor.link 공유 dev 인프라(`.env`) 사용
- `compose.local.yaml` — 오버라이드: `postgres`(17-alpine), `minio`(quay.io/minio/minio:RELEASE.2025-09-07T16-13-09Z), `minio-init`(quay.io/minio/mc:RELEASE.2025-08-13T08-35-41Z)를 로컬에 추가해 완전 로컬 재현 지원
- `Dockerfile` — gradle:9.7-jdk25 빌드 → eclipse-temurin:25-jre-noble 런타임, 비루트 `appuser`, curl 포함(healthcheck용), bootJar 출력 `app.jar` 고정
- `scripts/verify.sh` — health·양쪽 버킷 익명 거부·재기동 영속성 자동 검증
- `scripts/reset.sh` — 데모 데이터만 제거(버킷 객체 삭제 + 알려진 데모 테이블 TRUNCATE, 스택/볼륨/스키마 유지)
- `README.md` — 시작/중지/초기화 명령, `.env.example` — 비밀 아닌 로컬 기본값 예시

## 설계 결정

- **버킷 2개 분리**: `score-demo-originals`(원본), `score-demo-copies`(워터마킹 사본) 모두 private(`mc anonymous set none` 명시). 원본 노출 경로 없음 — 계획 문서 요구사항.
- **dev 인프라 분리(사용자 지시 2026-09-23)**: PostgreSQL·MinIO는 dev.devfor.link 공유 인프라 사용이 기본. 원격 MinIO에 `score-demo-originals`/`score-demo-copies` 버킷 생성·private 설정 완료. 완전 로컬 재현은 `compose.local.yaml`로 유지.
- **verify/reset 스크립트 이중 모드**: 로컬 minio 컨테이너 존재 시 로컬 검증, 없으면 `.env`의 원격 엔드포인트 검증. 익명 접근은 공개 URL(`AWS_ENDPOINT_URL_S3` → `https://s3.devfor.link`) 사용.
- **자격증명**: compose 기본값은 localhost 데모 전용 평문(`score-demo-local-*`). `${VAR:-기본값}` 형태로 재정의 가능. `.env`의 실비밀값과 변수명이 겹치지 않도록 compose 컨테이너 env는 직접 기술. verify/reset 스크립트도 `.env`를 소싱해 동일 재정의를 반영.
- **MinIO 이미지**: Docker Hub `minio/minio`·`minio/mc`가 2026-09 현재 pull 거부되어 `quay.io/minio/*`의 RELEASE 태그로 핀(재현성).
- **포트 바인딩**: 모두 `127.0.0.1`에만 노출. postgres는 호스트 `5433`(로컬 postgres 충돌 회피) → 컨테이너 5432.
- **Healthcheck**: postgres `pg_isready`, minio `/minio/health/live`, api `/actuator/health`(커스텀 `minio` HealthIndicator가 두 버킷 `headBucket` 수행). api는 `minio-init` 완료 후 기동.
- **health 상세**: `show-components: always`(컴포넌트명·상태 노출), `show-details` 기본값 유지(never) — 비인증 응답에 버킷명·오류 클래스 등 내부 정보 미노출.
- **네트워크 이름**: 스크립트가 `docker inspect`로 compose 프로젝트의 minio 컨테이너 네트워크를 유도 — `COMPOSE_PROJECT_NAME` 변경에도 동작.
- **Boot 4 주의점**: `HealthIndicator`는 `org.springframework.boot.health.contributor`, `TestRestTemplate`은 `spring-boot-resttestclient` 모듈 + `@AutoConfigureTestRestTemplate` 필요.

## 테스트/증빙 (2026-09-23 실행, mode=remote)

- `./gradlew test` — `HealthEndpointTest` GREEN: health 200/UP, `components.minio` UP, 두 버킷 모두 `headBucket` 호출 검증(mock verify)
- `./scripts/verify.sh` 결과:
  - `GET /actuator/health` → `{"status":"UP"}` + `minio` 컴포넌트 UP (원격 버킷 접근)
  - 익명 `GET https://s3.devfor.link/{score-demo-originals,score-demo-copies}/` → 403 AccessDenied (양쪽 버킷)
  - 익명 `GET https://s3.devfor.link/{...}/marker.txt` → 403 AccessDenied (양쪽 버킷)
  - `compose down` → `up` 후 원격 postgres `demo_marker` 행·양쪽 버킷 `marker.txt` 객체 유지
- `./scripts/reset.sh` — 양쪽 버킷 객체 삭제 + 데모 테이블 TRUNCATE 확인 (버킷/스키마 유지)

## 완료 조건 대조

| 조건 | 결과 |
|---|---|
| 새 환경 `docker compose up --build` 후 API health·MinIO readiness 통과 | PASS |
| 익명 HTTP로 원본/사본 객체 접근 거부 | PASS (양쪽 버킷 403) |
| 재기동 뒤 메타데이터·객체 유지 | PASS |
| 초기화 명령은 데모 데이터만 제거 | PASS (데모 테이블만 TRUNCATE, 스키마·볼륨 유지) |
| 비밀값 미커밋 | PASS (.env gitignore, compose는 데모 기본값) |

## 제외 (이슈 명시)

프로덕션 배포, 카페24/출판사 자격증명 — 미수행.

## 알려진 한계

- MinIO 콘솔(9001)도 localhost만 노출. 원격 접속 시 별도 포워딩 필요.
- `reset.sh`의 데모 테이블 목록은 수동 유지 — M0-3 Flyway 스키마 확정 시 목록 갱신 필요.
- api 컨테이너에 DB env 미주입 — M0-3에서 JDBC/Flyway 도입 시 추가.

## 리뷰 반영 이력 (codex + cursor-agent)

- verify가 사본 버킷도 검증하도록 보강, 대기 타임아웃 명시 실패 추가
- reset이 `DROP SCHEMA public CASCADE` 대신 알려진 데모 테이블만 TRUNCATE, `|| true` 실패 삼킴 제거
- 스크립트 `.env` 소싱 + 네트워크명 동적 유도
- MinIO/mc 이미지 RELEASE 태그 핀
- health `show-details` 미노출, api의 미사용 `DATABASE_*` env 제거
- Dockerfile `|| true` 제거, bootJar 출력명 고정
- health 테스트가 두 버킷 호출을 각각 검증
