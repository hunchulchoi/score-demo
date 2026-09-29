package com.wishket.scoredemo.cafe24;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 카페24 실시간 웹훅 수신 서비스 (M4-3).
 *
 * <p>페이로드 형식: {@code {"event_no": 90023, "resource": {"mall_id": ...,
 * "event_code": ..., "order_id": ..., ...}}}. 카페24 웹훅은 HMAC 서명을
 * 제공하지 않으므로 출처 검증은 두 단계다:
 * <ol>
 *   <li>수신 URL path의 시크릿 토큰({@code CAFE24_WEBHOOK_SECRET}) — 등록
 *       URL의 비밀성. 미설정이면 모든 이벤트를 {@code verified=false}로
 *       기록한다(관측 데이터로 취급, 신뢰 처리 금지).</li>
 *   <li>{@code resource.mall_id} 일치 — 내용 sanity 체크.</li>
 * </ol>
 *
 * <p>고유 eventId가 없어 중복은 내용 해시({@code event_no|mall_id|order_id|
 * event_code|시각필드})로 판정한다. 시각 필드는 위조될 수 있어 dedup는
 * "동일 본문 재전송"만 정확히 잡는 한계가 있고, 전이 적용은 절대 웹훅을
 * 진실로 쓰지 않는다 — 기록·매핑 계약용이며 실제 상태는 Admin API 조회다.
 *
 * <p>방어: IP별 분당 수신 한도(기본 60), 저장 본문은 PII 키 스트리핑 후
 * JSON으로 저장한다.
 */
@Service
public class Cafe24WebhookService {

    private static final Set<String> PAID_CODES =
            Set.of("paid_order");
    private static final Set<String> CANCELLED_CODES = Set.of(
            "refund_order", "cancel_order", "cancellation_complete",
            "cancel_unpaid_order", "auto_order_cancel",
            "return_complete_refunded");
    private static final Set<String> PENDING_CODES =
            Set.of("create_order", "unpaid");
    private static final Set<String> CLAIM_CODES = Set.of(
            "cancel_order_request", "return_order_request",
            "unrefund_order", "return_order_process",
            "return_order", "exchange_order_request");

    /** 저장 페이로드에서 제거할 개인정보 키(소문자 정규화 후 비교). */
    private static final Set<String> PII_KEYS = Set.of(
            "member_name", "buyer_name", "member_id", "phone", "cell_phone",
            "cellphone", "email", "address1", "address2", "zipcode",
            "shipping_address", "recipient_name", "recipient_phone",
            "recipient_cellphone", "buyer_ip", "id_card_number");

    private static final int DEFAULT_RATE_LIMIT_PER_MINUTE = 60;

    private final JdbcTemplate jdbc;
    private final Cafe24Properties props;
    private final tools.jackson.databind.ObjectMapper json;
    private final int rateLimitPerMinute;
    private final java.util.function.LongSupplier nowMillis;
    /** IP → [윈도우 시작(분), 건수] 고정윈도 카운터. */
    private final ConcurrentHashMap<String, long[]> windows =
            new ConcurrentHashMap<>();

    @org.springframework.beans.factory.annotation.Autowired
    public Cafe24WebhookService(JdbcTemplate jdbc, Cafe24Properties props,
                                tools.jackson.databind.ObjectMapper json) {
        this(jdbc, props, json, DEFAULT_RATE_LIMIT_PER_MINUTE,
                System::currentTimeMillis);
    }

    Cafe24WebhookService(JdbcTemplate jdbc, Cafe24Properties props,
                         tools.jackson.databind.ObjectMapper json,
                         int rateLimitPerMinute,
                         java.util.function.LongSupplier nowMillis) {
        this.jdbc = jdbc;
        this.props = props;
        this.json = json;
        this.rateLimitPerMinute = rateLimitPerMinute;
        this.nowMillis = nowMillis;
    }

