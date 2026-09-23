#!/usr/bin/env bash
# M0-1 verification: compose health, anonymous denial, restart persistence.
# Usage: ./scripts/verify.sh   (expects stack already up, or run with --up to start it)
set -euo pipefail
cd "$(dirname "$0")/.."

COMPOSE="docker compose"
NET="score-demo_default"
ORIG="score-originals"
COPIES="score-copies"
MINIO_USER="${MINIO_ROOT_USER:-score-demo}"
MINIO_PW="${MINIO_ROOT_PASSWORD:-score-demo-local-secret}"

pass() { echo "PASS  $*"; }
fail() { echo "FAIL  $*"; exit 1; }

if [ "${1:-}" = "--up" ]; then
  $COMPOSE up --build -d
fi

echo "== waiting for api healthy =="
for i in $(seq 1 60); do
  s=$($COMPOSE ps --format json 2>/dev/null | python3 -c "import sys,json;print([s.get('Health','') for s in [json.loads(l) for l in sys.stdin if l.strip()] if s.get('Name','').endswith('-api-1')])" 2>/dev/null || true)
  [ "$s" = "['healthy']" ] && break
  sleep 2
done

echo "== 1. API health =="
body=$(curl -fsS http://localhost:8080/actuator/health)
echo "$body"
echo "$body" | grep -q '"status":"UP"' || fail "api status not UP"
echo "$body" | grep -q '"minio"' || fail "minio component missing"
pass "api /actuator/health UP with minio component"

echo "== 2. anonymous access denied =="
code=$(curl -s -o /tmp/anon-list.xml -w "%{http_code}" "http://localhost:9000/$ORIG/")
grep -qiE "AccessDenied" /tmp/anon-list.xml || fail "anonymous list not denied (got $code)"
pass "anonymous list on $ORIG denied ($code)"

echo marker | docker run -i --rm --network "$NET" --entrypoint /bin/sh quay.io/minio/mc:latest \
  -c "mc alias set local http://minio:9000 $MINIO_USER $MINIO_PW >/dev/null && mc pipe local/$ORIG/marker.txt" >/dev/null
code=$(curl -s -o /tmp/anon-obj.xml -w "%{http_code}" "http://localhost:9000/$ORIG/marker.txt")
grep -qiE "AccessDenied|NoSuchKey" /tmp/anon-obj.xml || fail "anonymous object GET leaked (got $code)"
grep -qi "AccessDenied" /tmp/anon-obj.xml && pass "anonymous object GET denied ($code AccessDenied)" || fail "anonymous GET returned $code but object existence leaked via NoSuchKey"

echo "== 3. restart persistence =="
docker compose exec -T postgres psql -U "${POSTGRES_USER:-score}" -d "${POSTGRES_DB:-scoredemo}" \
  -c "CREATE TABLE IF NOT EXISTS demo_marker(v text); INSERT INTO demo_marker VALUES ('persist-check');" >/dev/null
$COMPOSE down >/dev/null
$COMPOSE up -d >/dev/null
for i in $(seq 1 60); do
  curl -fsS http://localhost:8080/actuator/health >/dev/null 2>&1 && break
  sleep 2
done
row=$(docker compose exec -T postgres psql -U "${POSTGRES_USER:-score}" -d "${POSTGRES_DB:-scoredemo}" -tAc "SELECT v FROM demo_marker LIMIT 1")
[ "$row" = "persist-check" ] || fail "postgres data lost after restart"
pass "postgres data persisted across restart"
obj=$(docker run --rm --network "$NET" --entrypoint /bin/sh quay.io/minio/mc:latest \
  -c "mc alias set local http://minio:9000 $MINIO_USER $MINIO_PW >/dev/null && mc cat local/$ORIG/marker.txt" 2>/dev/null || true)
[ "$obj" = "marker" ] || fail "minio object lost after restart"
pass "minio object persisted across restart"

echo
echo "ALL CHECKS PASSED"
