#!/usr/bin/env bash
# Removes demo data only: objects in both buckets and rows of known demo
# tables. The stack itself (containers, volumes, schema) is left running.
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

NET=$(docker inspect "$(docker compose ps -q minio)" --format '{{range $k,$v := .NetworkSettings.Networks}}{{$k}}{{end}}' 2>/dev/null || true)
[ -n "$NET" ] || { echo "FAIL  minio container network not found (is the stack up?)"; exit 1; }

# 이 데모 시스템의 모든 테이블은 데모 데이터만 담는다. M0-3+에서 스키마가
# 추가되면 테이블명 목록을 여기에 유지한다.
DEMO_TABLES="demo_marker orders order_item entitlement asset watermarked_copy download_attempt processed_event"

docker run -i --rm --network "$NET" --entrypoint /bin/sh "$MC_IMAGE" -c "
  set -e
  mc alias set local http://minio:9000 $MINIO_USER $MINIO_PW >/dev/null
  mc rm --recursive --force local/$ORIG
  mc rm --recursive --force local/$COPIES
"

docker compose exec -T postgres psql -U "$PG_USER" -d "$PG_DB" -v ON_ERROR_STOP=1 <<SQL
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

echo "demo data cleared (bucket objects removed, demo tables truncated)"
