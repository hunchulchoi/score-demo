package com.wishket.scoredemo.cafe24;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 카페24 실시간 웹훅 수신 서비스 (M4-3).
 *
 * <p>페이로드 형식: {@code {"event_no": 90023, "resource": {"mall_id": ...,
 * "event_code": ..., "order_id": ..., ...}}}. 서명(HMAC)은 없으므로 출처
 * 검증은 {@code resource.mall_id} 일치로 한다. 고유 eventId가 없어 내용 해시
 * ({@code event_no|mall_id|order_id|event_code|시각필드})로 중복을 제거한다 —
 * 동일 본문 재전송은 {@code duplicate}로만 기록되고, 동일 order가 다른 시각에
 * 같은 전이를 다시 거치면 시각 필드가 달라져 별건으로 잡힌다.
 *
 * <p>event_code → M2 모의 이벤트 계약 매핑은 기록용이다. 실제 권한 전이는
 * 웹훅이 아니라 Admin API 조회 상태를 진실로 간주하는 정책을 문서에 명시한다.
 */
@Service
public class Cafe24WebhookService {

    /** 결제 승인 계열 → payment.approved */
    private static final Set<String> PAID_CODES =
            Set.of("paid_order");
    /** 환불·취소 완료 계열 → payment.cancelled */
    private static final Set<String> CANCELLED_CODES = Set.of(
            "refund_order", "cancel_order", "cancellation_complete",
            "cancel_unpaid_order", "auto_order_cancel",
            "return_complete_refunded");
    /** 접수·결제 전 → pending 유지(전이 없음) */
    private static final Set<String> PENDING_CODES =
            Set.of("create_order", "unpaid");
    /** 취소/반품 신청·처리 중 → 관측만 (환불 확정 아님) */
    private static final Set<String> CLAIM_CODES = Set.of(
            "cancel_order_request", "return_order_request",
            "unrefund_order", "return_order_process",
            "return_order", "exchange_order_request");

    private final JdbcTemplate jdbc;
    private final Cafe24Properties props;
    private final tools.jackson.databind.ObjectMapper json;

    public Cafe24WebhookService(JdbcTemplate jdbc, Cafe24Properties props,
                                tools.jackson.databind.ObjectMapper
                                        json) {
        this.jdbc = jdbc;
        this.props = props;
        this.json = json;
    }

    /** 웹훅 본문을 검증·기록한다. 응답은 recorded/duplicate/ignored 중 하나. */
    public Map<String, Object> process(Map<String, Object> body,
                                       String remoteIp) {
        if (body == null) {
            throw new Cafe24OAuthException("WEBHOOK_MALFORMED", "본문 없음");
        }
        Number eventNo = body.get("event_no") instanceof Number n ? n : null;
        @SuppressWarnings("unchecked")
        Map<String, Object> resource =
                body.get("resource") instanceof Map<?, ?> m
                        ? (Map<String, Object>) m : null;
        if (eventNo == null || resource == null) {
            throw new Cafe24OAuthException("WEBHOOK_MALFORMED",
                    "event_no/resource 누락");
        }
        String mallId = str(resource.get("mall_id"));
        if (!props.mallId().equals(mallId)) {
            // 출처 불일치 — 등록된 몰이 아닌 이벤트는 기록도 하지 않는다
            throw new Cafe24OAuthException("WEBHOOK_MALL_MISMATCH",
                    "등록된 몰이 아님");
        }
        String orderId = str(resource.get("order_id"));
        String eventCode = str(resource.get("event_code"));
        String mapped = mapEvent(eventNo.intValue(), eventCode);
        String dedup = dedupKey(eventNo.intValue(), mallId, orderId,
                eventCode, resource);
        String payload;
        try {
            payload = json.writeValueAsString(body);
        } catch (Exception e) {
            throw new Cafe24OAuthException("WEBHOOK_MALFORMED", "직렬화 실패");
        }
        try {
            jdbc.update(
                    "INSERT INTO cafe24_webhook_event "
                            + "(event_no, mall_id, order_id, event_code, "
                            + "mapped_event, dedup_key, payload, remote_ip) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                    eventNo.intValue(), mallId, orderId, eventCode, mapped,
                    dedup, payload, remoteIp);
        } catch (DuplicateKeyException e) {
            // 부분 유니크 인덱스 위반 = 동일 내용 재수신. duplicate_of로 원본을
            // 가리키는 행을 남겨 재전송 증빙을 보존한다.
            Long original = jdbc.query(
                    "SELECT id FROM cafe24_webhook_event WHERE dedup_key = ? "
                            + "AND duplicate_of IS NULL",
                    (rs, i) -> rs.getLong(1), dedup).stream()
                    .findFirst().orElse(null);
            jdbc.update(
                    "INSERT INTO cafe24_webhook_event "
                            + "(event_no, mall_id, order_id, event_code, "
                            + "mapped_event, dedup_key, payload, remote_ip, "
                            + "duplicate_of) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    eventNo.intValue(), mallId, orderId, eventCode, mapped,
                    dedup, payload, remoteIp, original);
            return Map.of("result", "duplicate", "eventNo", eventNo.intValue(),
                    "originalId", original == null ? -1 : original,
                    "mapped", mapped);
        }
        Long id = jdbc.query(
                "SELECT id FROM cafe24_webhook_event WHERE dedup_key = ?",
                (rs, i) -> rs.getLong(1), dedup).stream()
                .findFirst().orElse(null);
        return Map.of("result", "recorded", "id", id == null ? -1 : id,
                "eventNo", eventNo.intValue(), "mapped", mapped);
    }

    /** 운영자가 수신 이력을 확인하는 읽기 전용 목록. */
    public Map<String, Object> listEvents(int limit) {
        var rows = jdbc.query("""
                SELECT id, event_no, order_id, event_code, mapped_event,
                       received_at, duplicate_of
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
                        "duplicateOf", rs.getObject("duplicate_of") == null
                                ? 0 : rs.getLong("duplicate_of")),
                Math.min(Math.max(limit, 1), 200));
        return Map.of("events", rows);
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

    /** 중복 판정 키. 시각 필드가 실리면 포함해 동일 전이의 재발생을 구분한다. */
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
}
