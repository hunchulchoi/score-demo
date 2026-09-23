#!/usr/bin/env bash
# Removes demo data only: objects in both buckets and rows of known demo
# tables. 대상 인프라는 .env가 정한다 (원격 dev.devfor.link 또는 로컬).
set -euo pipefail
cd "$(dirname "$0")/.."

if [ -f .env ]; then set -a; . ./.env; set +a; fi

ORIG="${S3_BUCKET_ORIGINALS:-score-demo-originals}"
COPIES="${S3_BUCKET_COPIES:-score-demo-copies}"
MC_IMAGE="quay.io/minio/mc:RELEASE.2025-08-13T08-35-41Z"

MINIO_CID=$(docker compose ps -q minio 2>/dev/null || true)
if [ -n "$MINIO_CID" ]; then
  NET=$(docker inspect "$MINIO_CID" --format '{{range $k,$v := .NetworkSettings.Networks}}{{$k}}{{end}}')
  MC_ENDPOINT="http://minio:9000"
  MC_NET="--network $NET"
  S3_KEY="${MINIO_ROOT_USER:-score-demo}"
  S3_SECRET="${MINIO_ROOT_PASSWORD:-score-demo-local-secret}"
else
  MC_ENDPOINT="${S3_ENDPOINT:?원격 모드: .env에 S3_ENDPOINT 필요}"
  MC_NET=""
  S3_KEY="${S3_ACCESS_KEY_ID:-${AWS_ACCESS_KEY_ID:-}}"
  S3_SECRET="${S3_SECRET_ACCESS_KEY:-${AWS_SECRET_ACCESS_KEY:-}}"
fi

# 이 데모 시스템의 모든 테이블은 데모 데이터만 담는다. 스키마 추가 시 목록 유지.
DEMO_TABLES="demo_marker orders order_item entitlement asset watermarked_copy download_attempt processed_event"

docker run -i --rm $MC_NET --entrypoint /bin/sh "$MC_IMAGE" -c "
  set -e
  mc alias set t $MC_ENDPOINT $S3_KEY $S3_SECRET >/dev/null
  mc rm --recursive --force t/$ORIG
  mc rm --recursive --force t/$COPIES
"

PSQL="docker run --rm -i postgres:17-alpine psql"
if [ -n "${DATABASE_URL:-}" ]; then
  $PSQL "$DATABASE_URL" -v ON_ERROR_STOP=1 <<SQL
DO \$\$
DECLARE t text;
BEGIN
  FOREACH t IN ARRAY string_to_array('$DEMO_TABLES', ' ') LOOP
    IF to_regclass('public.' || t) IS NOT NULL THEN
      EXECUTE format('TRUNCATE TABLE %I RESTART IDENTITY CASCADE', t);
    END IF;
  END LOOP;
END \$\$;
SQL
else
  docker compose exec -T postgres psql -U "${POSTGRES_USER:-score}" -d "${POSTGRES_DB:-scoredemo}" -v ON_ERROR_STOP=1 <<SQL
DO \$\$
DECLARE t text;
BEGIN
  FOREACH t IN ARRAY string_to_array('$DEMO_TABLES', ' ') LOOP
    IF to_regclass('public.' || t) IS NOT NULL THEN
      EXECUTE format('TRUNCATE TABLE %I RESTART IDENTITY CASCADE', t);
    END IF;
  END LOOP;
END \$\$;
SQL
fi

echo "demo data cleared (bucket objects removed, demo tables truncated)"
