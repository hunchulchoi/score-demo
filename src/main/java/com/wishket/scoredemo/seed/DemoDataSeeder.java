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
        seedDeniedState("buyer-a", "refunded", "revoked", null, 5, 0,
                "prod-score-004");
        seedDeniedState("buyer-a", "paid", "active",
                java.sql.Timestamp.from(java.time.Instant.now()
                        .minus(java.time.Duration.ofDays(1))),
                5, 0, "prod-score-005"); // 만료 경과 — ENTITLEMENT_EXPIRED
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
