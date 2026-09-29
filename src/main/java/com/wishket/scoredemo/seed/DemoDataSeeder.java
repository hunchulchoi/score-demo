package com.wishket.scoredemo.seed;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 데모 주문 시드: buyer-a(항목 2개, 부분취소 시연용)·buyer-b(항목 1개)가
 * 'pending' 주문을 보유한다. entitlement는 없다 — 운영자가
 * {@code POST /api/admin/events}로 payment.approved를 내면 생성된다(M2-1).
 * buyer에게 pending 주문이 없으면 하나를 만든다 — 이벤트 플로우 시연용
 * pending 주문이 항상 존재하도록 보장한다(승인된 주문은 건드리지 않음).
 *
 * <p>M2-5: 거부 사유를 시연 화면에서 바로 재현할 수 있게 buyer-a에게
 * 환불됨(revoked)·만료·횟수 소진 상태의 주문을 추가로 심는다.
 */
@Service
@ConditionalOnProperty(name = "score.seed.enabled", havingValue = "true")
public class DemoDataSeeder {

    private static final Logger log = LoggerFactory.getLogger(DemoDataSeeder.class);

    private final JdbcTemplate jdbc;

    public DemoDataSeeder(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void run() {
        seedOrder("buyer-a", "prod-score-001", "prod-score-002");
        seedOrder("buyer-b", "prod-score-003");
        // UI에서 거부 사유 재현용 데모 상태 — 멱등
        seedDeniedState("buyer-a", "refunded", "revoked", null, 5, 1,
                "prod-score-004");
        seedDeniedState("buyer-a", "paid", "active",
                java.sql.Timestamp.from(java.time.Instant.now()
                        .minus(java.time.Duration.ofDays(1))),
                5, 1, "prod-score-005"); // 만료 경과 — ENTITLEMENT_EXPIRED
        seedDeniedState("buyer-a", "paid", "active",
                java.sql.Timestamp.from(java.time.Instant.now()
                        .minus(java.time.Duration.ofDays(7))),
                5, 0, "prod-score-003");
        seedDeniedState("buyer-a", "paid", "active",
                java.sql.Timestamp.from(java.time.Instant.now()
                        .minus(java.time.Duration.ofDays(30))),
                5, 0, "prod-score-007");
        seedDeniedState("buyer-a", "paid", "exhausted", null, 2, 2,
                "prod-score-006");
        // M3-3: 운영자 화면에서 사유별 시도 이력·사본 실패 이력을 바로
        // 보여주기 위한 감사 시드 — 모두 멱등
        seedAttemptHistory();
    }

    private record AttemptSpec(String decision, String reason) {}

    /**
     * 사유별 download_attempt 이력을 심는다. entitlement가 있어야 기록이
     * 남는 스키마라, 각 거부 상태 주문의 권한에 "그 주문에서 실제로
     * 발생했을" 이력만 붙인다(합성 데이터만, 객체 키·개인정보 없음).
     * NOT_FOUND는 존재 은닉 경로라 entitlement 없이 기록되지 않는다 —
     * DB 감사에 남길 수 없는 게 설계이며 로그로만 확인된다.
     */
    private void seedAttemptHistory() {
        // 환불 주문: 결제~다운로드 1회 → 환불 → 재시도는 ORDER_NOT_PAID 거부
        seedAttempts("prod-score-004",
                new AttemptSpec("allowed", null),
                new AttemptSpec("denied", "ORDER_NOT_PAID"));
        // 만료 권한: 유효기간 내 1회 다운로드 → 만료 후 재시도는 거부
        seedAttempts("prod-score-005",
                new AttemptSpec("allowed", null),
                new AttemptSpec("denied", "ENTITLEMENT_EXPIRED"));
        // 소진 권한: 2/2 사용(=download_count) → 추가 요청은 거부
        seedAttempts("prod-score-006",
                new AttemptSpec("allowed", null),
                new AttemptSpec("allowed", null),
                new AttemptSpec("denied", "ENTITLEMENT_EXHAUSTED"));
        // 사본 생성 실패 이력: M3-1의 stage/code 규약을 그대로 사용
        seedCopyAttempt("prod-score-006", "upload", "S3_ERROR", true,
                "합성 재시도 가능 실패 — 이후 재시도로 성공한 이력 시연용");
        seedCopyAttempt("prod-score-007", "render", "PDF_REJECTED", false,
                "합성 입력 거부 — 재시도 불가 실패 시연용");
    }

    private void seedAttempts(String productId, AttemptSpec... specs) {
        Long entId = jdbc.query(
                        "SELECT e.id FROM entitlement e "
                                + "JOIN order_item i ON i.id = e.order_item_id "
                                + "JOIN orders o ON o.id = i.order_id "
                                + "WHERE o.buyer_id = 'buyer-a' "
                                + "AND i.product_id = ? ORDER BY e.id LIMIT 1",
                        (rs, n) -> rs.getLong(1), productId)
                .stream().findFirst().orElse(null);
        if (entId == null) {
            return;
        }
        // (decision, reason)별 목표 건수에서 이미 있는 수를 뺀 만큼만 삽입
        var wanted = new java.util.LinkedHashMap<String, Integer>();
        for (var s : specs) {
            wanted.merge(s.decision() + "|" + s.reason(), 1, Integer::sum);
        }
        wanted.forEach((key, target) -> {
            String decision = key.substring(0, key.indexOf('|'));
            String reason = key.substring(key.indexOf('|') + 1);
            int have = jdbc.queryForObject(
                    "SELECT count(*) FROM download_attempt "
                            + "WHERE entitlement_id = ? AND decision = ? "
                            + "AND reason IS NOT DISTINCT FROM ?",
                    Integer.class, entId, decision, reason);
            for (int i = Math.max(have, 0); i < target; i++) {
                jdbc.update(
                        "INSERT INTO download_attempt(entitlement_id, decision,"
                                + " reason) VALUES (?, ?, ?)",
                        entId, decision, reason);
            }
        });
    }

    private void seedCopyAttempt(String productId, String stage, String code,
                                 boolean retryable, String detail) {
        Long itemId = jdbc.query(
                        "SELECT i.id FROM order_item i JOIN orders o "
                                + "ON o.id = i.order_id "
                                + "WHERE o.buyer_id = 'buyer-a' "
                                + "AND i.product_id = ? ORDER BY i.id LIMIT 1",
                        (rs, n) -> rs.getLong(1), productId)
                .stream().findFirst().orElse(null);
        if (itemId == null) {
            return;
        }
        int have = jdbc.queryForObject(
                "SELECT count(*) FROM copy_attempt WHERE order_item_id = ? "
                        + "AND stage = ? AND code = ?",
                Integer.class, itemId, stage, code);
        if (have == 0) {
            jdbc.update(
                    "INSERT INTO copy_attempt(order_item_id, stage, code, "
                            + "retryable, detail) VALUES (?, ?, ?, ?, ?)",
                    itemId, stage, code, retryable, detail);
        }
    }

    /** 특정 거부 상태의 데모 주문을 하나 심는다 — 같은 조합이 있으면 건너뜀 */
    private void seedDeniedState(String buyerId, String orderStatus,
                                 String entStatus, java.sql.Timestamp expiresAt,
                                 int maxDownloads, int downloadCount,
                                 String productId) {
        Integer exists = jdbc.queryForObject(
                "SELECT count(*) FROM orders o "
                        + "JOIN order_item oi ON oi.order_id = o.id "
                        + "WHERE o.buyer_id = ? AND o.status = ? "
                        + "AND oi.product_id = ?",
                Integer.class, buyerId, orderStatus, productId);
        if (exists != null && exists > 0) {
            return;
        }
        Long orderId = jdbc.queryForObject(
                "INSERT INTO orders(buyer_id, status) VALUES (?, ?) RETURNING id",
                Long.class, buyerId, orderStatus);
        Long itemId = jdbc.queryForObject(
                "INSERT INTO order_item(order_id, product_id) VALUES (?, ?) "
                        + "RETURNING id", Long.class, orderId, productId);
        jdbc.update("INSERT INTO entitlement(order_item_id, status, expires_at, "
                        + "max_downloads, download_count, revoked_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?)",
                itemId, entStatus, expiresAt, maxDownloads, downloadCount,
                "revoked".equals(entStatus) ? new java.sql.Timestamp(
                        System.currentTimeMillis()) : null);
        log.info("거부 시연 시드: {} order={} {} / entitlement {}", buyerId, orderId,
                orderStatus, entStatus);
    }

    private void seedOrder(String buyerId, String... productIds) {
        Integer pending = jdbc.queryForObject(
                "SELECT count(*) FROM orders WHERE buyer_id = ? AND status = 'pending'",
                Integer.class, buyerId);
        if (pending != null && pending > 0) {
            return;
        }
        Long orderId = jdbc.queryForObject(
                "INSERT INTO orders(buyer_id, status) VALUES (?, 'pending') RETURNING id",
                Long.class, buyerId);
        for (String productId : productIds) {
            jdbc.update("INSERT INTO order_item(order_id, product_id) VALUES (?, ?)",
                    orderId, productId);
        }
        log.info("데모 주문 시드: {} → {} (pending, {}항목)", buyerId, orderId,
                productIds.length);
    }
}
