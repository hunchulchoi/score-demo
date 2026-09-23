#!/usr/bin/env bash
# M0-1 verification: compose health, anonymous denial on BOTH buckets,
# restart persistence. Usage: ./scripts/verify.sh [--up]
set -euo pipefail
cd "$(dirname "$0")/.."

# .env 재정의가 있으면 compose와 동일하게 반영
if [ -f .env ]; then set -a; . ./.env; set +a; fi

ORIG="${S3_BUCKET_ORIGINALS:-score-originals}"
COPIES="${S3_BUCKET_COPIES:-score-copies}"
MINIO_USER="${MINIO_ROOT_USER:-score-demo}"
MINIO_PW="${MINIO_ROOT_PASSWORD:-score-demo-local-secret}"
PG_USER="${POSTGRES_USER:-score}"
PG_DB="${POSTGRES_DB:-scoredemo}"
MC_IMAGE="quay.io/minio/mc:RELEASE.2025-08-13T08-35-41Z"
COMPOSE="docker compose"

pass() { echo "PASS  $*"; }
fail() { echo "FAIL  $*"; exit 1; }

if [ "${1:-}" = "--up" ]; then
  $COMPOSE up --build -d
fi

NET=$(docker inspect "$($COMPOSE ps -q minio)" --format '{{range $k,$v := .NetworkSettings.Networks}}{{$k}}{{end}}' 2>/dev/null || true)
[ -n "$NET" ] || fail "minio container network not found (is the stack up?)"

mcsh() {
  docker run -i --rm --network "$NET" --entrypoint /bin/sh "$MC_IMAGE" \
    -c "mc alias set local http://minio:9000 $MINIO_USER $MINIO_PW >/dev/null && $*"
}

echo "== waiting for api healthy =="
healthy=""
for i in $(seq 1 60); do
  curl -fsS http://localhost:8080/actuator/health >/dev/null 2>&1 && { healthy=1; break; }
  sleep 2
done
[ -n "$healthy" ] || fail "api did not become healthy within 120s"

echo "== 1. API health =="
body=$(curl -fsS http://localhost:8080/actuator/health)
echo "$body"
echo "$body" | grep -q '"status":"UP"' || fail "api status not UP"
echo "$body" | grep -q '"minio"' || fail "minio component missing"
pass "api /actuator/health UP with minio component"

echo "== 2. anonymous access denied (both buckets) =="
for b in "$ORIG" "$COPIES"; do
  mcsh "printf 'marker' | mc pipe local/$b/marker.txt" >/dev/null
done
for b in "$ORIG" "$COPIES"; do
  code=$(curl -s -o /tmp/anon-list.xml -w "%{http_code}" "http://localhost:9000/$b/")
  grep -qiE "AccessDenied" /tmp/anon-list.xml || fail "anonymous list on $b not denied (got $code)"
  pass "anonymous list on $b denied ($code)"

  code=$(curl -s -o /tmp/anon-obj.xml -w "%{http_code}" "http://localhost:9000/$b/marker.txt")
  grep -qi "AccessDenied" /tmp/anon-obj.xml || fail "anonymous object GET on $b not denied (got $code)"
  pass "anonymous object GET on $b denied ($code AccessDenied)"
done

echo "== 3. restart persistence =="
$COMPOSE exec -T postgres psql -U "$PG_USER" -d "$PG_DB" \
  -c "CREATE TABLE IF NOT EXISTS demo_marker(v text); INSERT INTO demo_marker VALUES ('persist-check');" >/dev/null
$COMPOSE down >/dev/null
$COMPOSE up -d >/dev/null
ok=""
for i in $(seq 1 60); do
  curl -fsS http://localhost:8080/actuator/health >/dev/null 2>&1 && { ok=1; break; }
  sleep 2
done
[ -n "$ok" ] || fail "api did not come back after restart"
row=$($COMPOSE exec -T postgres psql -U "$PG_USER" -d "$PG_DB" -tAc "SELECT v FROM demo_marker LIMIT 1")
[ "$row" = "persist-check" ] || fail "postgres data lost after restart"
pass "postgres data persisted across restart"
for b in "$ORIG" "$COPIES"; do
  obj=$(mcsh "mc cat local/$b/marker.txt" 2>/dev/null || true)
  [ "$obj" = "marker" ] || fail "minio object in $b lost after restart"
  pass "minio object in $b persisted across restart"
done

echo
echo "ALL CHECKS PASSED"
