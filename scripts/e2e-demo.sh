#!/usr/bin/env bash
# M3-3 수동 E2E + 증빙 수집 — 구동 중인 데모 스택을 HTTP로 관통한다.
#
# 절차(빈 로컬 환경 재현):
#   docker compose up -d --build     # 또는 compose.local.yaml 로컬 스택
#   ./scripts/e2e-demo.sh            # 기본 대상 http://localhost:8080
#
# 산출물: $EVIDENCE_DIR (기본 docs/evidence/m3-3)에 transcript.txt,
# 단계별 JSON 응답, 워터마크 PDF, sips 렌더 PNG를 남긴다.
# 의존: curl, jq, python3 (PDF 텍스트 추출), sips (렌더, 선택)
set -euo pipefail
cd "$(dirname "$0")/.."

BASE="${BASE_URL:-http://localhost:8080}"
EVIDENCE="${EVIDENCE_DIR:-docs/evidence/m3-3}"
mkdir -p "$EVIDENCE"
rm -f "$EVIDENCE"/* 2>/dev/null || true   # 재실행 시 이전 증빙은 폐기
T="$EVIDENCE/transcript.txt"; : > "$T"

log()  { echo "$*" | tee -a "$T"; }
fail() { log "FAIL  $*"; exit 1; }
pass() { log "PASS  $*"; }

command -v jq      >/dev/null || fail "jq 필요"
command -v python3 >/dev/null || fail "python3 필요(PDF 텍스트 추출)"

BODY_FILE=$(mktemp /tmp/e2e-body.XXXXXX)
HDR_FILE=$(mktemp /tmp/e2e-hdr.XXXXXX)

req() { # req <method> <path> <jar> [json-body] -> body를 stdout, 코드는 $CODE, 헤더는 $HDR_FILE
    local m="$1" p="$2" jar="$3" body="${4:-}"
    local args=(-s -D "$HDR_FILE" -o "$BODY_FILE" -w '%{http_code}' -X "$m"
                -H 'Content-Type: application/json')
    [ -n "$jar" ] && args+=(-b "$jar" -c "$jar")
    [ -n "$body" ] && args+=(-d "$body")
    CODE=$(curl "${args[@]}" "$BASE$p")
    cat "$BODY_FILE"
}

JA=$(mktemp /tmp/e2e-ja.XXXX); JB=$(mktemp /tmp/e2e-jb.XXXX); JO=$(mktemp /tmp/e2e-jo.XXXX)
rm -f "$JA" "$JB" "$JO"
trap 'rm -f "$JA" "$JB" "$JO" "$BODY_FILE" "$HDR_FILE" /tmp/e2e-o.json /tmp/e2e-oa.json /tmp/e2e-ob.json /tmp/e2e-od.json /tmp/e2e-d.json' EXIT

log "== M3-3 E2E 시연 — $BASE → $EVIDENCE =="

# 0 헬스
req GET /actuator/health "" >/dev/null; [ "$CODE" = 200 ] || fail "health $CODE"
pass "0  GET /actuator/health → 200"

# 1 미인증 거부
req GET /api/orders "" >/dev/null; [ "$CODE" = 401 ] || fail "anon $CODE"
pass "1  미인증 GET /api/orders → 401"

# 2 로그인
req POST /api/auth/login "$JA" '{"username":"buyer-a","password":"buyer-a-demo-pw"}' >"$EVIDENCE/02-login-a.json";   [ "$CODE" = 200 ] || fail "login a $CODE"
grep -qi 'set-cookie:.*JSESSIONID' "$HDR_FILE" || fail "login A 세션 쿠키 없음"
grep -qi 'HttpOnly' "$HDR_FILE" && grep -qi 'SameSite=Strict' "$HDR_FILE" \
  || fail "login A 쿠키 속성: $(grep -i set-cookie "$HDR_FILE")"
jq -e '.roles | index("ROLE_BUYER")' "$EVIDENCE/02-login-a.json" >/dev/null || fail "buyer-a 역할"
req POST /api/auth/login "$JB" '{"username":"buyer-b","password":"buyer-b-demo-pw"}' >"$EVIDENCE/02-login-b.json";   [ "$CODE" = 200 ] || fail "login b $CODE"
req POST /api/auth/login "$JO" '{"username":"operator","password":"operator-demo-pw"}' >"$EVIDENCE/02-login-op.json"; [ "$CODE" = 200 ] || fail "login op $CODE"
jq -e '.roles | index("ROLE_OPERATOR")' "$EVIDENCE/02-login-op.json" >/dev/null || fail "operator 역할"
pass "2  로그인 buyer-a/buyer-b/operator → 200, HttpOnly+SameSite=Strict 쿠키, 역할 확인"

# 3 대상 주문 탐색 — buyer-a/b 의 pending 주문과 첫 항목
req GET /api/admin/orders "$JO" >"$EVIDENCE/03-admin-orders.json"; [ "$CODE" = 200 ] || fail "admin orders $CODE"
ORDER_A=$(jq -r '[.orders[] | select(.buyerId=="buyer-a" and .status=="pending")][0].id // empty' "$EVIDENCE/03-admin-orders.json")
ORDER_B=$(jq -r '[.orders[] | select(.buyerId=="buyer-b" and .status=="pending")][0].id // empty' "$EVIDENCE/03-admin-orders.json")
[ -n "$ORDER_A" ] || fail "buyer-a pending 주문 없음 — 깨끗한 환경에서 재실행 (scripts/reset.sh 후 compose 기동)"
[ -n "$ORDER_B" ] || fail "buyer-b pending 주문 없음"
req GET "/api/admin/orders/$ORDER_A" "$JO" >/tmp/e2e-oa.json; [ "$CODE" = 200 ] || fail "admin detail A $CODE"
req GET "/api/admin/orders/$ORDER_B" "$JO" >/tmp/e2e-ob.json; [ "$CODE" = 200 ] || fail "admin detail B $CODE"
ITEM_A=$(jq -r '.items[0].id // empty' /tmp/e2e-oa.json)
ITEM_B=$(jq -r '.items[0].id // empty' /tmp/e2e-ob.json)
[ -n "$ITEM_A" ] && [ -n "$ITEM_B" ] || fail "pending 주문에 항목 없음 (A=$ITEM_A B=$ITEM_B)"
pass "3  시드 pending 주문 탐색 — A: order=$ORDER_A item=$ITEM_A / B: order=$ORDER_B item=$ITEM_B"

# 4 승인 전 다운로드 거부
req GET "/api/orders/$ORDER_A/items/$ITEM_A/download" "$JA" >"$EVIDENCE/04-pending-deny.json"; [ "$CODE" = 403 ] || fail "pending download $CODE"
grep -q ORDER_NOT_PAID "$EVIDENCE/04-pending-deny.json" || fail "code != ORDER_NOT_PAID"
pass "4  승인 전 다운로드 → 403 ORDER_NOT_PAID"

# 5 결제 확정 이벤트 (구매자A)
req POST /api/admin/events "$JO" "{\"eventId\":\"e2e-approve-a-$ORDER_A\",\"type\":\"payment.approved\",\"orderId\":$ORDER_A}" >"$EVIDENCE/05-approve-a.json"
[ "$CODE" = 200 ] || fail "approve $CODE"
jq -e '.result=="applied" and .orderStatus=="paid"' "$EVIDENCE/05-approve-a.json" >/dev/null || fail "approve 응답 $(cat "$EVIDENCE/05-approve-a.json")"
pass "5  payment.approved → order=$ORDER_A paid, entitlement 생성"

# 6 구매자A 주문 상세 — paid/active/남은횟수
req GET "/api/orders/$ORDER_A" "$JA" >"$EVIDENCE/06-order-a.json"; [ "$CODE" = 200 ] || fail "order detail $CODE"
jq -e --argjson it "$ITEM_A" '[.items[] | select(.id==$it)][0].entitlement
      | .status=="active" and .remainingDownloads==5' "$EVIDENCE/06-order-a.json" >/dev/null \
  || fail "entitlement 상태 불일치 $(cat "$EVIDENCE/06-order-a.json")"
pass "6  주문 상세 → paid, entitlement active, 남은 5/5"

# 7 개인화 PDF 다운로드 (구매자A)
PDF_A="$EVIDENCE/buyerA-order${ORDER_A}-item${ITEM_A}.pdf"
CODE=$(curl -s -b "$JA" -o "$PDF_A" -w '%{http_code}' "$BASE/api/orders/$ORDER_A/items/$ITEM_A/download")
[ "$CODE" = 200 ] || fail "download A → $CODE"
head -c5 "$PDF_A" | grep -q '%PDF-' || fail "A 다운로드가 PDF 아님"
TRACE_A=$(python3 - "$PDF_A" <<'PY'
import zlib, re, sys
d = open(sys.argv[1], 'rb').read()
hits = set()
for m in re.finditer(rb'stream\r?\n(.*?)endstream', d, re.S):
    try: x = zlib.decompress(m.group(1))
    except Exception: continue
    for t in re.findall(rb'\((.*?)\)\s*Tj', x):
        s = t.decode('utf-8', 'replace')
        if 'TRC-' in s: hits.add(s.strip())
print(';'.join(sorted(hits)))
PY
)
[ -n "$TRACE_A" ] || fail "A PDF에서 TRC 워터마크 미발견"
pass "7  다운로드 → 200, 워터마크: $TRACE_A"

# 8 카운트 차감
req GET "/api/orders/$ORDER_A" "$JA" >/tmp/e2e-o.json; [ "$CODE" = 200 ] || fail "detail $CODE"
jq -e --argjson it "$ITEM_A" '[.items[] | select(.id==$it)][0].entitlement.remainingDownloads==4' /tmp/e2e-o.json >/dev/null || fail "remaining != 4: $(cat /tmp/e2e-o.json)"
pass "8  카운트 차감 → 남은 4/5"

# 9 구매자B 승인+다운로드 — 다른 추적 ID
req POST /api/admin/events "$JO" "{\"eventId\":\"e2e-approve-b-$ORDER_B\",\"type\":\"payment.approved\",\"orderId\":$ORDER_B}" >/dev/null; [ "$CODE" = 200 ] || fail "approve B $CODE"
PDF_B="$EVIDENCE/buyerB-order${ORDER_B}-item${ITEM_B}.pdf"
CODE=$(curl -s -b "$JB" -o "$PDF_B" -w '%{http_code}' "$BASE/api/orders/$ORDER_B/items/$ITEM_B/download")
[ "$CODE" = 200 ] || fail "download B → $CODE"
TRACE_B=$(python3 - "$PDF_B" <<'PY'
import zlib, re, sys
d = open(sys.argv[1], 'rb').read()
hits = set()
for m in re.finditer(rb'stream\r?\n(.*?)endstream', d, re.S):
    try: x = zlib.decompress(m.group(1))
    except Exception: continue
    for t in re.findall(rb'\((.*?)\)\s*Tj', x):
        s = t.decode('utf-8', 'replace')
        if 'TRC-' in s: hits.add(s.strip())
print(';'.join(sorted(hits)))
PY
)
[ -n "$TRACE_B" ] && [ "$TRACE_B" != "$TRACE_A" ] || fail "B 추적 ID 문제: $TRACE_B"
pass "9  구매자B 다운로드 → 워터마크 $TRACE_B (A와 상이)"

# 10 IDOR — A가 B 항목 다운로드 → 404
req GET "/api/orders/$ORDER_B/items/$ITEM_B/download" "$JA" >/dev/null; [ "$CODE" = 404 ] || fail "idor $CODE"
pass "10 IDOR A→B 다운로드 → 404"

# 11 횟수 소진 → 거부
for i in 2 3 4 5; do
  CODE=$(curl -s -b "$JA" -o /dev/null -w '%{http_code}' "$BASE/api/orders/$ORDER_A/items/$ITEM_A/download")
  [ "$CODE" = 200 ] || fail "download #$i → $CODE"
done
req GET "/api/orders/$ORDER_A/items/$ITEM_A/download" "$JA" >"$EVIDENCE/11-exhausted.json"
[ "$CODE" = 403 ] || fail "exhaust $CODE"
grep -q 'ENTITLEMENT_EXHAUSTED\|DOWNLOAD_LIMIT_EXCEEDED' "$EVIDENCE/11-exhausted.json" || fail "exhaust code $(cat "$EVIDENCE/11-exhausted.json")"
pass "11 5회 소진 후 추가 요청 → 403 $(jq -r .code "$EVIDENCE/11-exhausted.json")"

# 12 거부 사유 재현 — 거부 상태(비active 또는 expires_at 경과)인
#    buyer-a 항목만 골라 시도한다. 시드가 만료·소진·환불 주문을 보장하므로
#    세 코드가 반드시 관측돼야 한다(정상 항목의 카운트는 소비하지 않는다).
req GET /api/orders "$JA" >"$EVIDENCE/12-buyer-orders.json"; [ "$CODE" = 200 ] || fail "buyer orders $CODE"
SEEN=""
for OID in $(jq -r '.orders[].id' "$EVIDENCE/12-buyer-orders.json"); do
  req GET "/api/orders/$OID" "$JA" >/tmp/e2e-od.json || continue
  # 거부 대상: entitlement가 있고 (status != active) 또는 expires_at 경과
  for ITEM in $(jq -r '.items[]
      | select(.entitlement != null)
      | select(.entitlement.status != "active"
               or ((.entitlement.expiresAt // "2999-01-01T00:00:00Z"
                    | sub("\\.[0-9]+Z$"; "Z") | fromdateiso8601) < now))
      | .id' /tmp/e2e-od.json); do
    req GET "/api/orders/$OID/items/$ITEM/download" "$JA" >/tmp/e2e-d.json || true
    BODY=$(head -c 100 /tmp/e2e-d.json 2>/dev/null | LC_ALL=C tr -d '\n')
    [ "$CODE" = 403 ] || fail "거부 상태 항목 item=$ITEM → $CODE (403 기대) $BODY"
    SEEN="$SEEN $(jq -r '.code // empty' /tmp/e2e-d.json 2>/dev/null || true)"
    log "    item=$ITEM order=$OID → HTTP $CODE $BODY"
  done
done
for need in ENTITLEMENT_EXPIRED ENTITLEMENT_EXHAUSTED ORDER_NOT_PAID; do
  case " $SEEN " in *" $need "*) ;; *) fail "거부 코드 $need 미관측 — 시드 확인 (관측:$SEEN)";; esac
done
pass "12 거부 사유 재현 — 관측 코드:$SEEN"

# 13 환불 후 즉시 차단
req POST /api/admin/events "$JO" "{\"eventId\":\"e2e-refund-a-$ORDER_A\",\"type\":\"payment.cancelled\",\"orderId\":$ORDER_A}" >"$EVIDENCE/13-refund.json"; [ "$CODE" = 200 ] || fail "refund $CODE"
jq -e '.orderStatus=="refunded"' "$EVIDENCE/13-refund.json" >/dev/null || fail "refund $(cat "$EVIDENCE/13-refund.json")"
req GET "/api/orders/$ORDER_A/items/$ITEM_A/download" "$JA" >"$EVIDENCE/13-after-refund.json"
[ "$CODE" = 403 ] || fail "after refund $CODE"
grep -q ORDER_NOT_PAID "$EVIDENCE/13-after-refund.json" || fail "after refund code"
pass "13 payment.cancelled → refunded, 재요청 → 403 ORDER_NOT_PAID"

# 14 운영자 감사 로그 — 시도 이력 노출, 객체 키 미노출
req GET "/api/admin/orders/$ORDER_A" "$JO" >"$EVIDENCE/14-admin-order-$ORDER_A.json"; [ "$CODE" = 200 ] || fail "admin detail $CODE"
jq -e --argjson it "$ITEM_A" '[.items[] | select(.id==$it)][0].attempts | length > 0' "$EVIDENCE/14-admin-order-$ORDER_A.json" >/dev/null || fail "attempts 없음"
grep -qE 'copies/|originals/' "$EVIDENCE/14-admin-order-$ORDER_A.json" && fail "객체 키 노출"
pass "14 운영자 상세 → 시도 이력 확인, 객체 키 미노출"

# 15 사본 객체 존재 — watermarked_copy.ready는 headObject 검증 후에만
#    기록되고, 7단계에서 실바이트가 스트리밍됐으므로 객체 존재가 전이적으로
#    입증된다. 익명 접근 거부는 verify.sh가 담당.
jq -e --argjson it "$ITEM_A" '[.items[] | select(.id==$it)][0].copy.status == "ready"' "$EVIDENCE/14-admin-order-$ORDER_A.json" >/dev/null \
  || fail "사본 ready 아님: $(cat "$EVIDENCE/14-admin-order-$ORDER_A.json")"
pass "15 사본 존재 — copy.status=ready (생성 시 headObject 검증 + 스트리밍 실바이트)"

# 16 렌더 증빙 (sips — macOS). 원본/워터마크 사본 첫 페이지 PNG
if command -v sips >/dev/null; then
  PROD_A=$(jq -r --argjson it "$ITEM_A" '[.items[] | select(.id==$it)][0].productId' /tmp/e2e-oa.json)
  ORIG=$(jq -r --arg p "$PROD_A" '.[] | select(.productId==$p) | .file' src/main/resources/samples/manifest.json 2>/dev/null || true)
  [ -n "$ORIG" ] && [ -f "src/main/resources/samples/$ORIG" ] && \
    sips -s format png "src/main/resources/samples/$ORIG" \
      --out "$EVIDENCE/original-$ORIG.png" >/dev/null 2>&1 || true
  sips -s format png "$PDF_A" --out "$EVIDENCE/buyerA-render.png" >/dev/null 2>&1 || log "    (sips 렌더 생략: PDF 미지원)"
  sips -s format png "$PDF_B" --out "$EVIDENCE/buyerB-render.png" >/dev/null 2>&1 || true
  pass "16 원본/사본 렌더 PNG 저장 (가능한 경우)"
fi

log "== 완료 — 증빙: $EVIDENCE =="
