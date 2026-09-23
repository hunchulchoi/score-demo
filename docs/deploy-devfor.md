# devfor.link 배포 (score-demo.devfor.link)

Portainer Git 스택으로 배포하는 설정. 로컬 개발용 `compose.yaml` /
`compose.local.yaml`과는 별개로 `compose.deploy.yaml`을 사용한다.

## 구성

- `compose.deploy.yaml` — api 서비스 1개 (Spring Boot, :8080)
- Traefik 라우터 `score-demo` → `Host(score-demo.devfor.link)`, web+websecure,
  Let's Encrypt (`letsencrypt` resolver)
- 미들웨어: `crowdsec-bouncer@file`, `global-ratelimit@file`,
  `sablier-score-demo@file` (공유 `/home/choi/project/conf/traefik/dynamic.yml`에 등록됨)
- Sablier 그룹 `score-demo` — idle 1h 후 stop, 요청 시 wakeup
- 외부 네트워크: `traefik_default`, `postgres_default`, `minio_default`
  (모두 `${*_NETWORK}`로 오버라이드 가능)
- 공유 인프라는 이미 프로비저닝됨: postgres `score-demo` DB/유저,
  minio `score-demo-originals`/`score-demo-copies`/`score-demo` 버킷

## Portainer 스택 변수

### 필수 (미설정 시 배포 즉시 실패)

| 변수 | 설명 |
| --- | --- |
| `DB_PASSWORD` | postgres `score-demo` 유저 비밀번호. URL-safe 문자만 (`DATABASE_URL`에 직접 삽입됨) |
| `S3_ACCESS_KEY_ID` | 공유 minio 접근 키 |
| `S3_SECRET_ACCESS_KEY` | 공유 minio 시크릿 |

### 선택 (기본값 있음)

| 변수 | 기본값 |
| --- | --- |
| `DB_USER` / `DB_NAME` | `score-demo` / `score-demo` |
| `FLYWAY_BASELINE_ON_MIGRATE` | `false` (비어 있지 않은 DB에 최초 적용 시에만 `true`) |
| `S3_ENDPOINT` | `http://minio:9000` (컨테이너 내부) |
| `S3_BUCKET_ORIGINALS` / `S3_BUCKET_COPIES` | `score-demo-originals` / `score-demo-copies` |
| `AWS_*` 별칭 | `S3_*`에서 파생 |
| `SEED_ENABLED` | `true` (합성 샘플/데모 계정 시드) |
| `SCORE_EXPERIMENTS_ENABLED` | `false` (presigned 실험 비활성) |
| `DEMO_BUYER_A/B_PASSWORD`, `DEMO_OPERATOR_PASSWORD` | 코드 기본 데모값 — **공개 호스트에서는 재정의 권장** |
| `CAFE24_*` | 빈 값 = 연동 비활성. `CAFE24_REDIRECT_URI` 기본값 `https://score-demo.devfor.link/oauth/cafe24/callback` |
| `JAVA_TOOL_OPTIONS` | `-Xmx512m` (`mem_limit: 1g`) |
| `TRAEFIK_NETWORK` / `POSTGRES_NETWORK` / `MINIO_NETWORK` / `TRAEFIK_CERT_RESOLVER` | `traefik_default` / `postgres_default` / `minio_default` / `letsencrypt` |

## 설계 결정

- `restart: "no"` + `stop_grace_period: 30s` + `init: true` — sablier 라이프사이클 표준.
- healthcheck는 `/actuator/health/liveness` (shallow; DB/MinIO를 치지 않아
  의존 서비스 다운이 컨테이너 unhealthy로 전파되지 않음). `SecurityConfig`에서 permitAll.
- `COOKIE_SECURE=true` — TLS는 Traefik에서 종단.
- `env_file` 미사용 — Portainer 스택 변수만 주입. 시크릿은 `.env`가 아니라
  스택 Environment variables에 등록.
- 마이그레이션은 Flyway가 JVM 기동 시 수행. `restart: "no"`이므로 DB 다운 시
  첫 기동이 실패하면 컨테이너가 Exited로 남지만, sablier가 다음 요청 때
  다시 start하므로 자연 복구된다.

## 검증

```bash
DB_PASSWORD=x S3_ACCESS_KEY_ID=x S3_SECRET_ACCESS_KEY=x \
  docker compose -f compose.deploy.yaml config --quiet   # 렌더링 OK

docker compose -f compose.deploy.yaml --env-file /dev/null config --quiet
# → required variable 누락 에러로 즉시 실패 확인
```
