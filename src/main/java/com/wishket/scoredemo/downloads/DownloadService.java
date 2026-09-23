package com.wishket.scoredemo.downloads;

import java.time.Clock;
import java.time.Instant;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import com.wishket.scoredemo.copies.CopyService;

/**
 * M2-2: 다운로드 요청 판정. 인증 주체의 소유권 → 주문 상태 → entitlement
 * 상태/만료/횟수 → 사본 준비 순으로 검사한다.
 *
 * <p>타인 주문·없는 주문·타 주문 항목은 모두 NOT_FOUND로 통일해 존재 여부를
 * 새지 않는다. 거부는 안정된 코드(UPPER_SNAKE)로 반환하고, entitlement가
 * 있는 요청은 download_attempt에 감사 기록한다.
 */
@Service
public class DownloadService {

    private static final Logger log = LoggerFactory.getLogger(DownloadService.class);

    public record Decision(Kind kind, String code, Long entitlementId,
                           Integer remainingDownloads, Instant expiresAt) {
        public enum Kind {ALLOWED, DENIED, NOT_FOUND}

        static Decision notFound() {
            return new Decision(Kind.NOT_FOUND, "NOT_FOUND", null, null, null);
        }

        static Decision denied(String code, Long entitlementId) {
            return new Decision(Kind.DENIED, code, entitlementId, null, null);
        }
    }

    private final JdbcTemplate jdbc;
    private final CopyService copies;
    private final DownloadProperties props;
    private final Clock clock;

    public DownloadService(JdbcTemplate jdbc, CopyService copies,
                           DownloadProperties props, Clock clock) {
        this.jdbc = jdbc;
        this.copies = copies;
        this.props = props;
        this.clock = clock;
    }

    public Decision evaluate(long orderId, long orderItemId, String buyerId) {
        var rows = jdbc.queryForList(
                "SELECT o.status AS order_status, oi.product_id, "
                        + "e.id AS entitlement_id, e.status AS ent_status, "
                        + "e.expires_at, e.max_downloads, e.download_count "
                        + "FROM orders o "
                        + "JOIN order_item oi ON oi.order_id = o.id "
                        + "LEFT JOIN entitlement e ON e.order_item_id = oi.id "
                        + "WHERE o.id = ? AND oi.id = ? AND o.buyer_id = ?",
                orderId, orderItemId, buyerId);
        if (rows.isEmpty()) {
            // 타인 주문·없는 주문·타 주문 항목 — 구분 없이 404
            log.info("다운로드 404: order={} item={}", orderId, orderItemId);
            return Decision.notFound();
        }
        Map<String, Object> row = rows.get(0);

        if (!"paid".equals(row.get("order_status"))) {
            // 결제 전·환불·취소 — 사본이 있어도 거부
            return deny(row, "ORDER_NOT_PAID", orderId, orderItemId);
        }
        Long entId = (Long) row.get("entitlement_id");
        if (entId == null) {
            return deny(row, "ENTITLEMENT_MISSING", orderId, orderItemId);
        }
        String entStatus = (String) row.get("ent_status");
        switch (entStatus) {
            case "revoked" -> {
                return deny(row, "ENTITLEMENT_REVOKED", orderId, orderItemId);
            }
            case "expired" -> {
                return deny(row, "ENTITLEMENT_EXPIRED", orderId, orderItemId);
            }
            case "exhausted" -> {
                return deny(row, "ENTITLEMENT_EXHAUSTED", orderId, orderItemId);
            }
            case "active" -> { /* 계속 */ }
            default -> {
                return deny(row, "ENTITLEMENT_INACTIVE", orderId, orderItemId);
            }
        }
        Instant expiresAt = toInstant(row.get("expires_at"));
        if (expiresAt != null) {
            boolean expired = props.isExpiryInclusive()
                    ? Instant.now(clock).isAfter(expiresAt)
                    : !Instant.now(clock).isBefore(expiresAt);
            if (expired) {
                return deny(row, "ENTITLEMENT_EXPIRED", orderId, orderItemId);
            }
        }
        int max = ((Number) row.get("max_downloads")).intValue();
        int count = ((Number) row.get("download_count")).intValue();
        if (count >= max) {
            return deny(row, "DOWNLOAD_LIMIT_EXCEEDED", orderId, orderItemId);
        }
        // 사본이 없으면 여기서 생성을 시도한다 — 생성 중인 사본은 완료까지 대기
        try {
            var copy = copies.getOrCreate(orderItemId);
            if (copy == null || !"ready".equals(copy.status())) {
                return deny(row, "COPY_NOT_READY", orderId, orderItemId);
            }
        } catch (RuntimeException e) {
            log.warn("사본 준비 실패 order={} item={}", orderId, orderItemId);
            return deny(row, "COPY_NOT_READY", orderId, orderItemId);
        }
        jdbc.update("INSERT INTO download_attempt(entitlement_id, decision, reason) "
                + "VALUES (?, 'allowed', NULL)", entId);
        return new Decision(Decision.Kind.ALLOWED, "ALLOWED", entId,
                max - count, expiresAt);
    }

    private Decision deny(Map<String, Object> row, String code,
                          long orderId, long orderItemId) {
        Long entId = (Long) row.get("entitlement_id");
        if (entId != null) {
            jdbc.update("INSERT INTO download_attempt(entitlement_id, decision, reason) "
                    + "VALUES (?, 'denied', ?)", entId, code);
        } else {
            // entitlement가 없는 경로는 FK 때문에 감사 행을 못 만든다 — 식별자를 로그로 남김
            log.info("다운로드 거부: code={} order={} item={}",
                    code, orderId, orderItemId);
        }
        return Decision.denied(code, entId);
    }

    /** JDBC 드라이버가 timestamptz를 Timestamp 또는 OffsetDateTime으로 줄 수 있어 둘 다 처리 */
    private static Instant toInstant(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof java.sql.Timestamp t) {
            return t.toInstant();
        }
        if (value instanceof java.time.OffsetDateTime odt) {
            return odt.toInstant();
        }
        if (value instanceof java.time.LocalDateTime ldt) {
            return ldt.toInstant(java.time.ZoneOffset.UTC);
        }
        throw new IllegalArgumentException("시간 타입 미지원: " + value.getClass());
    }
}
