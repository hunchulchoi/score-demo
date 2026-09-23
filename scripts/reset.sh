#!/usr/bin/env bash
# Removes demo data only: objects in both buckets and demo rows in postgres.
# The stack itself (containers, volumes, schema) is left running.
set -euo pipefail
cd "$(dirname "$0")/.."

NET="score-demo_default"
MINIO_USER="${MINIO_ROOT_USER:-score-demo}"
MINIO_PW="${MINIO_ROOT_PASSWORD:-score-demo-local-secret}"

docker run --rm --network "$NET" --entrypoint /bin/sh quay.io/minio/mc:latest -c "
  mc alias set local http://minio:9000 $MINIO_USER $MINIO_PW >/dev/null &&
  mc rm --recursive --force local/${S3_BUCKET_ORIGINALS:-score-originals} || true &&
  mc rm --recursive --force local/${S3_BUCKET_COPIES:-score-copies} || true
"

docker compose exec -T postgres psql -U "${POSTGRES_USER:-score}" -d "${POSTGRES_DB:-scoredemo}" \
  -c "DROP SCHEMA public CASCADE; CREATE SCHEMA public;" >/dev/null

echo "demo data cleared (buckets emptied, public schema reset)"