    /**
     * 웹훅 본문을 검증·기록한다.
     *
     * @param urlToken 수신 URL path 토큰. webhook-secret이 설정돼 있으면
     *                 일치해야 verified=true; 불일치는 호출자가 404로 처리.
     *                 미설정이면 무시하고 verified=false로 기록한다.
     */
    public Map<String, Object> process(String urlToken,
                                       Map<String, Object> body,
                                       String remoteIp) {
        boolean verified = !props.webhookSecret().isBlank()
                && props.webhookSecret().equals(urlToken);
        checkRateLimit(remoteIp);
        if (body == null) {
            throw new Cafe24WebhookException("WEBHOOK_MALFORMED", "본문 없음");
        }
        Number eventNo = body.get("event_no") instanceof Number n ? n : null;
        @SuppressWarnings("unchecked")
        Map<String, Object> resource =
                body.get("resource") instanceof Map<?, ?> m
                        ? (Map<String, Object>) m : null;
        if (eventNo == null || resource == null) {
            throw new Cafe24WebhookException("WEBHOOK_MALFORMED",
                    "event_no/resource 누락");
        }
        String mallId = str(resource.get("mall_id"));
        if (!props.mallId().equals(mallId)) {
            throw new Cafe24WebhookException("WEBHOOK_MALL_MISMATCH",
                    "등록된 몰이 아님");
        }
        String orderId = str(resource.get("order_id"));
        String eventCode = str(resource.get("event_code"));
        String mapped = mapEvent(eventNo.intValue(), eventCode);
        String dedup = dedupKey(eventNo.intValue(), mallId, orderId,
                eventCode, resource);
        String payload;
        try {
            payload = json.writeValueAsString(sanitize(body));
        } catch (Exception e) {
            throw new Cafe24WebhookException("WEBHOOK_MALFORMED", "직렬화 실패");
        }
        if (payload.length() > 65_536) {
            throw new Cafe24WebhookException("WEBHOOK_TOO_LARGE",
                    "64KB 초과 본문");
        }
        // 최초 수신 / 중복 수신 두 단계 — 둘 다 DKE가 나면 그대로 duplicate.
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                Long original = originalId(dedup);
                jdbc.update(
                        "INSERT INTO cafe24_webhook_event "
                                + "(event_no, mall_id, order_id, event_code, "
                                + "mapped_event, dedup_key, payload, remote_ip,"
                                + " verified, duplicate_of) "
                                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                        eventNo.intValue(), mallId, orderId, eventCode, mapped,
                        dedup, payload, remoteIp, verified, original);
                if (original != null) {
                    return Map.of("result", "duplicate",
                            "eventNo", eventNo.intValue(),
                            "originalId", original,
                            "verified", verified, "mapped", mapped);
                }
                Long id = originalId(dedup);
                return Map.of("result", "recorded",
                        "id", id == null ? -1 : id,
                        "eventNo", eventNo.intValue(),
                        "verified", verified, "mapped", mapped);
            } catch (DuplicateKeyException e) {
                // 동시 수신 경합 — 원본이 아직 보이지 않는다. 다음 반복에서
                // originalId가 조회되면 duplicate로 기록한다.
            }
        }
        return Map.of("result", "duplicate", "eventNo", eventNo.intValue(),
                "originalId", -1, "verified", verified, "mapped", mapped);
    }

    /** 운영자가 수신 이력을 확인하는 읽기 전용 목록. */
    public Map<String, Object> listEvents(int limit) {
        var rows = jdbc.query("""
                SELECT id, event_no, order_id, event_code, mapped_event,
                       received_at, duplicate_of, verified
                FROM cafe24_webhook_event
                ORDER BY id DESC LIMIT ?
                """, (rs, i) -> Map.<String, Object>of(
                        "id", rs.getLong("id"),
                        "eventNo", rs.getInt("event_no"),
                        "orderId", rs.getString("order_id") == null
                                ? "" : rs.getString("order_id"),
                        "eventCode", rs.getString("event_code") == null
                                ? "" : rs.getString("event_code"),
                        "mapped", rs.getString("mapped_event") == null
                                ? "" : rs.getString("mapped_event"),
                        "receivedAt", String.valueOf(
                                rs.getTimestamp("received_at")),
                        "verified", rs.getBoolean("verified"),
                        "duplicateOf", rs.getObject("duplicate_of") == null
                                ? 0 : rs.getLong("duplicate_of")),
                Math.min(Math.max(limit, 1), 200));
        return Map.of("events", rows);
    }

    private Long originalId(String dedup) {
        return jdbc.query(
                "SELECT id FROM cafe24_webhook_event WHERE dedup_key = ? "
                        + "AND duplicate_of IS NULL ORDER BY id LIMIT 1",
                (rs, i) -> rs.getLong(1), dedup).stream()
                .findFirst().orElse(null);
    }

    /** 저장 본문에서 개인정보 키를 재귀적으로 제거한다. */
    private Object sanitize(Object node) {
        if (node instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (var e : m.entrySet()) {
                String key = String.valueOf(e.getKey());
                if (PII_KEYS.contains(key.toLowerCase())) {
                    out.put(key, "[REDACTED]");
                } else {
                    out.put(key, sanitize(e.getValue()));
                }
            }
            return out;
        }
        if (node instanceof List<?> list) {
            List<Object> out = new ArrayList<>();
            for (Object o : list) {
                out.add(sanitize(o));
            }
            return out;
        }
        return node;
    }

    private void checkRateLimit(String remoteIp) {
        String key = remoteIp == null || remoteIp.isBlank()
                ? "-" : remoteIp;
        long minute = nowMillis.getAsLong() / 60_000;
        long[] w = windows.compute(key, (k, cur) -> {
            if (cur == null || cur[0] != minute) {
                return new long[]{minute, 0};
            }
            return cur;
        });
        long count = AtomicLongAdder.increment(w);
        if (count > rateLimitPerMinute) {
            throw new Cafe24WebhookException("RATE_LIMITED",
                    "분당 수신 한도 초과");
        }
        // 과거 윈도우 키가 쌓이지 않게 간헐적으로 정리한다
        if ((minute & 0x3f) == 0) {
            windows.entrySet().removeIf(e -> e.getValue()[0] != minute);
        }
    }

    private String mapEvent(int eventNo, String eventCode) {
        if (PAID_CODES.contains(eventCode)) {
            return "payment.approved";
        }
        if (CANCELLED_CODES.contains(eventCode)) {
            return "payment.cancelled";
        }
        if (PENDING_CODES.contains(eventCode)) {
            return "pending";
        }
        if (CLAIM_CODES.contains(eventCode)) {
            return "claim_in_progress";
        }
        return "observed:" + eventNo;
    }

    /** 중복 판정 키 — 동일 본문 재전송을 잡는다. 시각 필드가 실리면 포함해
     *  같은 주문의 같은 전이 재발생(입금취소→재입금)을 구분한다. 시각 필드는
     *  요청자가 조작할 수 있으므로 이 키는 "같은 이벤트의 재전송"만 신뢰하고,
     *  이벤트 신뢰 자체는 URL 시크릿이 담당한다. */
    private String dedupKey(int eventNo, String mallId, String orderId,
                            String eventCode, Map<String, Object> resource) {
        StringBuilder raw = new StringBuilder()
                .append(eventNo).append('|').append(mallId).append('|')
                .append(orderId).append('|').append(eventCode);
        for (String key : new String[]{"issued_at", "event_date",
                "updated_date", "created_date"}) {
            String v = str(resource.get(key));
            if (!v.isEmpty()) {
                raw.append('|').append(key).append('=').append(v);
            }
        }
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(raw.toString().getBytes(StandardCharsets.UTF_8)))
                    .substring(0, 32);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String str(Object v) {
        return v == null ? "" : String.valueOf(v);
    }

    /** long[2] 윈도우의 count를 원자적으로 올린다. */
    private static final class AtomicLongAdder {
        static long increment(long[] w) {
            synchronized (w) {
                return ++w[1];
            }
        }
    }
}
