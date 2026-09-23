# M3-4 — Devin 인수 문서·운영 절차·미검증 범위

## 산출물

`README.md`를 인수 문서로 재작성했다. 구성:

| 섹션 | 내용 |
|---|---|
| 헤더 고지 | MVP임을 명시 — 실서비스/4개사 납품 완료가 아님, 합성 자료만 사용 |
| 시작/종료/초기화 | 기본(공유 dev 인프라) / 완전 로컬(`compose.local.yaml`) / `reset.sh`·`down -v` |
| 데모 계정 | buyer-a/buyer-b/operator, 역할, env 재정의 방법 |
| 시연 재현 | `scripts/e2e-demo.sh` 16단계 + `docs/m3-3-e2e-demo.md` 표 |
| API 계약 | 전 엔드포인트 표(역할·동작), 거부 코드 목록 |
| DB 스키마 | 7개 테이블 역할 요약 + 상세 DDL 링크 |
| 객체 버킷 운영 | private 버킷·키 규칙·고아 객체 수동 정리·백업/삭제 책임 경계 |
| 오류 대응 | 증상→확인(어느 감사 테이블/엔드포인트)→조치 표 |
| 테스트 명령 | `./gradlew test`·`verify.sh`·`e2e-demo.sh`·품질 리포트 |
| 한계·미검증 | TLS/CSRF/rate-limit/인증/카페24/실PDF/발주사정책/회수불가/운영부재 |
| 후속 연동 경계 | 데모 구현 ↔ 실서비스 필요 사항 표 |

## 이 과정에서 고친 실버그

1. **`compose.local.yaml` api가 `.env`의 원격 `DATABASE_URL` 상속** —
   `env_file` 값은 `environment`에 덮어지므로 로컬 오버라이드에
   `DATABASE_URL=postgresql://...@postgres:5432/...`를 명시했다. 수정 전에는
   로컬 모드인 줄 알고 쓴 쓰기가 원격 dev DB에 들어갈 수 있었다.
2. **`reset.sh`·`verify.sh`의 대상 판별 누수** — 두 스크립트가
   `docker compose ps`(기본 파일만 조회)로 로컬 minio를 탐지해, 로컬 스택이
   떠 있어도 `.env`의 원격 인프라를 대상으로 삼았다. 실행 중인 컨테이너
   이름(`score-demo-minio-*`/`score-demo-postgres-*`)으로 직접 탐지하도록
   고치고, `verify.sh`는 로컬 모드에서 `compose.yaml+compose.local.yaml`
   조합으로 재시작 검증을 수행한다. `psqlc`는 재시작으로 바뀐 컨테이너 ID를
   호출마다 재해석한다.
3. **README 부정확 정정**(리뷰 반영) — e2e 의존 도구(jq/python3/sips),
   이벤트 페이로드의 `type` 필드, 사본 키 `copies/{uuid}.pdf`, `mc rm` 예,
   `PdfQualityVerifierTest` 클래스명, bootRun 시 `SEED_ENABLED` 필요,
   `{"code"}` 본문이 다운로드 거부 한정임을 명시.

## 독립 재현 검증 (체크리스트 서명)

새 환경 가정 — 기존 스택을 내리고 README의 완전 로컬 절차만 실행
(로컬 스택이 이미 떠 있다면 첫 단계는 `down`에도 `-f compose.local.yaml` 필요):

```bash
docker compose -f compose.yaml -f compose.local.yaml down -v   # 잔여 정리
docker compose -f compose.yaml -f compose.local.yaml up -d --build
./scripts/e2e-demo.sh
./scripts/verify.sh      # mode=local — 로컬 스택 전체 재시작 지속성까지 검증
./scripts/reset.sh       # reset target: local stack 확인 → restart api로 재시드
docker compose -f compose.yaml -f compose.local.yaml down -v
```

| 항목 | 결과 |
|---|---|
| 스택 기동 → `/actuator/health` db/minio UP | ✅ 로컬 postgres·minio 사용 확인 |
| `e2e-demo.sh` 16단계 | ✅ 전부 PASS, 증빙 `docs/evidence/m3-3/` 재생성 |
| `verify.sh` 헬스·익명 거부·재시작 지속성 | ✅ ALL CHECKS PASSED (mode=local) |
| `reset.sh` 대상 판별 + 재시드 | ✅ local 스택만 정리, `restart api` 후 시드 복구 |
| `down -v` 초기화 | ✅ 볼륨 포함 완전 삭제 |

검증일: 2026-09-23, 커밋 기준 HEAD.

## 미검증 목록 근거

README "한계·미검증 범위"의 각 항목은 이전 마일스톤 문서에서 수렴한 것이다:

- TLS/CSRF/CORS/rate-limit — `docs/m3-2-security-regression.md`
- 카페24 웹훅·실PDF·발주사 정책 — 공고 요구 vs 데모 범위, `docs/m1-4`, `docs/m2-1`
- 전달 파일 회수 불가·presigned 잔여 유효 — `docs/m2-4` 실험 결과
- 백업/DR/모니터링 미구현 — 공고 산출물 범위 밖으로 합의된 MVP 경계
