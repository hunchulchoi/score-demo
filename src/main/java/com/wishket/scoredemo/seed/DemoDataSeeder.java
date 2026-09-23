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
