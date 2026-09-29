#!/usr/bin/env bash
# M4-4 카페24 연결 데모 — 합성 상품 등록(upstream) → 주문 조회(upstream)
# → 모의 결제 승인(로컬 이벤트) → 워터마킹 다운로드.
#
# 카페24 주문은 로컬 주문과 연결되지 않는다 — 4단계는 upstream 상태
# 참조 증빙이며, 6단계의 권한 부여는 명시적으로 *모의* 단계다(실 결제
# 이벤트가 테스트몰에서 오지 않으므로). 프로덕션 경계는
# docs/m4-4-handover.md 참조.
#
# 절차:  docker compose -f compose.yaml up -d api   # OAuth 동의 완료 후
#        ./scripts/m4-4-cafe24-e2e.sh
# 산출물: docs/evidence/m4-4/ (transcript + 단계별 JSON + 워터마크 PDF)
# 의존: curl, jq, python3
set -euo pipefail
cd "$(dirname "$0")/.."

BASE="${BASE_URL:-http://localhost:8080}"
EVIDENCE="${EVIDENCE_DIR:-docs/evidence/m4-4}"
# 증빙 디렉터리 오지정 사고 방지 — docs/evidence 아래 경로만 비운다
case "$EVIDENCE" in
    docs/evidence/*) ;;
    *) echo "EVIDENCE_DIR은 docs/evidence/ 아래로 지정하세요: $EVIDENCE" >&2
       exit 1 ;;
esac
mkdir -p "$EVIDENCE"; rm -f "$EVIDENCE"/* 2>/dev/null || true
T="$EVIDENCE/transcript.txt"; : > "$T"
log() { echo "$*" | tee -a "$T"; }
fail() { log "FAIL  $*"; exit 1; }
pass() { log "PASS  $*"; }

command -v jq >/dev/null || fail "jq 필요"
command -v python3 >/dev/null || fail "python3 필요"

BODY=$(mktemp /tmp/m44-b.XXXXXX)
JA=$(mktemp /tmp/m44-ja.XXXX); JO=$(mktemp /tmp/m44-jo.XXXX)
trap 'rm -f "$JA" "$JO" "$BODY"' EXIT

req() { # req <method> <path> <jar> [json]
    local m="$1" p="$2" jar="$3" body="${4:-}"
    local args=(-s --connect-timeout 5 --max-time 60 -o "$BODY"
                -w '%{http_code}' -X "$m"
                -H 'Content-Type: application/json')
    [ -n "$jar" ] && args+=(-b "$jar" -c "$jar")
    [ -n "$body" ] && args+=(-d "$body")
    if ! CODE=$(curl "${args[@]}" "$BASE$p"); then
        fail "전송 오류: $m $p"
    fi
    cat "$BODY"
}

log "== M4-4 카페24 연결 데모 — $BASE =="

req GET /actuator/health "" >/dev/null
[ "$CODE" = 200 ] || fail "health $CODE"
pass "0  GET /actuator/health → 200"

req POST /api/auth/login "$JO" '{"username":"operator","password":"operator-demo-pw"}' >/dev/null
[ "$CODE" = 200 ] || fail "operator login $CODE"
pass "1  operator 로그인"

OUT=$(req GET /api/admin/cafe24/status "$JO")
echo "$OUT" > "$EVIDENCE/02-status.json"
jq -e '.connected == true' <<<"$OUT" >/dev/null || fail "카페24 미연결 — OAuth 동의 먼저"
pass "2  카페24 연결 상태 connected ($(jq -r .mallId <<<"$OUT"))"

OUT=$(req POST /api/admin/cafe24/products/sync "$JO" '{}')
echo "$OUT" > "$EVIDENCE/03-sync.json"
[ "$CODE" = 200 ] || fail "sync HTTP $CODE: $OUT"
jq -e 'has("created") and has("failed")' <<<"$OUT" >/dev/null || fail "sync 응답 형식: $OUT"
FAILS=$(jq '.failed | length' <<<"$OUT")
[ "$FAILS" = 0 ] || fail "sync 실패 항목: $OUT"
pass "3  상품 동기화 — created=$(jq .created <<<"$OUT") updated=$(jq .updated <<<"$OUT") unchanged=$(jq .unchanged <<<"$OUT") skipped=$(jq .skipped <<<"$OUT")"

TODAY=$(date +%F); MONTH_AGO=$(date -v-30d +%F 2>/dev/null || date -d '30 days ago' +%F)
OUT=$(req GET "/api/admin/cafe24/orders?start_date=$MONTH_AGO&end_date=$TODAY&limit=20" "$JO")
echo "$OUT" > "$EVIDENCE/04-upstream-orders.json"
[ "$CODE" = 200 ] || fail "주문 조회 HTTP $CODE: $OUT"
pass "4  upstream 주문 조회(참조) — 최근 30일 count=$(jq .count <<<"$OUT")  ※ 카페24 주문은 로컬 주문과 연결되지 않음"

OUT=$(req GET "/api/admin/cafe24/webhooks?limit=10" "$JO")
echo "$OUT" > "$EVIDENCE/05-webhooks.json"
[ "$CODE" = 200 ] || fail "웹훅 이력 HTTP $CODE: $OUT"
pass "5  웹훅 수신 이력 — $(jq '.events | length' <<<"$OUT")건 (실시간 주문 이벤트는 테스트 앱 미제공 — 문서 §참조)"

# 6 모의 권한 부여: 로컬 pending 주문에 payment.approved 이벤트
OUT=$(req GET /api/admin/orders "$JO"); echo "$OUT" > "$EVIDENCE/06-orders.json"
[ "$CODE" = 200 ] || fail "로컬 주문 목록 HTTP $CODE"
OID=$(jq -r '[.orders[] | select(.status=="pending" and .buyerId=="buyer-a")][0].id // empty' <<<"$OUT")
[ -n "$OID" ] || fail "buyer-a의 pending 로컬 주문 없음 — reset.sh로 재시드 후 재실행"
OUT=$(req POST /api/admin/events "$JO" "{\"eventId\":\"m44-$OID-$(date +%s)\",\"type\":\"payment.approved\",\"orderId\":$OID}")
echo "$OUT" > "$EVIDENCE/06-approve.json"
[ "$CODE" = 200 ] || fail "모의 이벤트 HTTP $CODE: $OUT"
jq -e '.result=="applied" and .orderStatus=="paid"' <<<"$OUT" >/dev/null || fail "승인 거부: $OUT"
pass "6  모의 결제 승인 payment.approved → order #$OID paid (명시적 모의 단계)"

# 7 구매자 다운로드 → 워터마크 확인
req POST /api/auth/login "$JA" '{"username":"buyer-a","password":"buyer-a-demo-pw"}' >/dev/null
[ "$CODE" = 200 ] || fail "buyer login $CODE"
OUT=$(req GET "/api/orders/$OID" "$JA"); echo "$OUT" > "$EVIDENCE/07-detail.json"
IID=$(jq -r '.items[0].id // empty' <<<"$OUT")
[ -n "$IID" ] || fail "주문 항목 없음"
curl -s -b "$JA" -o "$EVIDENCE/07-download.pdf" -w '%{http_code}' \
    "$BASE/api/orders/$OID/items/$IID/download" > "$EVIDENCE/07-dl-code.txt"
[ "$(cat "$EVIDENCE/07-dl-code.txt")" = 200 ] || fail "다운로드 $(cat "$EVIDENCE/07-dl-code.txt")"
TRC=$(python3 - "$EVIDENCE/07-download.pdf" <<'PY' 2>/dev/null || true
import sys,zlib,re
d=open(sys.argv[1],'rb').read()
txt=b''
for m in re.finditer(rb'stream\r?\n(.*?)endstream', d, re.S):
    try: txt += zlib.decompress(m.group(1))
    except Exception: pass
m=re.search(rb'TRC-[0-9A-F]+', txt)
print(m.group(0).decode() if m else '')
PY
)
[ -n "$TRC" ] || fail "워터마크 TRC 코드 미발견"
pass "7  구매자 다운로드 → 200, 워터마크 $TRC 추출 확인"

log "== 완료 — 증빙은 $EVIDENCE =="
