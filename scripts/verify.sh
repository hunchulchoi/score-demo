#!/usr/bin/env bash
# M0-1 verification: api health, anonymous denial on BOTH buckets,
# restart persistence. 대상 인프라는 .env가 정한다:
#   - .env의 S3_ENDPOINT가 dev.devfor.link → 원격 MinIO/Postgres 검증
#   - 로컬 compose minio 컨테이너가 떠 있으면 → 로컬 검증 (compose.local.yaml)
# Usage: ./scripts/verify.sh [--up]
set -euo pipefail
cd "$(dirname "$0")/.."

if [ -f .env ]; then set -a; . ./.env; set +a; fi

ORIG="${S3_BUCKET_ORIGINALS:-score-demo-originals}"
COPIES="${S3_BUCKET_COPIES:-score-demo-copies}"
MC_IMAGE="quay.io/minio/mc:RELEASE.2025-08-13T08-35-41Z"
COMPOSE="docker compose"

pass() { echo "PASS  $*"; }
fail() { echo "FAIL  $*"; exit 1; }

if [ "${1:-}" = "--up" ]; then
  $COMPOSE up --build -d
fi

# --- 모드 판별: 로컬 스택 컨테이너가 살아 있으면 로컬, 아니면 원격(.env) ---
# 컨테이너 이름으로 직접 탐지한다 — `docker compose ps`는 기본 compose 파일만
# 보기 때문에 compose.local로 띄운 서비스를 놓치고 원격으로 새는 사고가 있었다.
MINIO_CID=$(docker ps -q --filter "name=^score-demo-minio-" | head -1 || true)
PG_CID=$(docker ps -q --filter "name=^score-demo-postgres-" | head -1 || true)
if [ -n "$MINIO_CID" ]; then
  NET=$(docker inspect "$MINIO_CID" --format '{{range $k,$v := .NetworkSettings.Networks}}{{$k}}{{end}}')
  MC_ENDPOINT="http://minio:9000"
  MC_NET="--network $NET"
  ANON_BASE="http://localhost:9000"
  S3_KEY="${MINIO_ROOT_USER:-score-demo}"
  S3_SECRET="${MINIO_ROOT_PASSWORD:-score-demo-local-secret}"
  MODE="local"
  COMPOSE="docker compose -f compose.yaml -f compose.local.yaml"
else
  MC_ENDPOINT="${S3_ENDPOINT:?원격 모드: .env에 S3_ENDPOINT 필요}"
  MC_NET=""
  # 익명 접근은 공개용 HTTPS URL 우선 (S3_PUBLIC_URL은 http→301 리다이렉트 가능)
  ANON_BASE="${AWS_ENDPOINT_URL_S3:-${S3_PUBLIC_URL:-$S3_ENDPOINT}}"
  S3_KEY="${S3_ACCESS_KEY_ID:-${AWS_ACCESS_KEY_ID:-}}"
  S3_SECRET="${S3_SECRET_ACCESS_KEY:-${AWS_SECRET_ACCESS_KEY:-}}"
  MODE="remote"
  [ -n "$S3_KEY" ] || fail "S3_ACCESS_KEY_ID or AWS_ACCESS_KEY_ID required"
fi
echo "mode=$MODE  anon_base=$ANON_BASE"

mcsh() {
  docker run -i --rm $MC_NET --entrypoint /bin/sh "$MC_IMAGE" \
    -c "mc alias set t $MC_ENDPOINT $S3_KEY $S3_SECRET >/dev/null && $*"
}

psqlc() {
  # 재시작 검증 후에는 컨테이너 ID가 바뀌므로 호출마다 재해석한다
  local cid
  cid=$(docker ps -q --filter "name=^score-demo-postgres-" | head -1 || true)
  if [ -n "$cid" ]; then
    docker exec -i "$cid" psql -U "${POSTGRES_USER:-score}" -d "${POSTGRES_DB:-scoredemo}" "$@"
  else
    docker run --rm postgres:17-alpine psql "${DATABASE_URL:?원격 모드: .env에 DATABASE_URL 필요}" "$@"
  fi
}

echo "== waiting for api healthy =="
healthy=""
for i in $(seq 1 90); do
  curl -fsS http://localhost:8080/actuator/health >/dev/null 2>&1 && { healthy=1; break; }
  sleep 2
done
[ -n "$healthy" ] || fail "api did not become healthy within 180s"

echo "== 1. API health =="
body=$(curl -fsS http://localhost:8080/actuator/health)
echo "$body"
echo "$body" | grep -q '"status":"UP"' || fail "api status not UP"
echo "$body" | grep -q '"minio"' || fail "minio component missing"
pass "api /actuator/health UP with minio component"

echo "== 2. anonymous access denied (both buckets) =="
for b in "$ORIG" "$COPIES"; do
  mcsh "printf 'marker' | mc pipe t/$b/marker.txt" >/dev/null
done
for b in "$ORIG" "$COPIES"; do
  code=$(curl -s --max-time 10 -o /tmp/anon-list.xml -w "%{http_code}" "$ANON_BASE/$b/")
  grep -qiE "AccessDenied" /tmp/anon-list.xml || fail "anonymous list on $b not denied (got $code)"
  pass "anonymous list on $b denied ($code)"

  code=$(curl -s --max-time 10 -o /tmp/anon-obj.xml -w "%{http_code}" "$ANON_BASE/$b/marker.txt")
  grep -qi "AccessDenied" /tmp/anon-obj.xml || fail "anonymous object GET on $b not denied (got $code)"
  pass "anonymous object GET on $b denied ($code AccessDenied)"
done

echo "== 3. restart persistence =="
psqlc -c "CREATE TABLE IF NOT EXISTS demo_marker(v text); INSERT INTO demo_marker VALUES ('persist-check');" >/dev/null
$COMPOSE down >/dev/null
$COMPOSE up -d >/dev/null
ok=""
for i in $(seq 1 90); do
  curl -fsS http://localhost:8080/actuator/health >/dev/null 2>&1 && { ok=1; break; }
  sleep 2
done
[ -n "$ok" ] || fail "api did not come back after restart"
row=$(psqlc -tAc "SELECT v FROM demo_marker LIMIT 1")
[ "$row" = "persist-check" ] || fail "postgres data lost after restart"
pass "postgres data persisted across restart"
for b in "$ORIG" "$COPIES"; do
  obj=$(mcsh "mc cat t/$b/marker.txt" 2>/dev/null || true)
  [ "$obj" = "marker" ] || fail "minio object in $b lost after restart"
  pass "minio object in $b persisted across restart"
done

echo
echo "ALL CHECKS PASSED (mode=$MODE)"
