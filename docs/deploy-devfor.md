# devfor.link 배포 (score-demo.devfor.link)

Portainer Git 스택으로 배포하는 설정. 로컬 개발용 `compose.yaml` /
`compose.local.yaml`과는 별개로 `compose.deploy.yaml`을 사용한다.

## 트래픽 경로 (2026-10-08 Cloudflare Tunnel 전환)

```
[브라우저] ──HTTPS──► [Cloudflare edge]
                        │ CNAME → tunnel `pianist` (51dea0da-ca10-4671-87d4-f604f41f75bb)
                        ▼
                  [cloudflared 컨테이너 (host network)]
                        │ ingress: score-demo.devfor.link → https://localhost:443 (noTLSVerify)
                        ▼
                  [Traefik v3 :443]
                        │ Host(`score-demo.devfor.link`)
                        │ crowdsec-bouncer + global-ratelimit + sablier-score-demo@file
                        ▼
                  [Sablier] — idle 1h 후 stop / 요청 시 wakeup
                        ▼
                  [score-demo-api-1 (Spring Boot :8080)]
                        │ postgres_default, minio_default
```

### Cloudflare Tunnel

- 호스트 `~/.cloudflared/config.yml` ingress에
  `score-demo.devfor.link → https://localhost:443` (`noTLSVerify: true`) 등록
- DNS 라우팅: `cloudflared tunnel route dns pianist score-demo.devfor.link`
  → Cloudflare DNS에 CNAME 자동 생성
- config 변경 후 `docker restart cloudflared`
- TLS 종단은 Cloudflare edge. Traefik의 `websecure`+`letsencrypt` 라우트는
  유지되지만 공개 트래픽은 터널 경유만 온다

## 구성

- `compose.deploy.yaml` — api 서비스 1개 (Spring Boot, :8080)
- Traefik 라우터 `score-demo` → `Host(score-demo.devfor.link)`, web+websecure,
  Let's Encrypt (`letsencrypt` resolver)
- 미들웨어: `crowdsec-bouncer@file`, `global-ratelimit@file`,
  `sablier-score-demo@file` (공유 `/home/choi/workspace/conf/traefik/dynamic.yml`에 등록됨)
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

## CD — 태그 push 시 자동 리빌드 (2026-09-28 설정)

```
git tag vX.Y.Z && git push origin vX.Y.Z
  → Forgejo repo webhook (id 10, events=push, branch_filter=`refs/tags/*`)
  → POST https://portainer.devfor.link/api/stacks/webhooks/<uuid>
  → Portainer stack 17 auto-update: git pull + build + redeploy
```

- 스택은 `refs/heads/main`을 추적한다. 태그 push는 트리거일 뿐이며
  실제 배포 대상은 항상 main HEAD이다.
- `AutoUpdate.ForceUpdate=true`로 설정해 커밋 해시가 같아도 리빌드한다
  (spacebook과 다른 점 — spacebook은 hash 동일 시 스킵).
  태그를 이미 배포된 커밋에 붙여도 재배포된다.
- `ForcePullImage=true`도 설정됨.
- 검증: `v0.0.1` 태그 push → webhook 204 → pull → build → 재배포 →
  컨테이너 재생성·healthy·HTTPS 200 확인.
- 재검증 (2026-10-08): `v0.1.0` 태그 push → Forgejo webhook → Portainer
  git pull + Gradle 빌드 → `score-demo-api-1` 재생성 → healthy →
  `https://score-demo.devfor.link/` 200 (SCOREPDF HTML). sablier 로그에
  `instance added to group score-demo` / `instance is ready` 확인 —
  첫 요청 시 wakeup → 자동 start 정상 동작.

### 운영 주의사항

- Portainer `POST /api/stacks/{id}/git`은 body의 `env`를 **통째로 교체**한다.
  API로 git 설정을 바꿀 때 반드시 기존 `Env`를 GET해서 그대로 포함시킬 것.
  빈 body로 호출하면 스택 env 전체가 날아간다(실제 사고 있었음 — 컨테이너
  inspect에서 복구함).
- 커밋 push만으로는 배포되지 않는다(태그만 필터 통과). 커밋+태그를 같이
  push하는 게 릴리스 표준 절차.
- webhook URL의 `<uuid>`는 인증 없는 트리거 엔드포인트 — 외부 노출 금지.
- 수동 재배포: Portainer UI → Stacks → score-demo → Pull and redeploy
  또는 webhook URL에 POST (204=수락).

## 검증

```bash
DB_PASSWORD=x S3_ACCESS_KEY_ID=x S3_SECRET_ACCESS_KEY=x \
  docker compose -f compose.deploy.yaml config --quiet   # 렌더링 OK

docker compose -f compose.deploy.yaml --env-file /dev/null config --quiet
# → required variable 누락 에러로 즉시 실패 확인
```
